package com.luminclass.desktop.audio

/**
 * 能量门限 VAD。
 *
 * 为什么不用 Silero：sherpa 的 VAD 需要额外 2 MB 的 onnx 模型，而这一层的作用
 * 只是「别把整节课的静音都喂给识别器」。课堂环境的底噪很稳定（空调 + 风扇），
 * 自适应噪声底线 + 迟滞就够了，不值得再引一个模型和一次推理。
 */
class Vad(
    private val sampleRate: Int = 16_000,
    private val marginDb: Float = 9f,
    private val hangoverMs: Int = 450,
    private val minSpeechMs: Int = 240,
    private val maxSegmentMs: Int = 30_000
) {
    enum class Kind { SILENCE, SPEECH_START, SPEECH, SPEECH_END }

    data class Result(val kind: Kind, val db: Float, val segmentMs: Long)

    private var noiseFloor = -62f
    private var inSpeech = false
    private var silenceRun = 0
    private var speechRun = 0
    private var segmentMs = 0L

    private val hangoverFrames get() = hangoverMs / frameMs
    var frameMs: Int = 20
        private set

    fun accept(frame: FloatArray): Result {
        frameMs = (frame.size * 1000) / sampleRate
        val db = dbfs(frame)

        // 噪声底线只被「安静帧」拉低/缓慢跟随，说话时不上调，否则一句长话会把底线顶上去
        if (!inSpeech) {
            noiseFloor = if (db < noiseFloor) {
                noiseFloor * 0.9f + db * 0.1f
            } else {
                noiseFloor * 0.995f + db * 0.005f
            }
        }

        val threshold = maxOf(noiseFloor + marginDb, -50f)
        val voiced = db > threshold

        if (!inSpeech) {
            if (voiced) {
                speechRun += frameMs
                if (speechRun >= minSpeechMs) {
                    inSpeech = true
                    segmentMs = speechRun.toLong()
                    silenceRun = 0
                    return Result(Kind.SPEECH_START, db, segmentMs)
                }
            } else {
                speechRun = 0
            }
            return Result(Kind.SILENCE, db, 0)
        }

        segmentMs += frameMs
        if (voiced) {
            silenceRun = 0
        } else {
            silenceRun += frameMs
        }

        val tooLong = segmentMs >= maxSegmentMs
        if (silenceRun >= hangoverMs || tooLong) {
            inSpeech = false
            val spoken = segmentMs - silenceRun
            segmentMs = 0
            silenceRun = 0
            speechRun = 0
            return Result(Kind.SPEECH_END, db, spoken)
        }
        return Result(Kind.SPEECH, db, segmentMs)
    }

    fun reset() {
        inSpeech = false
        silenceRun = 0
        speechRun = 0
        segmentMs = 0
    }

    private fun dbfs(frame: FloatArray): Float {
        var sum = 0.0
        for (v in frame) sum += v * v
        val rms = kotlin.math.sqrt(sum / frame.size).toFloat()
        return 20f * kotlin.math.log10(maxOf(rms, 1e-6f))
    }
}
