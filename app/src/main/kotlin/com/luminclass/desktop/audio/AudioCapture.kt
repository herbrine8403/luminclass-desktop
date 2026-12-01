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
    private val targetRate: Int = 16_000,
    private val onFrame: (FloatArray) -> Unit,
    private val onError: (String) -> Unit = {}
) : AutoCloseable {

    @Volatile private var running = false
    private var thread: Thread? = null
    private var line: TargetDataLine? = null

    var deviceName: String = ""
        private set
    var sourceRate: Int = targetRate
        private set

    fun start() {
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

    fun stop() {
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

        fun tryOpen(mixer: Mixer, fmt: AudioFormat): TargetDataLine? {
            val info = DataLine.Info(TargetDataLine::class.java, fmt)
            if (!mixer.isLineSupported(info)) return null
            val candidate = runCatching { mixer.getLine(info) as TargetDataLine }.getOrNull() ?: return null
            return try {
                candidate.open(fmt)
                candidate
            } catch (_: Throwable) {
                runCatching { candidate.close() }
                null
            }
        }

        runCatching { AudioSystem.getMixer(null) }.getOrNull()?.let { mixer ->
            tryOpen(mixer, preferred)?.let { return it to mixer.mixerInfo.name }
        }

        // 退路：找任意支持 16 bit / 单声道的采集线，用设备原生采样率
        val fallbacks = listOf(48_000, 44_100, 32_000, 22_050)
            .map { AudioFormat(it.toFloat(), 16, 1, true, false) }

        for (info in AudioSystem.getMixerInfo()) {
            val mixer = runCatching { AudioSystem.getMixer(info) }.getOrNull() ?: continue
            for (fmt in fallbacks) {
                val l = tryOpen(mixer, fmt) ?: continue
                return l to info.name
            }
        }
        throw LineUnavailableException("没有可用的麦克风（或系统隐私设置禁止了麦克风访问）")
    }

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
