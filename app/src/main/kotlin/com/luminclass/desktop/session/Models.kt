package com.luminclass.desktop.session

import kotlinx.serialization.Serializable

@Serializable
enum class LessonState {
    RECORDING,
    TRANSCRIBED,
    SUMMARIZED,
    SYNCED,
    /** 上次没正常收尾（关机、崩溃、拔电），启动时补收尾。 */
    INTERRUPTED
}

@Serializable
data class TranscriptSegment(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

@Serializable
data class ShotRef(
    val file: String,
    val atMs: Long,
    val hash: String
)

/**
 * 一节课的记录。标题、科目由课表或 ClassIsland 提供，正文只有转写与摘要。
 * 音频默认不落盘（见 AppConfig.saveAudio）。
 */
@Serializable
data class LessonRecord(
    val id: String,
    val date: String,
    val classId: String,
    val className: String,
    val index: Int,
    val subject: String,
    val startAt: String,
    var endAt: String? = null,
    var state: LessonState = LessonState.RECORDING,
    val segments: MutableList<TranscriptSegment> = mutableListOf(),
    val shots: MutableList<ShotRef> = mutableListOf(),
    var summary: String? = null,
    var summaryModel: String? = null,
    var speechMs: Long = 0,
    var syncedAt: String? = null,
    var note: String? = null
) {
    val text: String
        get() = segments.joinToString("\n") { it.text }

    fun transcriptForPrompt(maxChars: Int = 6000): String {
        if (text.length <= maxChars) return text
        // 超长时均匀抽样，保住开头与结尾，避免摘要只看前十分钟
        val sb = StringBuilder()
        sb.appendLine(text.take(maxChars / 3))
        sb.appendLine("……（中间省略）……")
        sb.appendLine(text.takeLast(maxChars / 3))
        return sb.toString()
    }
}
