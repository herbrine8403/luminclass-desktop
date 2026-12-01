package com.luminclass.desktop.core

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate

/**
 * 数据落盘位置。
 *
 * 放在 `%LOCALAPPDATA%\LuminClassData`（非漫游）：课堂机往往是共用机器，
 * 漫游配置会把几百兆的模型和一天的录音同步到域服务器上，那是灾难。
 *
 * 为什么是 `LuminClassData` 而不是 `LuminClass`：jpackage 的 per-user 安装
 * 默认就落在 `%LOCALAPPDATA%\LuminClass`，两者重合会出事——
 * 升级安装时 WiX 把 sessions/models 当成计划外的多余文件，
 * 卸载时更会直接把一整天的课堂录音删干净。
 */
object Paths {
    val data: File = System.getenv("LOCALAPPDATA")
        ?.let { File(it, "LuminClassData") }
        ?: File(System.getProperty("user.home"), ".luminclass")

    /** 0.2.1 之前数据写在安装目录里，首次启动时搬过来。 */
    private val legacyData: File? = System.getenv("LOCALAPPDATA")?.let { File(it, "LuminClass") }

    /** 只搬自己的东西；安装目录里还有 app/runtime/卸载程序，绝不能碰。 */
    private val legacyEntries = listOf(
        "config.json", "sessions", "models", "logs", "queue",
        "ai-usage.txt", "show.flag", "bridge-dump.json", "model.log"
    )

    val config: File get() = File(data, "config.json")
    val sessions: File get() = File(data, "sessions")
    val models: File get() = File(data, "models")
    val logs: File get() = File(data, "logs")
    val queue: File get() = File(data, "queue")

    fun ensure() {
        migrateLegacyData()
        listOf(data, sessions, models, logs, queue).forEach { if (!it.exists()) it.mkdirs() }
    }

    /**
     * 把数据从旧的 `%LOCALAPPDATA%\LuminClass` 搬到新目录。
     *
     * 放在 ensure() 里同步执行：模型有几百兆，跨目录 rename 一般是同盘的
     * 原子移动，很快；真跨盘了也只是一次性开销，比丢数据强。
     */
    private fun migrateLegacyData() {
        val old = legacyData ?: return
        if (!old.isDirectory || old.absolutePath == data.absolutePath) return
        for (name in legacyEntries) {
            val src = File(old, name)
            if (!src.exists()) continue
            val dst = File(data, name)
            if (dst.exists()) continue
            runCatching {
                data.mkdirs()
                if (!src.renameTo(dst)) src.copyRecursively(dst, overwrite = false)
            }.onFailure {
                // 这里不能用 log()：它会把 data/logs 提前建出来，
                // 导致白名单里的 logs 目录被判定为"已存在"而跳过迁移。
                System.err.println("迁移 $name 失败: ${it.message}")
            }
        }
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
