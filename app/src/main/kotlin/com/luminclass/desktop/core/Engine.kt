package com.luminclass.desktop.core

import com.luminclass.desktop.ai.AgnesClient
import com.luminclass.desktop.bridge.BridgeClient
import com.luminclass.desktop.bridge.BridgeSchedule
import com.luminclass.desktop.bridge.BridgeState
import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.config.BridgeMode
import com.luminclass.desktop.config.Period
import com.luminclass.desktop.model.ModelManager
import com.luminclass.desktop.net.HubClient
import com.luminclass.desktop.session.DaySchedule
import com.luminclass.desktop.session.DayScheduleStore
import com.luminclass.desktop.session.LessonClock
import com.luminclass.desktop.session.LessonRecord
import com.luminclass.desktop.session.LessonState
import com.luminclass.desktop.session.RecordingSession
import com.luminclass.desktop.session.ScheduleSource
import com.luminclass.desktop.session.SessionStore
import com.luminclass.desktop.stt.LocalStt
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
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
        /** 插件状态变更序号；直接模式靠它判断「这是一次新通知」。 */
        val bridgeRevision: Long = 0,
        /** 插件是凭什么判出 phase 的，排障用。 */
        val bridgePhaseReason: String = "",
        /** 当前对接模式。 */
        val bridgeMode: BridgeMode = BridgeMode.INDIRECT,
        /** 课表最近一次成功同步的时刻（间接模式）。 */
        val scheduleSyncedAt: String = "",
        /** 今天这一天的课表；界面只读，不自己算。 */
        val todaySchedule: List<Period> = emptyList(),
        /** 课表来源：CLASSISLAND / PHASE / CONFIG / NONE。 */
        val scheduleSource: ScheduleSource = ScheduleSource.NONE,
        val scheduleNote: String = "",
        /** 「第 3 节 英语 09:50–10:30」；当前没课为空。 */
        val currentPeriodLabel: String = "",
        /** 正在上的节次编号，没有为 -1。 */
        val activeIndex: Int = -1,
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

    /** 今天这一天的课表。启动先读缓存，桥接连上后再用真实课表覆盖。 */
    private var daySchedule: DaySchedule = DaySchedule()

    /** 课表读不到时，用 ClassIsland 的 phase 实时拼出来的「当前节」。 */
    private var phasePeriod: Period? = null

    /** 最近一次问到的插件状态；直接模式用它做「上课/下课」判定。 */
    private var lastBridgeState: BridgeState? = null

    /** 直接模式下 ClassIsland 通知的当前这一节，只用于界面显示和手动开录的编号。 */
    private var directPeriod: Period? = null

    /** 直接模式：这一轮上课周期里见过 lesson 没有。没见过就不认「下课」通知。 */
    private var directSawLesson = false

    /** 直接模式下识别器没就绪时的重试节流。 */
    private var lastDirectStartTry = 0L

    /** 课表最近一次成功同步的时刻，界面上给老师一个「数据新不新」的凭据。 */
    private var scheduleSyncedAt = ""

    /** 「老师已经手动结束过这一节」的标记；换节自动失效。 */
    private var suppressedKey = ""
    private var activePeriodKey = ""

    /**
     * 今天是否已经尝试过拉课表；跨天重置。
     *
     * [scheduleDirty] 是「刚刚可能调过课」的提示：ClassIsland 的 phase 或 revision
     * 变了就置起来，下一次同步最早 1 分钟后就能拿到新表，而不用干等 5 分钟。
     * 它只是加速，不是主节拍——主节拍永远是 5 分钟。
     */
    private var scheduleDay: LocalDate? = null
    private var lastScheduleTry = 0L
    private var scheduleDirty = true

    private val timeFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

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
        appendLine("bridgeOnline=${st.bridgeOnline} phase=${st.bridgePhase} reason=${st.bridgePhaseReason} " +
            "revision=${st.bridgeRevision} mode=${st.bridgeMode}")
        appendLine("schedule=${daySchedule.source} periods=${daySchedule.lessons.size} " +
            "syncedAt=$scheduleSyncedAt " +
            "current=${indirectPeriod(LocalDateTime.now())?.let { "${it.index}/${it.subject}" } ?: "-"} " +
            "suppressed=$suppressedKey")
        appendLine("message=${st.message ?: "-"}")
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Paths.ensure()
        Paths.log("engine", "启动 v${BuildInfo.VERSION} mode=${config.bridgeMode}")
        SessionStore.markInterrupted()
        recoverFromLastCrash()
        loadScheduleCache()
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
        // 先把今天的课表拿到手，再准备模型。首次启动可能要下 134 MB，
        // 那几分钟里如果不知道几点上课，第一节就只能靠固定课表猜。
        runCatching { pollBridge() }
        runCatching { refreshSchedule(LocalDateTime.now(), force = true) }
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

        // 直接模式要跟上课铃，2 秒问一次；间接模式只是确认对面还活着，15 秒够。
        val pollGap = if (config.bridgeMode == BridgeMode.DIRECT) 2_000L else 15_000L
        if (System.currentTimeMillis() - lastBridgePoll > pollGap) {
            lastBridgePoll = System.currentTimeMillis()
            pollBridge()
        }

        when (config.bridgeMode) {
            BridgeMode.INDIRECT -> tickIndirect(now)
            BridgeMode.DIRECT -> tickDirect(now)
        }

        // 课后处理：摘要 + 上传
        processQueue(today)
        publishState(now)
    }

    // ---------------------------------------------------------------- 间接模式

    /**
     * 间接模式：按本地那份课表过日子。
     *
     * 课表每 5 分钟同步一次（见 [refreshSchedule]），同步下来就落盘。之后开录、停录、
     * 换节、总结全部只认这份课表，**不再看 ClassIsland 的实时状态**——
     * 0.2.12 之前两边混着用，插件读不到科目就说「课间」，课表明明还在这节课上，
     * 界面就自相矛盾了。现在责任单一：课表说了算，插件只负责提供课表。
     */
    private fun tickIndirect(now: LocalDateTime) {
        refreshSchedule(now)

        val period = indirectPeriod(now)
        val periodKey = period?.let { daySchedule.keyOf(it) }.orEmpty()

        // 换到别的节次就解除「老师手动结束过」的抑制；同一节内一直有效，
        // 否则点「结束本节」后 2 秒又被自动开起来。
        if (suppressedKey.isNotEmpty() && periodKey != suppressedKey) {
            Paths.log("schedule", "节次已切换，解除手动结束抑制（$suppressedKey）")
            suppressedKey = ""
        }
        val suppressed = suppressedKey.isNotEmpty() && suppressedKey == periodKey

        val action = SchedulePolicy.decide(
            active = session != null,
            manual = manualSession,
            period = period,
            currentIndex = currentPeriodIndex,
            sttReady = stt != null,
            suppressed = suppressed
        )
        handleAction(action, periodKey, now, suppressed)
    }

    /**
     * 此刻该按哪一节算（间接模式）。
     *
     * 顺序：今天的 ClassIsland 课表 → 今天的缓存 → 桥接的实时状态（课表实在读不到时）
     * → 固定课表（完全没有 ClassIsland 时）。
     *
     * 缓存和课表是同一份数据类型，所以「ClassIsland 中途退出」不会让录制中断：
     * 只要今天抄下来过，就照它走完这一天。
     */
    private fun indirectPeriod(now: LocalDateTime): Period? {
        val today = now.toLocalDate()
        if (daySchedule.lessons.isNotEmpty() && daySchedule.validOn(today)) {
            return daySchedule.current(now)
        }
        if (state.bridgeOnline) {
            // 连上了却读不到课表：退到 phase，至少这节课能录。
            // 界面上会明确标成「课表未读到 · 按上下课状态」，不再冒充真实课表。
            return phasePeriod
        }
        return LessonClock.current(config, now)
    }

    // ---------------------------------------------------------------- 直接模式

    /**
     * 直接模式：ClassIsland 说什么就是什么。
     *
     * 插件说「第 3 节 数学，09:50–10:30 开始」，这里立刻开录；
     * 说「下课」，立刻收尾并进总结队列。本地不存课表、不推算时间。
     *
     * 三条保守规则，都是为了避免「把正在上的课弄断」：
     * 1. ClassIsland 断开或状态读不到（unknown）时**不动**当前会话——宁可多录；
     * 2. 只有真的见过 lesson 再变 break，才算「下课」，避免启动时 phase 本来就是
     *    break，把老师刚手动开的课秒停；
     * 3. 老师手动结束过的这一节，在收到下一次上课通知前不再自动开。
     */
    private fun tickDirect(now: LocalDateTime) {
        val st = lastBridgeState
        val phase = st?.phase

        // 反射读不到节次时别硬编成 1：正在录第 3 节时会被误判成「换到第 1 节」。
        val idx = when {
            st == null -> currentPeriodIndex
            st.lessonIndex > 0 -> st.lessonIndex
            currentPeriodIndex > 0 -> currentPeriodIndex
            else -> 1
        }
        val subject = st?.subject?.takeIf { it.isNotBlank() } ?: "第 $idx 节"

        val key = if (phase == "lesson") {
            "direct|${now.toLocalDate()}|$idx|${st?.lessonStart.orEmpty()}"
        } else ""
        if (suppressedKey.isNotEmpty() && key != suppressedKey) {
            Paths.log("schedule", "直接模式换节，解除手动结束抑制（$suppressedKey）")
            suppressedKey = ""
        }
        val suppressed = key.isNotEmpty() && suppressedKey == key

        directPeriod = if (phase == "lesson" && st != null) {
            Period(
                index = idx,
                // 插件给了真实起止就用它；读不到才用「现在起 45 分钟」占位
                start = st.lessonStart?.takeIf { isClock(it) } ?: now.format(timeFmt),
                end = st.lessonEnd?.takeIf { isClock(it) } ?: now.plusMinutes(45).format(timeFmt),
                subject = subject
            )
        } else null

        val action = DirectPolicy.decide(
            phase = phase,
            index = idx,
            active = session != null,
            currentIndex = currentPeriodIndex,
            sttReady = stt != null,
            suppressed = suppressed,
            sawLesson = directSawLesson
        )

        when (action) {
            is SchedulePolicy.Action.Start -> startLesson(idx, subject, key)
            is SchedulePolicy.Action.Switch -> {
                finishLesson("ClassIsland 切到第 $idx 节 $subject（${now.format(timeFmt)}）", notify = false)
                startLesson(idx, subject, key)
            }
            is SchedulePolicy.Action.Finish ->
                finishLesson("${action.reason}（${now.format(timeFmt)}）", notify = true)
            SchedulePolicy.Action.Keep -> {
                // 上课通知来了但识别器还没好：30 秒后再试，别在 2 秒一轮里刷屏
                if (phase == "lesson" && session == null && stt == null &&
                    System.currentTimeMillis() - lastDirectStartTry > 30_000
                ) {
                    lastDirectStartTry = System.currentTimeMillis()
                    Paths.log("direct", "ClassIsland 通知上课（第 $idx 节 $subject），识别器未就绪，30 秒后重试")
                }
            }
        }

        // 只有见过 lesson 才认「下课」；phase 一旦离开 lesson，这一轮就结束了
        if (phase == "lesson") directSawLesson = true else directSawLesson = false
    }

    /** 两种模式共用的动作执行：日志、心跳、换节串起来。 */
    private fun handleAction(
        action: SchedulePolicy.Action,
        periodKey: String,
        now: LocalDateTime,
        suppressed: Boolean
    ) {
        when (action) {
            is SchedulePolicy.Action.Start -> startLesson(action.index, action.subject, periodKey)
            is SchedulePolicy.Action.Finish ->
                finishLesson("${action.reason}（${now.format(timeFmt)}）", notify = true)
            is SchedulePolicy.Action.Switch -> {
                finishLesson(
                    "第 $currentPeriodIndex 节到点下课，接着上第 ${action.index} 节 ${action.subject}",
                    notify = false
                )
                startLesson(action.index, action.subject, periodKey)
            }
            SchedulePolicy.Action.Keep -> {
                // 每 30 秒留一行心跳。现场「录着录着停了」时，这行能证明
                // tick 还在跑、会话还在、课表是哪来的，而不是只能靠猜。
                if (System.currentTimeMillis() - lastTickLog > 30_000) {
                    lastTickLog = System.currentTimeMillis()
                    Paths.log(
                        "tick",
                        "mode=${config.bridgeMode} recording=${session != null} manual=$manualSession " +
                            "period=${directPeriod?.let { "${it.index}/${it.subject}" } ?: "-"} " +
                            "schedule=${daySchedule.source}/${daySchedule.lessons.size} " +
                            "speech=${(session?.record?.speechMs ?: 0) / 1000}s mic=${session?.micName ?: "-"}"
                    )
                }
            }
        }
        if (action !is SchedulePolicy.Action.Keep) {
            Paths.log(
                "tick",
                "mode=${config.bridgeMode} 决策=$action session=${session != null} manual=$manualSession " +
                    "schedule=${daySchedule.source}/${daySchedule.lessons.size} " +
                    "index=$currentPeriodIndex suppressed=$suppressed"
            )
        }
    }

    /** 把内部状态摊给界面。只在这里读时钟，保证同一次 tick 里所有字段是同一时刻的。 */
    private fun publishState(now: LocalDateTime) {
        val period = when (config.bridgeMode) {
            BridgeMode.INDIRECT -> indirectPeriod(now)
            BridgeMode.DIRECT -> directPeriod
        }
        val direct = config.bridgeMode == BridgeMode.DIRECT
        update {
            it.copy(
                recording = session != null,
                currentLesson = session?.record ?: it.currentLesson,
                speechSeconds = (session?.record?.speechMs ?: 0) / 1000,
                micName = session?.micName ?: it.micName,
                currentPeriodLabel = period?.let { p -> "第 ${p.index} 节 ${p.subject} ${p.start}–${p.end}" }
                    .orEmpty(),
                activeIndex = period?.index ?: -1,
                todaySchedule = if (direct) emptyList() else daySchedule.lessons,
                scheduleSource = if (direct) ScheduleSource.DIRECT else daySchedule.source,
                scheduleNote = if (direct) "直接模式：按 ClassIsland 实时通知开关，不保存课表" else daySchedule.note,
                bridgeMode = config.bridgeMode,
                scheduleSyncedAt = scheduleSyncedAt
            )
        }
    }

    private fun pollBridge() {
        val now = LocalDateTime.now()
        val st = runCatching { bridge.state() }.getOrNull()
        val online = st != null && st.phase != "unknown"

        if (!online) {
            // ClassIsland 退出/重启：phase 没了，但今日课表缓存还在，照样按点上下课
            phasePeriod = null
            lastBridgeState = st?.takeIf { it.phase == "unknown" }
            if (state.bridgeOnline) scheduleDirty = true
        } else {
            lastBridgeState = st
        }

        if (st != null && st.phase == "lesson") {
            // 反射读不到节次时别硬编成 1：正在录第 3 节时会被误判成「换到第 1 节」
            val idx = when {
                st.lessonIndex > 0 -> st.lessonIndex
                currentPeriodIndex > 0 -> currentPeriodIndex
                else -> 1
            }
            phasePeriod = Period(
                index = idx,
                // 插件给了真实起止就用它；读不到才用「现在起 45 分钟」占位
                start = st.lessonStart?.takeIf { isClock(it) } ?: now.format(timeFmt),
                end = st.lessonEnd?.takeIf { isClock(it) } ?: now.plusMinutes(45).format(timeFmt),
                subject = st.subject?.takeIf { it.isNotBlank() } ?: "第 $idx 节"
            )
        } else {
            phasePeriod = null
        }

        // phase/revision 变了（上课/下课/换节）说明课表可能被调过，下一轮去重拉
        if ((st?.phase ?: "") != state.bridgePhase) scheduleDirty = true
        if (st != null && st.revision > 0 && st.revision != state.bridgeRevision) scheduleDirty = true

        update {
            it.copy(
                bridgeOnline = online,
                bridgePhase = st?.phase ?: "",
                bridgeRevision = st?.revision ?: 0,
                bridgePhaseReason = st?.phaseReason.orEmpty()
            )
        }
    }

    private fun isClock(s: String): Boolean =
        s.length == 5 && runCatching { LocalTime.parse(s) }.isSuccess

    // ---------------------------------------------------------------- 课表

    /**
     * 启动先把昨天之外的缓存读出来。
     *
     * 开机自启时 ClassIsland 往往还没起来（它自己也要加载课表），这时候如果只等
     * 桥接，就会掉进固定课表，第一节还没上课就按 08:00 开录。缓存是按天存的，
     * 今天的直接可用，昨天的自动忽略。
     */
    private fun loadScheduleCache() {
        val today = LocalDate.now()
        scheduleDay = today
        val cached = DayScheduleStore.load(today) ?: return
        applySchedule(cached)
        Paths.log("schedule", "启用今日课表缓存：${cached.describe()}")
    }

    /**
     * 同步今天这一天的课表（间接模式）。
     *
     * 固定 5 分钟一次，不看 phase、不因「刚下课」临时加塞：课表是排课数据，
     * 它变的时候一定是有人在 ClassIsland 里改过，5 分钟的延迟足够，而且可预期。
     *
     * 拉到之后先跟本地这份比对：**完全相同就跳过**，不写盘、不换对象。
     * 不比对的话，每 5 分钟都会重写一次 JSON、重算一次课表，日志也会被
     * 「已获取今日课表」刷满，真出问题时反而看不出哪次是真的变了。
     */
    private fun refreshSchedule(now: LocalDateTime, force: Boolean = false) {
        val today = now.toLocalDate()
        if (scheduleDay != today) {
            scheduleDay = today
            suppressedKey = ""
            activePeriodKey = ""
            daySchedule = DaySchedule(date = today.toString())
            scheduleDirty = true
            lastScheduleTry = 0
            scheduleSyncedAt = ""
            val cached = DayScheduleStore.load(today)
            if (cached != null) applySchedule(cached)
            Paths.log("schedule", "跨天，课表重置；缓存=${cached?.describe() ?: "无"}")
        }

        // 直接模式不存课表：ClassIsland 通知一节录一节
        if (config.bridgeMode == BridgeMode.DIRECT) return

        if (!state.bridgeOnline) {
            // 今天已经从 ClassIsland 拿到过课表（含缓存）：它只是暂时没起来，
            // 继续按那份课表走，别降级成固定课表把节次和科目弄错。
            if (daySchedule.lessons.isNotEmpty() && daySchedule.validOn(today)) return

            // 完全没有 ClassIsland：用固定课表，界面也要说清楚
            if (daySchedule.source != ScheduleSource.CONFIG) {
                daySchedule = DaySchedule(
                    date = today.toString(),
                    source = ScheduleSource.CONFIG,
                    lessons = config.timetable,
                    fetchedAt = now.toString()
                )
                applySchedule(daySchedule)
                Paths.log("schedule", "ClassIsland 未连接，改用固定课表（${config.timetable.size} 节）")
            }
            return
        }

        val nowMs = System.currentTimeMillis()
        val interval = if (scheduleDirty) 60_000L else SYNC_INTERVAL_MS
        if (!force && nowMs - lastScheduleTry < interval) return
        lastScheduleTry = nowMs

        val raw = runCatching { bridge.schedule() }.getOrNull()
        if (raw == null) {
            markPhaseOnly("桥接在线，但 /v1/schedule 没有响应")
            scheduleDirty = false
            return
        }
        val converted = toDaySchedule(raw, today, now)
        if (converted.lessons.isEmpty()) {
            markPhaseOnly(raw.note.ifBlank { "ClassIsland 课表为空" })
            scheduleDirty = false
            return
        }

        if (daySchedule.source == ScheduleSource.CLASSISLAND && daySchedule.sameLessons(converted)) {
            scheduleSyncedAt = now.format(timeFmt)
            Paths.log("schedule", "课表无变化（${converted.lessons.size} 节），跳过覆盖")
            scheduleDirty = false
            return
        }

        applySchedule(converted)
        DayScheduleStore.save(converted)
        scheduleSyncedAt = now.format(timeFmt)
        scheduleDirty = false
        Paths.log("schedule", "课表已同步并落盘：${converted.describe()}")
    }

    /** 桥接在、课表读不到：退回 phase 驱动，并在界面上说清楚原因。 */
    private fun markPhaseOnly(note: String) {
        if (daySchedule.source == ScheduleSource.CLASSISLAND) return // 已有真课表，不降级
        val today = LocalDate.now().toString()
        if (daySchedule.source != ScheduleSource.PHASE || daySchedule.note != note) {
            daySchedule = DaySchedule(
                date = today,
                source = ScheduleSource.PHASE,
                fetchedAt = LocalDateTime.now().toString(),
                note = note
            )
            applySchedule(daySchedule)
            Paths.log("schedule", "课表不可用（$note），暂按上下课状态开关录音")
        }
    }

    private fun applySchedule(s: DaySchedule) {
        daySchedule = s
        update { it.copy(todaySchedule = s.lessons, scheduleSource = s.source, scheduleNote = s.note) }
    }

    private fun toDaySchedule(raw: BridgeSchedule, today: LocalDate, now: LocalDateTime): DaySchedule {
        val lessons = raw.lessons
            .filter { it.subject.isNotBlank() && isClock(it.start) && isClock(it.end) }
            .mapIndexed { i, l ->
                Period(
                    index = if (l.index > 0) l.index else i + 1,
                    start = l.start,
                    end = l.end,
                    subject = l.subject.trim()
                )
            }
            .sortedBy { it.startTime() }
        return DaySchedule(
            date = today.toString(),
            source = ScheduleSource.CLASSISLAND,
            lessons = lessons,
            fetchedAt = now.toString(),
            note = raw.note
        )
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

    private fun startLesson(index: Int, subject: String, periodKey: String = "") {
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
        activePeriodKey = periodKey
        update {
            it.copy(
                phase = "录制中", currentLesson = record, recording = true,
                today = mergeToday(record),
                // 指定的麦克风没开成会在这里留一句，否则老师只会觉得「今天录得不对」
                message = s.micWarning,
                lastSentence = "", recentSentences = emptyList()
            )
        }
        Paths.log("engine", "开始录制 $index $subject startAt=$startAt mic=${s.micName}" +
            (s.micWarning?.let { " warn=$it" } ?: ""))
    }

    private fun finishLesson(reason: String = "手动结束", notify: Boolean = false, suppress: Boolean = false) {
        val s = session ?: return
        session = null
        currentPeriodIndex = -1
        manualSession = false

        // 老师主动结束的课，本节内不许再自动开。0.2.11 之前没有这个标记，
        // 点「结束本节」后下一轮 tick 看到「有课 + 空着」又开了起来，
        // 现场就是「停不下来」。
        if (suppress && activePeriodKey.isNotEmpty()) {
            suppressedKey = activePeriodKey
            Paths.log("schedule", "手动结束本节，本节不再自动开录（$suppressedKey）")
        }
        activePeriodKey = ""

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
        if (!client.isConfigured()) {
            // 没配 AI 也要有个结果。以前这里直接 return，界面上一片空白，
            // 老师以为「下课了但什么都没发生」。本地摘录至少说明这节课录到了什么。
            rec.summary = localSummary(rec)
            rec.summaryModel = "local"
            rec.state = LessonState.SUMMARIZED
            SessionStore.save(rec)
            update { it.copy(today = mergeToday(rec)) }
            Paths.log("ai", "未配置 AI，已生成本地速览 ${rec.id}")
            return
        }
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

    /** 不依赖网络的本地摘录：时长、句数、开场与收尾，至少能看出这节课录到了什么。 */
    private fun localSummary(rec: LessonRecord): String {
        val minutes = (rec.speechMs / 60_000).coerceAtLeast(1)
        val first = rec.segments.firstOrNull()?.text?.trim()?.take(60).orEmpty()
        val last = rec.segments.lastOrNull()?.text?.trim()?.take(60).orEmpty()
        return buildString {
            append("【本地速览】${rec.subject} · $minutes 分钟 · ${rec.segments.size} 句")
            if (first.isNotBlank()) append("\n开头：$first")
            if (last.isNotBlank() && last != first) append("\n结尾：$last")
            append("\n（未配置 AI 接口，以上为本地摘录，不含语义总结）")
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

    /** 手动立即开始/结束（现场调试用，正常流程靠课表或 ClassIsland 驱动）。 */
    fun startNow() {
        Paths.log("ui", "点击立即开录（当前 session=${session != null} manual=$manualSession stt=${stt != null}）")
        if (session != null) return
        if (stt == null) {
            update { it.copy(message = "识别器还没就绪，等模型加载完再开录") }
            return
        }
        val current = periodForManualStart()
        // 课表外的「临时课堂」也要有唯一编号，否则同一天开两次会撞 id，
        // 后一次直接把前一次的记录覆盖掉。
        val index = current?.index
            ?: (((state.today.maxOfOrNull { it.index } ?: 0) + 1).coerceAtLeast(1))
        // 直接模式下「当前节」是 ClassIsland 通知的，手动开录不该复用它的编号：
        // 否则下课通知会把这条临时录音当成「那一节」结束掉。
        manualSession = current == null || config.bridgeMode == BridgeMode.DIRECT
        startLesson(index, current?.subject ?: "临时课堂",
            current?.let { daySchedule.keyOf(it) } ?: "")
        if (session == null) manualSession = false
    }

    /** 手动开录时按当前模式取「此刻是哪一节」。 */
    private fun periodForManualStart(): Period? = when (config.bridgeMode) {
        BridgeMode.INDIRECT -> indirectPeriod(LocalDateTime.now())
        BridgeMode.DIRECT -> null
    }

    fun stopNow() {
        Paths.log("ui", "点击结束本节")
        finishLesson("手动结束本节", suppress = true)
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

    private companion object {
        /** 间接模式的课表同步节拍：5 分钟。 */
        const val SYNC_INTERVAL_MS = 5 * 60_000L
    }
}
