package com.luminclass.desktop.audio

import com.luminclass.desktop.core.Paths
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine

/**
 * 麦克风采集，统一输出 16 kHz / 单声道 float PCM。
 *
 * 教室里那台机器的声卡未必支持 16 kHz——很多板载 Realtek 只有 44.1/48 kHz。
 * 所以先用 16 k 开门，失败就退到设备原生采样率，再用线性插值降采样，
 * 不要指望 AudioSystem 会帮你重采样。
 */
class AudioCapture(
    private val targetRate: Int = 16_000
) : AudioSource, AutoCloseable {

    @Volatile private var running = false
    private var thread: Thread? = null
    private var line: TargetDataLine? = null

    override var deviceName: String = ""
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
        val preferred = AudioFormat(targetRate.toFloat(), 16, 1, true, false)
        val formats = listOf(
            preferred,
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

        for (c in candidates.sortedByDescending { it.score }) {
            val lineInfo = DataLine.Info(TargetDataLine::class.java, c.format)
            val line = runCatching { c.mixer.getLine(lineInfo) as TargetDataLine }.getOrNull() ?: continue
            val ok = runCatching { line.open(c.format) }.isSuccess
            if (ok) return line to c.name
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
        /** 设备打分：只认麦克风，排除「立体声混音/Loopback」这类回环设备。 */
        fun score(name: String, format: AudioFormat, rank: Int): Int {
            val n = name.lowercase()
            var score = 0
            if (n.contains("麦克风") || n.contains("microphone") || n.contains("mic ")) score += 100
            if (n.contains("loopback") || n.contains("立体声混音") || n.contains("stereo mix") ||
                n.contains("what u hear") || n.contains("混音")
            ) score -= 300
            if (n.contains("primary")) score += 10
            score += (5 - rank) * 4
            if (format.sampleRate == 16_000f) score += 6
            return score
        }

        /**
         * 把所有输入设备列出来（不打开）。现场「录不到声音」时，
         * 单看这一张表就能判断是选错了设备、还是系统压根没给麦克风。
         */
        fun describeDevices(): String {
            val fmts = listOf(
                AudioFormat(16_000f, 16, 1, true, false),
                AudioFormat(48_000f, 16, 1, true, false),
                AudioFormat(44_100f, 16, 1, true, false)
            )
            val sb = StringBuilder()
            for (info in AudioSystem.getMixerInfo()) {
                val mixer = runCatching { AudioSystem.getMixer(info) }.getOrNull() ?: continue
                val best = fmts.firstOrNull { mixer.isLineSupported(DataLine.Info(TargetDataLine::class.java, it)) }
                if (best == null) {
                    sb.appendLine("  - ${info.name}（不支持录音）")
                    continue
                }
                sb.appendLine("  - ${info.name}  @${best.sampleRate.toInt()}Hz  评分=${score(info.name, best, 0)}")
            }
            if (sb.isEmpty()) sb.appendLine("  （一个输入设备都没有）")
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
