package com.luminclass.desktop.core

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate

/**
 * 数据落盘位置。
 *
 * 全部放在 `%LOCALAPPDATA%\LuminClass`（非漫游目录）：课堂机往往是共用机器，
 * 漫游配置会把几百兆的模型和一天的录音同步到域服务器上，那是灾难。
 */
object Paths {
    val data: File = System.getenv("LOCALAPPDATA")
        ?.let { File(it, "LuminClass") }
        ?: File(System.getProperty("user.home"), ".luminclass")

    val config: File get() = File(data, "config.json")
    val sessions: File get() = File(data, "sessions")
    val models: File get() = File(data, "models")
    val logs: File get() = File(data, "logs")
    val queue: File get() = File(data, "queue")

    fun ensure() {
        listOf(data, sessions, models, logs, queue).forEach { if (!it.exists()) it.mkdirs() }
    }

    fun todayDir(date: LocalDate = LocalDate.now()): File =
        File(sessions, date.toString()).also { it.mkdirs() }

    /** 先写临时文件再换名，断电最多丢最后一条，不会留下半截 JSON。 */
    fun writeAtomic(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(text)
        try {
            Files.move(
                tmp.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
        } catch (e: Exception) {
            // 某些文件系统不支持 ATOMIC_MOVE，退化为普通替换
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun log(tag: String, message: String) {
        runCatching {
            logs.mkdirs()
            val file = File(logs, "${LocalDate.now()}.log")
            file.appendText("${java.time.LocalDateTime.now()} [$tag] $message\n")
        }
    }
}
