package com.luminclass.desktop.stt

import com.luminclass.desktop.core.Paths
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
    private var lastResetMs = 0L

    /**
     * 一句话最长只让识别器自己攒 60 秒。
     *
     * 教室里空调声、翻书声不断，端点检测可能很长时间不触发，stream 里的特征
     * 就会一路涨。8 GB 的办公机连开八小时，这个必须兜住。
     */
    private val maxSegmentMs = 60_000L

    /** 喂一帧；若这句话说完则返回该句，否则返回 null。 */
    fun feed(frame: FloatArray, timeMs: Long): TranscriptSegment? {
        session.accept(frame, sampleRate)

        if (session.isEndpoint()) {
            val text = session.text().trim()
            session.reset()
            val start = sentenceStartMs
            sentenceStartMs = timeMs
            lastResetMs = timeMs
            return emit(start, timeMs, text)
        }

        if (timeMs - lastResetMs > maxSegmentMs) {
            // 没等到端点也要收：宁可切一半，也不能让内存一直涨
            Paths.log("stt", "超过 ${maxSegmentMs / 1000}s 未见端点，强制收一句")
            return flush(timeMs)
        }
        return null
    }

    /** 一段话结束（下课/长时间静音），把尾巴取出来。 */
    fun flush(timeMs: Long): TranscriptSegment? {
        val text = runCatching { session.finish() }.getOrDefault("").trim()
        runCatching { session.close() }
        session = stt.newSession()
        lastResetMs = timeMs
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
     * 识别结果里每个 token 都带前导空格，中文之间不该有空格，英文单词之间必须留。
     *
     * 只在「空格两边都是中文或中文标点」时才压掉。早先是无条件压，
     * 结果中英混排的句子被粘成「是Monday，today is 礼拜二」，读起来费劲。
     */
    private fun clean(text: String): String = text
        .replace(Regex("\\s+"), " ")
        .replace(
            Regex("([\\u4e00-\\u9fa5，。！？、；：])\\s+(?=[\\u4e00-\\u9fa5，。！？、；：])"),
            "$1"
        )
        .replace(Regex("([，。！？、])\\1+"), "$1")
        .trim()

    override fun close() {
        runCatching { session.close() }
    }
}
