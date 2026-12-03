package com.luminclass.desktop.audio

import com.luminclass.desktop.core.Paths
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine
import kotlin.math.log10
import kotlin.math.sqrt

/** 一个能录音的输入设备。[name] 就是写进 config.audioDevice 的那个字符串。 */
data class InputDevice(
    /** 完整混音器名，写进配置的就是它；驱动升级或换 USB 口后可能改名，要重新选一次。 */
    val name: String,
    val sampleRate: Int,
    /** 回环设备：能录到声音，但录的是电脑在放什么，不是教室在说什么。 */
    val loopback: Boolean,
    val score: Int
)

/** 一次麦克风试录的结果。 */
data class ProbeResult(
    val ok: Boolean,
    val device: String = "",
    val frames: Int = 0,
    /** 均方根电平，dBFS；-60 以下基本等于静音。 */
    val rmsDb: Double = -120.0,
    val note: String = ""
)

/**
 * 麦克风采集，统一输出 16 kHz / 单声道 float PCM。
 *
 * 教室里那台机器的声卡未必支持 16 kHz——很多板载 Realtek 只有 44.1/48 kHz。
 * 所以先用 16 k 开门，失败就退到设备原生采样率，再用线性插值降采样，
 * 不要指望 AudioSystem 会帮你重采样。
 *
 * @param preferred 指定输入设备名（[listInputDevices] 里的 name），空 = 自动挑。
 *   教室机上插了 USB 领夹麦/无线麦时，自动挑可能选中板载阵列麦——
 *   听起来「有声」，实际录到的是讲台背面的风扇声。所以要能手动钉死。
 */
class AudioCapture(
    private val targetRate: Int = 16_000,
    private val preferred: String = ""
) : AudioSource, AutoCloseable {

    @Volatile private var running = false
    private var thread: Thread? = null
    private var line: TargetDataLine? = null

    override var deviceName: String = ""
        private set

    /** 指定的设备没能打开、实际换用了别的设备时的原因；正常为空。 */
    @Volatile var fallbackReason: String = ""
        private set
    var sourceRate: Int = targetRate
        private set

    override fun start(onFrame: (FloatArray) -> Unit, onError: (String) -> Unit) {
        check(!running) { "采集已在运行" }
        val opened = openLine()
        line = opened.first
        deviceName = opened.second
        sourceRate = opened.first.format.sampleRate.toInt()
        running = true
        val resampler = LinearResampler(sourceRate, targetRate)
        val frameSamples = targetRate / 50 // 20 ms

        thread = Thread({
            val buf = ByteArray(maxOf(2048, (sourceRate / 50) * 2))
            val pending = ArrayList<Float>(frameSamples * 4)
            try {
                opened.first.start()
                while (running) {
                    val n = opened.first.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val mono = toMonoFloat(buf, n, opened.first.format)
                    val resampled = resampler.process(mono)
                    pending.addAll(resampled.toList())
                    var offset = 0
                    while (pending.size - offset >= frameSamples) {
                        val frame = FloatArray(frameSamples)
                        for (i in 0 until frameSamples) frame[i] = pending[offset + i]
                        offset += frameSamples
                        onFrame(frame)
                    }
                    if (offset > 0) pending.subList(0, offset).clear()
                }
            } catch (t: Throwable) {
                if (running) {
                    Paths.log("audio", "采集线程异常: ${t.message}")
                    onError(t.message ?: t::class.simpleName.orEmpty())
                }
            }
        }, "luminclass-audio").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
        }
        thread?.start()
    }

    override fun stop() {
        running = false
        runCatching { line?.stop() }
        runCatching { line?.close() }
        thread?.join(2000)
        thread = null
        line = null
    }

    override fun close() = stop()

    private fun openLine(): Pair<TargetDataLine, String> {
        val preferredFmt = AudioFormat(targetRate.toFloat(), 16, 1, true, false)
        val formats = listOf(
            preferredFmt,
            AudioFormat(48_000f, 16, 1, true, false),
            AudioFormat(44_100f, 16, 1, true, false),
            AudioFormat(32_000f, 16, 1, true, false),
            AudioFormat(22_050f, 16, 1, true, false)
        )

        data class Candidate(val mixer: Mixer, val format: AudioFormat, val score: Int, val name: String)

        val candidates = mutableListOf<Candidate>()
        for (info in AudioSystem.getMixerInfo()) {
            val mixer = runCatching { AudioSystem.getMixer(info) }.getOrNull() ?: continue
            for ((rank, fmt) in formats.withIndex()) {
                val lineInfo = DataLine.Info(TargetDataLine::class.java, fmt)
                if (!mixer.isLineSupported(lineInfo)) continue
                candidates += Candidate(mixer, fmt, score(info.name, fmt, rank), info.name)
                break // 同一设备只用它最合适的格式
            }
        }
        if (candidates.isEmpty()) {
            throw LineUnavailableException("没有可用的麦克风（或系统隐私设置禁止了麦克风访问）")
        }

        // 指定了设备就把它顶到最前面：用户明确选过，比自动打分可信。
        // 但「选的设备打不开」不能直接失败——那等于整节课不录；
        // 退到自动挑，同时把原因记下来，界面和日志里都看得见。
        val ordered = candidates.sortedByDescending { it.score }
        val chosen = if (preferred.isNotBlank()) {
            val hit = ordered.filter { it.name == preferred }
                .ifEmpty { ordered.filter { it.name.contains(preferred, ignoreCase = true) } }
            if (hit.isEmpty()) {
                fallbackReason = "指定的「$preferred」不在这台机器上，已自动选择"
                Paths.log("audio", "指定设备不存在: $preferred")
                ordered
            } else {
                hit + ordered.filter { c -> hit.none { it.mixer === c.mixer } }
            }
        } else {
            ordered
        }

        for (c in chosen) {
            val lineInfo = DataLine.Info(TargetDataLine::class.java, c.format)
            val line = runCatching { c.mixer.getLine(lineInfo) as TargetDataLine }.getOrNull() ?: continue
            val ok = runCatching { line.open(c.format) }.isSuccess
            if (ok) {
                if (preferred.isNotBlank() && c.name != preferred && c.name.contains(preferred).not()) {
                    if (fallbackReason.isEmpty()) {
                        fallbackReason = "指定的「$preferred」打不开（可能被占用），已换成「${c.name}」"
                        Paths.log("audio", fallbackReason)
                    }
                }
                return line to c.name
            }
            runCatching { line.close() }
        }
        throw LineUnavailableException("麦克风存在但无法打开（可能被其他程序独占）")
    }

    /**
     * 设备打分。
     *
     * 教室里最坑的不是没麦克风，而是「立体声混音」「Loopback」这类回环设备——
     * 它们永远有声音，录出来却是系统播放的声音或者一片静音，
     * 现场表现为「录上了但一个字都识别不出来」。所以按名字排除，只认麦克风。
     */

    private fun toMonoFloat(buf: ByteArray, len: Int, format: AudioFormat): FloatArray {
        val channels = format.channels
        val bytesPerSample = format.sampleSizeInBits / 8
        val bigEndian = format.isBigEndian
        val frames = len / (bytesPerSample * channels)
        val out = FloatArray(frames)
        var p = 0
        for (i in 0 until frames) {
            var acc = 0f
            for (c in 0 until channels) {
                val v: Float = when (bytesPerSample) {
                    2 -> {
                        val lo = buf[p].toInt() and 0xFF
                        val hi = buf[p + 1].toInt()
                        val s = if (bigEndian) (lo shl 8) or (hi and 0xFF) else (hi shl 8) or lo
                        s / 32768f
                    }
                    1 -> ((buf[p].toInt() and 0xFF) - 128) / 128f
                    else -> 0f
                }
                p += bytesPerSample
                acc += v
            }
            out[i] = if (channels > 1) acc / channels else acc
        }
        return out
    }

    companion object {
        /** 出现在名字里就意味着「录的是系统播放的声音」，不是教室里说话的声音。 */
        fun looksLikeLoopback(name: String): Boolean {
            val n = name.lowercase()
            return n.contains("loopback") || n.contains("立体声混音") || n.contains("stereo mix") ||
                n.contains("what u hear") || n.contains("混音") || n.contains("wave out")
        }

        /** 设备打分：只认麦克风，排除「立体声混音/Loopback」这类回环设备。 */
        fun score(name: String, format: AudioFormat, rank: Int): Int {
            val n = name.lowercase()
            var score = 0
            if (n.contains("麦克风") || n.contains("microphone") || n.contains("mic ")) score += 100
            if (looksLikeLoopback(name)) score -= 300
            if (n.contains("primary")) score += 10
            score += (5 - rank) * 4
            if (format.sampleRate == 16_000f) score += 6
            return score
        }

        private val probeFormats = listOf(
            AudioFormat(16_000f, 16, 1, true, false),
            AudioFormat(48_000f, 16, 1, true, false),
            AudioFormat(44_100f, 16, 1, true, false),
            AudioFormat(32_000f, 16, 1, true, false)
        )

        /**
         * 列出所有能录音的设备（只枚举，不打开）。
         *
         * 设置页的下拉框和 `--mic-test` 都走这里，保证「看到的清单」和
         * 「自动挑选时手里的候选」是同一套判断，不会出现下拉里有、实际却选不中的鬼。
         */
        fun listInputDevices(): List<InputDevice> {
            val out = mutableListOf<InputDevice>()
            for (info in AudioSystem.getMixerInfo()) {
                val mixer = runCatching { AudioSystem.getMixer(info) }.getOrNull() ?: continue
                val best = probeFormats.firstOrNull {
                    mixer.isLineSupported(DataLine.Info(TargetDataLine::class.java, it))
                } ?: continue
                out += InputDevice(
                    name = info.name,
                    sampleRate = best.sampleRate.toInt(),
                    loopback = looksLikeLoopback(info.name),
                    score = score(info.name, best, probeFormats.indexOf(best))
                )
            }
            return out.sortedByDescending { it.score }
        }

        /**
         * 真开一次线、录一小段、算电平。
         *
         * 「设备列表里有它」和「它真能录到声音」是两件事：USB 麦拔了一半、
         * 隐私设置只放行了别的应用、被会议软件独占，都会表现为能选但录不到。
         * 所以设置页必须有个能当场验证的按钮。
         */
        fun probe(preferred: String, seconds: Int = 3): ProbeResult {
            val cap = AudioCapture(preferred = preferred)
            var frames = 0
            var energy = 0.0
            var err: String? = null
            return try {
                cap.start(
                    onFrame = { frame ->
                        frames++
                        for (v in frame) energy += v.toDouble() * v
                    },
                    onError = { err = it }
                )
                Thread.sleep(seconds.coerceIn(1, 10) * 1000L)
                cap.stop()
                val samples = frames.toLong() * 320
                val rms = if (samples > 0) sqrt(energy / samples) else 0.0
                val db = 20 * log10(maxOf(rms, 1e-6))
                ProbeResult(
                    ok = frames > 0 && err == null,
                    device = cap.deviceName,
                    frames = frames,
                    rmsDb = db,
                    note = err ?: cap.fallbackReason
                )
            } catch (t: Throwable) {
                runCatching { cap.stop() }
                ProbeResult(false, cap.deviceName, frames, -120.0, t.message ?: t::class.simpleName.orEmpty())
            }
        }

        /** 把所有输入设备列出来（不打开）。现场「录不到声音」时，单看这张表就能判断。 */
        fun describeDevices(): String {
            val devices = listInputDevices()
            if (devices.isEmpty()) return "  （一个输入设备都没有）\n"
            val all = AudioSystem.getMixerInfo().map { it.name }.toSet() - devices.map { it.name }.toSet()
            val sb = StringBuilder()
            for (d in devices) {
                val tag = if (d.loopback) "  ← 回环设备，别选" else ""
                sb.appendLine("  - ${d.name}  @${d.sampleRate}Hz  评分=${d.score}$tag")
            }
            for (n in all) sb.appendLine("  - $n（不支持录音）")
            return sb.toString()
        }
    }
}

/** 线性插值重采样，够用且没有额外依赖（课堂语音识别不追求 HDR 级音质）。 */
class LinearResampler(private val from: Int, private val to: Int) {
    private var pos = 0.0
    private var last = 0f

    fun process(input: FloatArray): FloatArray {
        if (from == to) return input
        val step = from.toDouble() / to
        val out = ArrayList<Float>((input.size / step).toInt() + 2)
        var p = pos
        while (p < input.size) {
            val i = p.toInt()
            val frac = (p - i).toFloat()
            val a = if (i == 0) last else input[i - 1]
            val b = input[i]
            out.add(a + (b - a) * frac)
            p += step
        }
        // 保留小数位置，跨块连续
        pos = p - input.size
        last = input.lastOrNull() ?: last
        return out.toFloatArray()
    }
}
