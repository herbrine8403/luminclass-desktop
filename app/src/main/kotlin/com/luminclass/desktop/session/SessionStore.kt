package com.luminclass.desktop.session

import com.luminclass.desktop.core.Paths
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate

/**
 * 记录存储：一天一个目录，一节课一个 JSON。
 *
 * 用文件而不是数据库，理由很实际：课堂机随时可能被关机、切电、装还原卡。
 * 单文件写入 + 原子换名，坏也只会坏一节，不会毁掉整天；老师也能直接翻看。
 */
object SessionStore {
    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun dir(date: String): File = File(Paths.sessions, date)

    fun save(record: LessonRecord) {
        val file = File(dir(record.date), "${record.id}.json")
        Paths.writeAtomic(file, json.encodeToString(LessonRecord.serializer(), record))
    }

    fun loadAll(date: String): List<LessonRecord> {
        val d = dir(date)
        if (!d.isDirectory) return emptyList()
        return d.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.mapNotNull { f ->
                runCatching { json.decodeFromString(LessonRecord.serializer(), f.readText()) }
                    .onFailure { Paths.log("store", "读取失败 ${f.name}: ${it.message}") }
                    .getOrNull()
            }
            ?.sortedBy { it.startAt }
            ?: emptyList()
    }

    fun load(id: String, date: String): LessonRecord? {
        val file = File(dir(date), "$id.json")
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(LessonRecord.serializer(), file.readText()) }.getOrNull()
    }

    /** 最近若干天里尚未同步的记录，用于断网补传。 */
    fun pendingUpload(days: Int = 14): List<LessonRecord> {
        val today = LocalDate.now()
        return (0 until days).flatMap { back ->
            loadAll(today.minusDays(back.toLong()).toString())
        }.filter { it.state == LessonState.SUMMARIZED || it.state == LessonState.TRANSCRIBED }
            .filter { it.endAt != null }
    }

    /** 启动时把上次没收尾的课标成 INTERRUPTED，交给引擎补收尾。 */
    fun markInterrupted(): List<LessonRecord> {
        val today = LocalDate.now().toString()
        val broken = loadAll(today).filter { it.state == LessonState.RECORDING }
        broken.forEach {
            it.state = LessonState.INTERRUPTED
            it.note = "上次运行异常结束，已保留已转写部分"
            save(it)
        }
        return broken
    }
}
