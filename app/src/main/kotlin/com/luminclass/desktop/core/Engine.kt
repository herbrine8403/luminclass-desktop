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
import java.io.File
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
        /** 当前模型的名字与路径。界面只读这两个字段，不自己去翻文件系统——
         *  组合期做目录 IO 会卡首帧，验指纹更要一秒多。 */
        val modelLabel: String = "",
        val modelPath: String = "",
        val recording: Boolean = false,
        val currentLesson: LessonRecord? = null,
        val today: List<LessonRecord> = emptyList(),
        val micName: String = "",
        val bridgeOnline: Boolean = false,
        /** ClassIsland 自报的状态：lesson=上课中，其它=没在上课。 */
        val bridgePhase: String = "",
        val speechSeconds: Long = 0,
        val lastSentence: String = "",
        /** 最近几句话，新的在前。只留 6 条，够看清刚才说了什么，又不撑爆内存。 */
        val recentSentences: List<String> = emptyList(),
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

    /** 新模型下好了但当时正在录课，等这节课收尾再换上。 */
    private var pendingModelSwitch = false

    /** 心跳日志节流，避免每 2 秒刷一行把日志撑爆。 */
    private var lastTickLog = 0L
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

    /** 诊断报告用：把那些只在 Engine 内部可见的状态摊平。 */
    fun runtimeSummary(): String = buildString {
        val st = state
        appendLine("phase=${st.phase} recording=${st.recording} modelReady=${st.modelReady}")
        appendLine("sttReady=${stt != null} session=${session != null} manualSession=$manualSession")
        appendLine("currentPeriodIndex=$currentPeriodIndex")
        appendLine("mic=${st.micName.ifBlank { "-" }} lastError=${session?.lastError ?: "-"}")
        appendLine("speechMs=${session?.record?.speechMs ?: 0} segments=${session?.record?.segments?.size ?: 0} " +
            "dropped=${session?.droppedFrames ?: 0}")
        appendLine("bridgeOnline=${st.bridgeOnline} phase=${st.bridgePhase} " +
            "subject=${bridgeSubject ?: "-"} index=$bridgeIndex")
        appendLine("message=${st.message ?: "-"}")
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Paths.ensure()
        Paths.log("engine", "启动 v${BuildInfo.VERSION}")
        SessionStore.markInterrupted()
        recoverFromLastCrash()
        refresh()
        scheduler = Thread({ loop() }, "luminclass-engine").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * 上次是不是死在「加载模型」这一步？
     *
     * [loadStt] 在动 native 之前会写 `model-loading.flag`，成功后才删。进程被
     * native 崩溃带走时这行删不掉，于是这个文件活着留到下次启动——它本身就是
     * 现场证据。见到它就把那个模型停用：文件完整不代表这台机器跑得动它。
     */
    private fun recoverFromLastCrash() {
        val flag = File(Paths.data, "model-loading.flag")
        if (!flag.isFile) return
        val text = runCatching { flag.readText() }.getOrDefault("")
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val name = lines.firstOrNull().orEmpty()
        val at = lines.getOrNull(1).orEmpty()
        runCatching { flag.delete() }
        if (name.isBlank()) return

        // 分清两种崩法，处理方式相反：
        //   文件是原样的 -> 这台机器跑不动它，停用，别再拿它冒险；
        //   文件本身不对 -> 删掉，让重新下载来接手。
        // 都按"停用"处理的话，坏包会永远躺在那里，下次还得靠用户手动删。
        val dir = ModelManager.dir(name)
        if (ModelManager.verifyFresh(dir)) {
            ModelManager.disable(name)
            Paths.log("engine", "模型 $name 文件完整但加载时崩溃（$at），已停用")
            update {
                it.copy(
                    modelMessage = "模型 $name 文件完整，但加载时导致程序崩溃，已停用；" +
                        "可在设置页点「重试模型」再试一次"
                )
            }
        } else {
            runCatching { dir.deleteRecursively() }
            Paths.log("engine", "模型 $name 文件损坏（$at 加载时崩溃），已删除，将重新下载")
            update { it.copy(modelMessage = "上次下载的模型文件损坏（下载不完整），已清除，正在重新准备") }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        // 谁调的 stop 必须留痕。窗口 dispose、退出、被外部杀掉都会走到这里，
        // 而现场表现都是「录着录着停了」，没有调用栈就只能猜。
        Paths.log("engine", "stop() 被调用，线程=${Thread.currentThread().name}；调用栈前 8 层：\n" +
            Throwable().stackTrace.take(8).joinToString("\n") { "    at $it" })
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
        val action = SchedulePolicy.decide(
            active = session != null,
            manual = manualSession,
            period = period,
            currentIndex = currentPeriodIndex,
            sttReady = stt != null
        )
        when (action) {
            is SchedulePolicy.Action.Start -> startLesson(action.index, action.subject)
            is SchedulePolicy.Action.Finish -> finishLesson(action.reason, notify = true)
            is SchedulePolicy.Action.Switch -> {
                finishLesson("课表进入下一节（第 ${action.index} 节 ${action.subject}）")
                startLesson(action.index, action.subject)
            }
            SchedulePolicy.Action.Keep -> {
                // 每 30 秒留一行心跳。现场「录着录着停了」时，这行能证明
                // tick 还在跑、会话还在、麦克风名字是什么，而不是只能靠猜。
                if (System.currentTimeMillis() - lastTickLog > 30_000) {
                    lastTickLog = System.currentTimeMillis()
                    Paths.log(
                        "tick",
                        "recording=${session != null} manual=$manualSession period=${period?.let { "${it.index}/${it.subject}" } ?: "-"} " +
                            "speech=${(session?.record?.speechMs ?: 0) / 1000}s mic=${session?.micName ?: "-"}"
                    )
                }
            }
        }
        if (action !is SchedulePolicy.Action.Keep) {
            Paths.log(
                "tick",
                "决策=$action session=${session != null} manual=$manualSession " +
                    "period=${period?.let { "${it.index}/${it.subject}" } ?: "-"} index=$currentPeriodIndex"
            )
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

    /**
     * 准备识别模型。
     *
     * 顺序是「先能上课，再谈更准」：机器上还有任何一套能用的模型就先加载上，
     * 再在后台换新的。以前是「没模型就阻塞下载」，下载一失败整个软件就是块砖——
     * 老师站在讲台上开不了课，这个代价比识别错几个字大得多。
     */
    private fun ensureModel() {
        val existing = ModelManager.activeDir()
        if (existing != null) {
            loadStt(existing)
            if (existing == ModelManager.primaryDir()) return
            // 有旧模型能上课，就别占着主循环去下 134 MB——
            // 主循环是 2 秒一次的课表判定，卡在这里连「该下课了」都收不到。
            Thread({ upgradeModel(blocking = false) }, "luminclass-model-upgrade")
                .apply { isDaemon = true }.start()
            return
        }
        upgradeModel(blocking = true)
    }

    /** 下载主模型（X-ASR），成功后热切换。 */
    private fun upgradeModel(blocking: Boolean) {
        if (blocking) {
            update { it.copy(phase = "准备模型", modelMessage = "首次启动，下载语音模型（约 134 MB）…") }
        } else {
            update { it.copy(modelMessage = "后台下载更准的识别模型（约 134 MB），下好自动启用") }
        }

        var lastPct = -1
        val dir = ModelManager.ensure(
            ModelManager.PRIMARY, config.modelUrl, config.modelSha256
        ) { p, msg ->
            // 每 64 KB 分片刷一次界面，131 MB 就是两千次重组，界面会一卡一卡的。
            // 只在百分比真的变了才推。
            val pct = (p * 100).toInt()
            if (pct != lastPct) {
                lastPct = pct
                update { it.copy(modelProgress = p, modelMessage = msg) }
            }
        }

        if (dir == null) {
            Paths.log("engine", "主模型准备失败，继续用现有模型")
            update {
                if (blocking) {
                    it.copy(
                        phase = "模型不可用",
                        modelMessage = "语音模型未就绪：可在设置里重试，或手动把模型放进 models/${ModelManager.PRIMARY}"
                    )
                } else {
                    it.copy(modelMessage = "新模型没下成，继续用旧模型（不影响上课）")
                }
            }
            return
        }

        Paths.log("engine", "主模型就绪: ${dir.absolutePath}")
        if (state.recording) {
            // 课上正在录，这时候换识别器等于把手里那支笔抽走。
            // 记下来，等这节课收尾再换。
            pendingModelSwitch = true
            update { it.copy(modelMessage = "新模型已就绪，下课后自动启用") }
        } else {
            loadStt(dir, force = true)
        }
    }

    private fun loadStt(dir: File? = ModelManager.activeDir(), force: Boolean = false) {
        val target = dir ?: return
        if (stt != null && !force) return
        if (!LocalStt.isModelDir(target)) return
        update { it.copy(phase = "加载识别器", modelMessage = "加载 ${ModelManager.label(target)}…") }

        // 落戳：native 层遇到坏模型是 exit(-1)，不是抛异常。JVM 连 catch 的机会
        // 都没有，日志停在上一条就没了。这行文件是唯一能活到下次启动的现场证据。
        val stamp = File(Paths.data, "model-loading.flag")
        runCatching {
            stamp.parentFile?.mkdirs()
            stamp.writeText("${target.name}\n${LocalDateTime.now()}")
        }

        val loaded = runCatching { LocalStt.open(target) }
        runCatching { stamp.delete() }

        loaded
            .onSuccess { fresh ->
                val old = stt
                stt = fresh
                if (old != null && old !== fresh) runCatching { old.close() }
                update { s ->
                    s.copy(
                        phase = "待机", modelReady = true, modelProgress = 1f,
                        modelMessage = "识别模型 · ${ModelManager.label(target)}",
                        modelLabel = ModelManager.label(target),
                        modelPath = target.absolutePath,
                        aiConfigured = AgnesClient(config.agnes).isConfigured(),
                        serverConfigured = HubClient(config.serverUrl, config.serverKey).isConfigured()
                    )
                }
                Paths.log("engine", "识别模型已加载: ${ModelManager.label(target)} (${target.absolutePath})")
            }
            .onFailure {
                Paths.log("engine", "模型加载失败(${target.name}): ${it.message}")
                update { s -> s.copy(phase = "模型不可用", modelMessage = "加载失败: ${it.message}") }
            }
    }

    fun retryModel() {
        Thread({
            // 手动点「重试」= 我知道它崩过，但想再试一次。
            // 不解除停用的话，这个按钮在坏模型上永远点不动，等于没有。
            ModelManager.enable(ModelManager.PRIMARY)
            ensureModel()
        }, "luminclass-model").apply { isDaemon = true }.start()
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
            update {
                it.copy(
                    currentLesson = rec,
                    lastSentence = seg.text,
                    // 实时区只显示一句话的话，上一句说完就没了，现场没法判断
                    // 「刚才到底识别对没有」。留最近几条，够对照。
                    recentSentences = (listOf(seg.text) + it.recentSentences).take(6),
                    today = mergeToday(rec)
                )
            }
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
                today = mergeToday(record), message = null,
                lastSentence = "", recentSentences = emptyList()
            )
        }
        Paths.log("engine", "开始录制 $index $subject startAt=$startAt mic=${s.micName}")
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

        // 下好了但被录制挡下的模型切换，趁现在换上
        if (pendingModelSwitch) {
            pendingModelSwitch = false
            loadStt(ModelManager.primaryDir(), force = true)
        }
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
        Paths.log("ui", "点击立即开录（当前 session=${session != null} manual=$manualSession stt=${stt != null}）")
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
        Paths.log("ui", "点击结束本节")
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
