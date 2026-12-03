package com.luminclass.desktop.session

import com.luminclass.desktop.audio.AudioCapture
import com.luminclass.desktop.audio.AudioSource
import com.luminclass.desktop.audio.Vad
import com.luminclass.desktop.capture.Screenshotter
import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.core.Paths
import com.luminclass.desktop.stt.LocalStt
import com.luminclass.desktop.stt.StreamingTranscriber
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * 一节课的录制会话：采集 → VAD → 流式识别 → 落盘。
 *
 * 线程模型：
 * - 采集线程（AudioCapture 内部）只做一件事：把 20 ms 帧塞进有界队列，永不阻塞；
 * - 工作线程做 VAD + 识别，慢一点没关系，队列满了就丢最旧的帧并计数——
 *   宁可丢几百毫秒音频，也不能让采集线程卡住导致整条设备线溢出。
 * - 心跳线程每 20 秒落盘一次，断电最多丢 20 秒。
 */
class RecordingSession(
    val record: LessonRecord,
    private val stt: LocalStt?,
    private val config: AppConfig,
    private val source: AudioSource = AudioCapture(preferred = config.audioDevice),
    private val onSentence: (LessonRecord, TranscriptSegment) -> Unit = { _, _ -> }
) : AutoCloseable {

    private val queue = ArrayBlockingQueue<FloatArray>(256)
    private val dropped = AtomicLong(0)
    private val processedSamples = AtomicLong(0)

    @Volatile private var running = false
    private var capture: AudioSource? = null
    private var worker: Thread? = null
    private var ticker: Thread? = null
    private val vad = Vad()
    private var transcriber: StreamingTranscriber? = null
    private var shotter: Screenshotter? = null

    var micName: String = ""
        private set

    /** 指定的麦克风没打开、实际换用了别的设备时的原因；正常为 null。 */
    @Volatile var micWarning: String? = null
        private set
    @Volatile var lastError: String? = null
        private set

    val timeMs: Long get() = processedSamples.get() * 1000 / LocalStt.SAMPLE_RATE

    /** 队列溢出丢掉的帧数，诊断用。 */
    val droppedFrames: Long get() = dropped.get()

    fun start() {
        if (running) return
        running = true
        record.state = LessonState.RECORDING
        SessionStore.save(record)

        transcriber = stt?.let { StreamingTranscriber(it) }

        if (config.screenshots) {
            shotter = Screenshotter(File(Paths.sessions, "${record.date}/shots/${record.id}"), config.screenshotMaxPerLesson)
        }

        val cap = source
        capture = cap
        runCatching {
            cap.start(
                onFrame = { frame ->
                    if (!queue.offer(frame)) {
                        queue.poll()
                        queue.offer(frame)
                        dropped.incrementAndGet()
                    }
                },
                onError = { msg ->
                    lastError = msg
                    Paths.log("rec", "采集错误: $msg")
                }
            )
        }
            .onFailure {
                lastError = it.message
                running = false
                Paths.log("rec", "启动采集失败: ${it.message}")
            }
        micName = cap.deviceName
        // 选好的设备打不开不能只在日志里说一句：老师看不到日志，
        // 只会觉得「这软件录得不对」。把原因顶到界面上。
        (cap as? com.luminclass.desktop.audio.AudioCapture)?.fallbackReason
            ?.takeIf { it.isNotBlank() }
            ?.let { micWarning = it }

        worker = Thread({ pump() }, "luminclass-rec-${record.id}").apply { isDaemon = true; start() }
        ticker = Thread({ heartbeat() }, "luminclass-tick-${record.id}").apply { isDaemon = true; start() }
    }

    private fun pump() {
        val frameMs = 20L
        while (running || queue.isNotEmpty()) {
            val frame = queue.poll(150, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
            processedSamples.addAndGet(frame.size.toLong())
            val now = timeMs
            val vadResult = vad.accept(frame)

            // 静音帧也必须喂给识别器。
            //
            // 流式 zipformer 是靠「听到一段静音」来判定一句话说完的。之前只在
            // VAD 判为说话时才喂，识别器永远等不到那个静音尾巴，isEndpoint()
            // 一直为假，只能靠 VAD 硬 flush 强行截断——一句话被拦腰切开，
            // 模型只看到半截音频，于是「8 点 30 分」就成了「而三十」。
            //
            // VAD 现在只负责两件事：统计本节课到底说了多久、以及在日志里
            // 标出说话区间。切句交回给识别器自己的端点检测。
            transcriber?.feed(frame, now)?.let { emit(it) }

            if (vadResult.kind == Vad.Kind.SPEECH_END) {
                record.speechMs += vadResult.segmentMs
            }
            if (now - lastTickAt > 20_000) persist()
        }
        // 收尾：把最后一帧喂完
        transcriber?.flush(timeMs)?.let { emit(it) }
        persist()
        if (dropped.get() > 0) Paths.log("rec", "${record.id} 队列溢出丢帧 ${dropped.get()} 个（约 ${dropped.get() * frameMs} ms）")
    }

    private var lastTickAt = 0L

    private fun emit(segment: TranscriptSegment) {
        synchronized(record) { record.segments.add(segment) }
        onSentence(record, segment)
        if (timeMs - lastTickAt > 5000) persist()
    }

    private fun heartbeat() {
        var lastShot = 0L
        var lastSave = 0L
        while (running) {
            try {
                Thread.sleep(2000)
            } catch (_: InterruptedException) {
                break
            }
            val now = timeMs
            // 15 秒一落盘：既限制断电损失，也别让几千句的 JSON 每两秒重写一次
            if (now - lastSave >= 15_000) {
                lastSave = now
                persist()
            }
            if (shotter != null && now - lastShot >= config.screenshotIntervalSec * 1000L) {
                lastShot = now
                runCatching { shotter?.capture(now) }.getOrNull()?.let { shot ->
                    synchronized(record) { record.shots.add(shot) }
                }
            }
        }
    }

    private fun persist() {
        lastTickAt = timeMs
        synchronized(record) {
            runCatching { SessionStore.save(record) }
                .onFailure { Paths.log("rec", "落盘失败: ${it.message}") }
        }
    }

    /** 正常下课。 */
    fun finish(): LessonRecord {
        stopInternal(LessonState.TRANSCRIBED)
        return record
    }

    /** 异常中断（关机、崩溃），保留已转写部分。 */
    fun interrupt() {
        stopInternal(LessonState.INTERRUPTED)
    }

    private fun stopInternal(state: LessonState) {
        if (!running) return
        running = false
        runCatching { capture?.stop() }
        runCatching { worker?.join(5000) }
        runCatching { ticker?.join(2000) }
        transcriber?.close()
        transcriber = null

        synchronized(record) {
            record.endAt = java.time.LocalDateTime.now().toString()
            record.state = state
            SessionStore.save(record)
        }
        Paths.log("rec", "收尾 ${record.id}: ${record.segments.size} 句, ${record.speechMs / 1000}s 语音, state=$state")
    }

    override fun close() = stopInternal(LessonState.INTERRUPTED)
}
