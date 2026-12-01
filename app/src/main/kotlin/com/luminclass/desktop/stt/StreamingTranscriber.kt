package com.luminclass.desktop.stt

import com.luminclass.desktop.session.TranscriptSegment

/**
 * 流式转写器：把一串 PCM 帧变成一句句话。
 *
 * 用 sherpa 自带的端点检测切句——它同时看声学置信度和静音长度，
 * 比我们自己按 VAD 硬切准得多。一句话结束就 reset 流，避免上下文越积越长、
 * 显存/内存一路涨（教室里连开八小时，这个坑一定会踩）。
 */
class StreamingTranscriber(
    private val stt: LocalStt,
    private val sampleRate: Int = LocalStt.SAMPLE_RATE
) : AutoCloseable {

    private var session: LocalStt.Session = stt.newSession()
    private var sentenceStartMs = 0L
    private var lastText = ""

    /** 喂一帧；若这句话说完则返回该句，否则返回 null。 */
    fun feed(frame: FloatArray, timeMs: Long): TranscriptSegment? {
        session.accept(frame, sampleRate)
        if (!session.isEndpoint()) return null

        val text = session.text().trim()
        session.reset()
        val start = sentenceStartMs
        sentenceStartMs = timeMs
        return emit(start, timeMs, text)
    }

    /** 一段话结束（下课/长时间静音），把尾巴取出来。 */
    fun flush(timeMs: Long): TranscriptSegment? {
        val text = runCatching { session.finish() }.getOrDefault("").trim()
        runCatching { session.close() }
        session = stt.newSession()
        val start = sentenceStartMs
        sentenceStartMs = timeMs
        return emit(start, timeMs, text)
    }

    private fun emit(start: Long, end: Long, text: String): TranscriptSegment? {
        val cleaned = clean(text)
        if (cleaned.isBlank()) return null
        if (cleaned == lastText) return null
        lastText = cleaned
        return TranscriptSegment(start, end, cleaned)
    }

    /**
     * 识别结果里会混进标点与空格；中文之间不需要空格，
     * 但英文单词之间要保留。这里只压掉中文两侧的空格和重复标点。
     */
    private fun clean(text: String): String = text
        .replace(Regex("\\s+"), " ")
        .replace(Regex("([\\u4e00-\\u9fa5])\\s+"), "$1")
        .replace(Regex("\\s+([\\u4e00-\\u9fa5])"), "$1")
        .replace(Regex("([，。！？、])\\1+"), "$1")
        .trim()

    override fun close() {
        runCatching { session.close() }
    }
}
