package com.luminclass.desktop.core

import com.luminclass.desktop.ai.AgnesClient
import com.luminclass.desktop.bridge.BridgeClient
import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.model.ModelManager
import com.luminclass.desktop.net.HubClient
import com.luminclass.desktop.session.LessonClock
import com.luminclass.desktop.session.LessonRecord
import com.luminclass.desktop.session.LessonState
import com.luminclass.desktop.session.RecordingSession
import com.luminclass.desktop.session.SessionStore
import com.luminclass.desktop.stt.LocalStt
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 引擎：把「课表 → 开录 → 转写 → 摘要 → 上传」这条链路串起来。
 *
 * 刻意不依赖 Compose：UI 只是读 [state] 的旁观者。这样 CI 可以在没有桌面的
 * Windows runner 上直接跑 `--pipeline-test`，验证同一套代码。
 */
class Engine(@Volatile var config: AppConfig) {

    data class State(
        val phase: String = "启动中",
        val modelReady: Boolean = false,
        val modelProgress: Float = 0f,
        val modelMessage: String = "",
        val recording: Boolean = false,
        val currentLesson: LessonRecord? = null,
        val today: List<LessonRecord> = emptyList(),
        val micName: String = "",
        val bridgeOnline: Boolean = false,
        /** ClassIsland 自报的状态：lesson=上课中，其它=没在上课。 */
        val bridgePhase: String = "",
        val speechSeconds: Long = 0,
        val lastSentence: String = "",
        val pendingUpload: Int = 0,
        val aiConfigured: Boolean = false,
        val serverConfigured: Boolean = false,
        val message: String? = null
    )

    @Volatile var state: State = State()
        private set

    private val running = AtomicBoolean(false)
    private val aiBusy = AtomicBoolean(false)
    private var scheduler: Thread? = null
    private var stt: LocalStt? = null
    private var session: RecordingSession? = null
    private var currentPeriodIndex: Int = -1

    /**
     * 这节课是「立即开录」开的，不是课表开的。
     *
     * 必须记着这件事：主循环每 2 秒 tick 一次，只要课表上当前没有课就把会话收掉。
     * 临时调课、放学后试麦都是课表外的场景，不区分的话点完开录两秒后就被自动结束，
     * 表现成「闪一下就停了」。
     */
    private var manualSession = false
    private val bridge = BridgeClient(config.bridgePort)
    private val postPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "luminclass-post").apply { isDaemon = true }
    }
    private var lastBridgePoll = 0L
    private var lastUploadTry = 0L
    private var bridgeSubject: String? = null
    private var bridgeIndex: Int = 0

    /** 用一个固定班级 + 已存在的记录做端到端验证（CI 用）。 */
    fun snapshot(): State = state

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Paths.ensure()
        Paths.log("engine", "启动 v${BuildInfo.VERSION}")
        SessionStore.markInterrupted()
        refresh()
        scheduler = Thread({ loop() }, "luminclass-engine").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { session?.finish() }
        session = null
        manualSession = false
        runCatching { scheduler?.join(3000) }
        runCatching { stt?.close() }
        stt = null
        postPool.shutdownNow()
    }

    // ---------------------------------------------------------------- 主循环

    private fun loop() {
        ensureModel()
        while (running.get()) {
            try {
                tick()
            } catch (t: Throwable) {
                Paths.log("engine", "tick 异常: ${t.message}")
                update { it.copy(message = "内部异常: ${t.message}") }
            }
            Thread.sleep(2000)
        }
    }

    private fun tick() {
        val now = LocalDateTime.now()
        val today = LocalDate.now().toString()

        // 桥接每 15 秒问一次；不可用就当它不存在
        if (System.currentTimeMillis() - lastBridgePoll > 15_000) {
            lastBridgePoll = System.currentTimeMillis()
            pollBridge()
        }

        val period = resolvePeriod(now)
        when (val action = SchedulePolicy.decide(
            active = session != null,
            manual = manualSession,
            period = period,
            currentIndex = currentPeriodIndex,
            sttReady = stt != null
        )) {
            is SchedulePolicy.Action.Start -> startLesson(action.index, action.subject)
            is SchedulePolicy.Action.Finish -> finishLesson(action.reason, notify = true)
            is SchedulePolicy.Action.Switch -> {
                finishLesson("课表进入下一节（第 ${action.index} 节 ${action.subject}）")
                startLesson(action.index, action.subject)
            }
            SchedulePolicy.Action.Keep -> Unit
        }

        // 课后处理：摘要 + 上传
        processQueue(today)

        update {
            it.copy(
                recording = session != null,
                currentLesson = session?.record ?: it.currentLesson,
                speechSeconds = (session?.record?.speechMs ?: 0) / 1000,
                micName = session?.micName ?: it.micName
            )
        }
    }

    private fun resolvePeriod(now: LocalDateTime): com.luminclass.desktop.config.Period? {
        if (bridgeSubject != null) {
            val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
            return com.luminclass.desktop.config.Period(
                index = if (bridgeIndex > 0) bridgeIndex else (currentPeriodIndex.coerceAtLeast(1)),
                start = now.format(fmt),
                end = now.plusMinutes(45).format(fmt),
                subject = bridgeSubject!!
            )
        }
        return LessonClock.current(config, now)
    }

    private fun pollBridge() {
        val st = runCatching { bridge.state() }.getOrNull()
        val online = st != null
        if (!online && state.bridgeOnline) {
            bridgeSubject = null
            bridgeIndex = 0
        }
        if (st != null && st.phase == "lesson" && !st.subject.isNullOrBlank()) {
            bridgeSubject = st.subject
            bridgeIndex = st.lessonIndex
        } else if (st != null) {
            bridgeSubject = null
            bridgeIndex = 0
        }
        update { it.copy(bridgeOnline = online, bridgePhase = st?.phase ?: "") }
    }

    // ---------------------------------------------------------------- 模型

    private fun ensureModel() {
        if (ModelManager.isReady()) {
            loadStt()
            return
        }
        update { it.copy(phase = "准备模型", modelMessage = "开始下载语音模型…") }
        val dir = ModelManager.ensure(config.modelUrl, config.modelSha256) { p, msg ->
            update { it.copy(modelProgress = p, modelMessage = msg) }
        }
        if (dir != null) {
            loadStt()
        } else {
            update { it.copy(phase = "模型不可用", modelMessage = "语音模型未就绪，可在设置里重试或手动放入 models/zh14") }
        }
    }

    private fun loadStt() {
        if (stt != null) return
        val dir = ModelManager.modelDir()
        if (!LocalStt.isModelDir(dir)) return
        update { it.copy(phase = "加载识别器", modelMessage = "加载本地模型…") }
        runCatching { LocalStt.open(dir) }
            .onSuccess {
                stt = it
                update { s ->
                    s.copy(
                        phase = "待机", modelReady = true, modelProgress = 1f,
                        modelMessage = "本地识别就绪", aiConfigured = AgnesClient(config.agnes).isConfigured(),
                        serverConfigured = HubClient(config.serverUrl, config.serverKey).isConfigured()
                    )
                }
            }
            .onFailure {
                Paths.log("engine", "模型加载失败: ${it.message}")
                update { s -> s.copy(phase = "模型不可用", modelMessage = "加载失败: ${it.message}") }
            }
    }

    fun retryModel() {
        Thread({ ensureModel() }, "luminclass-model").apply { isDaemon = true }.start()
    }

    // ---------------------------------------------------------------- 录制

    private fun startLesson(index: Int, subject: String) {
        val localStt = stt ?: return
        val today = LocalDate.now()

        // 开始时间必须是"真的开始录的那一刻"，不能去课表里查同节次的计划时间。
        // 之前是 config.timetable.firstOrNull { it.index == index }?.startTime()，
        // 于是晚上 19 点手动开录、编号又恰好是第 1 节时，时间轴会显示
        // 「08:00 – 19:2x」，一条横跨 11 小时的记录，看着像数据坏了。
        // 课表的计划时间属于「应该几点上」，跟「这条录音从几点开始」是两回事，
        // 后者只能取当前时刻。
        val startAt = LocalDateTime.now()

        val record = LessonRecord(
            id = LessonClock.lessonId(today, index, subject),
            date = today.toString(),
            classId = config.classId,
            className = config.className,
            index = index,
            subject = subject,
            startAt = startAt.toString()
        )
        val s = RecordingSession(record, localStt, config) { rec, seg ->
            update { it.copy(currentLesson = rec, lastSentence = seg.text, today = mergeToday(rec)) }
        }
        s.start()
        if (s.lastError != null) {
            update { it.copy(phase = "麦克风不可用", message = s.lastError) }
            return
        }
        session = s
        currentPeriodIndex = index
        update {
            it.copy(
                phase = "录制中", currentLesson = record, recording = true,
                today = mergeToday(record), message = null
            )
        }
        Paths.log("engine", "开始录制 $index $subject")
    }

    private fun finishLesson(reason: String = "手动结束", notify: Boolean = false) {
        val s = session ?: return
        session = null
        currentPeriodIndex = -1
        manualSession = false
        val rec = runCatching { s.finish() }.getOrElse { s.record }
        update {
            it.copy(
                phase = "待机", recording = false, currentLesson = null, today = mergeToday(rec),
                // 自动结束必须说出来。以前只写日志，界面上就是"录着录着没了"，
                // 用户除了"怎么回事"没有别的信息可拿。
                message = if (notify) "录制已自动结束：$reason" else null
            )
        }
        Paths.log("engine", "结束录制 ${rec.id}（$reason；${rec.speechMs / 1000}s 语音，${rec.segments.size} 句）")
        postPool.submit { summarizeThenUpload(rec) }
    }

    // ---------------------------------------------------------------- 课后处理

    private fun processQueue(today: String) {
        if (System.currentTimeMillis() - lastUploadTry < 60_000) return
        lastUploadTry = System.currentTimeMillis()
        refresh()
        val pending = SessionStore.pendingUpload(3)
        update { it.copy(pendingUpload = pending.size) }
        if (pending.isNotEmpty()) {
            postPool.submit {
                pending.forEach { rec ->
                    if (rec.summary == null && AgnesClient(config.agnes).isConfigured()) {
                        summarize(rec)
                    }
                    upload(rec)
                }
            }
        }
    }

    private fun summarizeThenUpload(rec: LessonRecord) {
        summarize(rec)
        upload(rec)
    }

    private fun summarize(rec: LessonRecord) {
        if (rec.summary != null) return
        if (rec.text.isBlank()) return
        val client = AgnesClient(config.agnes)
        if (!client.isConfigured()) return
        if (!aiBusy.compareAndSet(false, true)) return
        try {
            val result = client.summarize(rec)
            rec.summary = result.text
            rec.summaryModel = result.model
            rec.state = LessonState.SUMMARIZED
            SessionStore.save(rec)
            update { it.copy(today = mergeToday(rec)) }
        } catch (e: Exception) {
            Paths.log("ai", "摘要失败 ${rec.id}: ${e.message}")
            update { it.copy(message = "AI 摘要失败：${e.message}") }
        } finally {
            aiBusy.set(false)
        }
    }

    private fun upload(rec: LessonRecord) {
        val hub = HubClient(config.serverUrl, config.serverKey)
        if (!hub.isConfigured()) return
        if (hub.upload(rec)) {
            rec.syncedAt = LocalDateTime.now().toString()
            if (rec.state == LessonState.TRANSCRIBED || rec.state == LessonState.SUMMARIZED) {
                rec.state = LessonState.SYNCED
            }
            SessionStore.save(rec)
            update { it.copy(today = mergeToday(rec)) }
        }
    }

    // ---------------------------------------------------------------- 视图数据

    fun refresh() {
        val today = SessionStore.loadAll(LocalDate.now().toString())
        update {
            it.copy(
                today = today,
                pendingUpload = today.count {
                    it.state == LessonState.TRANSCRIBED || it.state == LessonState.SUMMARIZED
                },
                aiConfigured = AgnesClient(config.agnes).isConfigured(),
                serverConfigured = HubClient(config.serverUrl, config.serverKey).isConfigured()
            )
        }
    }

    /** 手动立即开始/结束（现场调试用，正常流程靠课表驱动）。 */
    fun startNow() {
        if (session != null) return
        if (stt == null) {
            update { it.copy(message = "识别器还没就绪，等模型加载完再开录") }
            return
        }
        val current = LessonClock.current(config)
        // 课表外的「临时课堂」也要有唯一编号，否则同一天开两次会撞 id，
        // 后一次直接把前一次的记录覆盖掉。
        val index = current?.index
            ?: (((state.today.maxOfOrNull { it.index } ?: 0) + 1).coerceAtLeast(1))
        manualSession = current == null
        startLesson(index, current?.subject ?: "临时课堂")
        if (session == null) manualSession = false
    }

    fun stopNow() {
        finishLesson()
    }

    private fun mergeToday(rec: LessonRecord): List<LessonRecord> {
        val list = state.today.toMutableList()
        val idx = list.indexOfFirst { it.id == rec.id }
        if (idx >= 0) list[idx] = rec else list.add(rec)
        return list.sortedBy { it.startAt }
    }

    private fun update(block: (State) -> State) {
        synchronized(this) { state = block(state) }
    }
}
