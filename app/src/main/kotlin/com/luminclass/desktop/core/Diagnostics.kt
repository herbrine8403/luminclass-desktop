package com.luminclass.desktop.core

import com.luminclass.desktop.audio.AudioCapture
import com.luminclass.desktop.bridge.BridgeClient
import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.model.ModelManager
import com.luminclass.desktop.session.SessionStore
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 一键诊断。
 *
 * 为什么要有：现场出问题只能靠「日志在 %LOCALAPPDATA%\\…」这种口头指引，
 * 老师既找不到也发不出来，于是一轮一轮猜。这里把判断问题需要的所有事实
 * 收进一个 txt：版本、系统、配置（密钥打码）、输入设备、桥接原文、
 * 今天的记录、四份日志的尾巴。文件生成后自动在资源管理器里选中，
 * 拖进聊天窗口就能发出来。
 */
object Diagnostics {

    private const val TAIL_LINES = 400

    fun export(engine: Engine? = null): File {
        val now = LocalDateTime.now()
        val sb = StringBuilder()

        sb.appendLine("==== LuminClass 诊断报告 ====")
        sb.appendLine("版本: ${BuildInfo.VERSION}")
        sb.appendLine("时间: ${now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))}")
        sb.appendLine("数据目录: ${Paths.data.absolutePath}")
        sb.appendLine("工作目录: ${System.getProperty("user.dir")}")
        sb.appendLine("系统: ${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}")
        sb.appendLine("Java: ${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
        sb.appendLine("渲染器: ${System.getProperty("skiko.renderApi") ?: "(默认)"}")
        sb.appendLine("LOCALAPPDATA: ${System.getenv("LOCALAPPDATA")}")
        sb.appendLine()

        sb.appendLine("---- 运行状态 ----")
        sb.appendLine(engine?.runtimeSummary() ?: "(未持有引擎实例)")
        sb.appendLine("gui-ready.flag=${File(Paths.data, "gui-ready.flag").isFile}")
        sb.appendLine("software-render.flag=${File(Paths.data, "software-render.flag").isFile}")
        sb.appendLine()

        sb.appendLine("---- 输入设备 ----")
        sb.appendLine(runCatching { AudioCapture.describeDevices() }.getOrElse { "枚举失败: ${it.message}" })
        sb.appendLine()

        sb.appendLine("---- ClassIsland ----")
        val cfg = runCatching { AppConfig.load() }.getOrNull()
        sb.appendLine("bridgePort=${cfg?.bridgePort ?: "?"} mode=${cfg?.bridgeMode ?: "?"}")
        sb.appendLine("health=${runCatching { BridgeClient(cfg?.bridgePort ?: 51823).health() }.getOrNull()}")
        sb.appendLine("state=${runCatching { BridgeClient(cfg?.bridgePort ?: 51823).state() }.getOrNull()}")
        sb.appendLine("dump=${runCatching { BridgeClient(cfg?.bridgePort ?: 51823).dump() }.getOrNull()?.take(1200)}")
        sb.appendLine()

        sb.appendLine("---- 配置（密钥已打码）----")
        cfg?.let { c ->
            sb.appendLine("className=${c.className} classId=${c.classId} teacher=${c.teacher}")
            sb.appendLine("silent=${c.silent} autoStart=${c.autoStart} screenshots=${c.screenshots} " +
                "interval=${c.screenshotIntervalSec}s saveAudio=${c.saveAudio} mode=${c.bridgeMode}")
            // 「开机还是弹界面」十次里有九次是注册表那条命令没带 --autostart，
            // 现场问一句「注册表里是啥」比猜半天快。
            sb.appendLine("开机自启=${com.luminclass.desktop.system.Startup.describe()} " +
                "注册表命令=${com.luminclass.desktop.system.Startup.readValue() ?: "(无)"}")
            sb.appendLine("model=${ModelManager.label(ModelManager.activeDir())} " +
                "dir=${ModelManager.activeDir()?.absolutePath ?: "未找到"}")
            sb.appendLine("modelUrl=${c.modelUrl}")
            sb.appendLine("serverUrl=${c.serverUrl} serverKey=${mask(c.serverKey)}")
            sb.appendLine("agnes.baseUrl=${c.agnes.baseUrl} model=${c.agnes.model} " +
                "dailyLimit=${c.agnes.dailyLimit} apiKey=${mask(c.agnes.apiKey)}")
            sb.appendLine("课表:")
            c.timetable.sortedBy { it.index }.forEach { p ->
                sb.appendLine("  ${p.index} ${p.start}-${p.end} ${p.subject}")
            }
        } ?: sb.appendLine("读取配置失败")
        sb.appendLine()

        sb.appendLine("---- 今天的记录 ----")
        val today = LocalDate.now().toString()
        val records = runCatching { SessionStore.loadAll(today) }.getOrDefault(emptyList())
        if (records.isEmpty()) sb.appendLine("(无)")
        records.forEach { r ->
            sb.appendLine("  ${r.id} | ${r.subject} | ${r.startAt} → ${r.endAt ?: "进行中"} | ${r.state} | " +
                "${r.segments.size} 句 | ${r.speechMs / 1000}s | ${r.shots.size} 张图 | note=${r.note}")
        }
        sb.appendLine()

        sb.appendLine("---- 日志 ----")
        for (name in listOf("boot.log", "boot.prev.log", "launcher.log", "app.log", "fatal.log")) {
            val f = File(Paths.data, name)
            sb.appendLine("======== $name (${if (f.isFile) "${f.length()} 字节" else "不存在"}) ========")
            if (f.isFile) sb.appendLine(tail(f, TAIL_LINES))
            sb.appendLine()
        }
        val daily = File(Paths.logs, "$today.log")
        sb.appendLine("======== logs/$today.log (${if (daily.isFile) "${daily.length()} 字节" else "不存在"}) ========")
        if (daily.isFile) sb.appendLine(tail(daily, TAIL_LINES * 2))

        val out = File(Paths.data, "诊断-${now.format(DateTimeFormatter.ofPattern("MMdd-HHmmss"))}.txt")
        out.parentFile?.mkdirs()
        out.writeText(sb.toString())
        Paths.log("diag", "已导出诊断报告 ${out.absolutePath}")
        return out
    }

    /** 打开数据目录：launcher.log / boot.log / app.log 在这里，logs/ 下是引擎日志。 */
    fun openFolder(dir: File = Paths.data) {
        runCatching { java.awt.Desktop.getDesktop().open(dir) }
            .onFailure { runCatching { ProcessBuilder("explorer.exe", dir.absolutePath).start() } }
    }

    /** 在资源管理器里定位到文件（Windows）。失败就退回打开目录。 */
    fun reveal(file: File) {
        runCatching {
            ProcessBuilder("explorer.exe", "/select,${file.absolutePath}").start()
        }.onFailure {
            runCatching { java.awt.Desktop.getDesktop().open(file.parentFile) }
        }
    }

    private fun tail(file: File, lines: Int): String = runCatching {
        file.readLines().takeLast(lines).joinToString("\n")
    }.getOrDefault("(读取失败)")

    private fun mask(s: String): String = when {
        s.isBlank() -> "(空)"
        s.length <= 6 -> "***"
        else -> s.take(4) + "***" + s.takeLast(2)
    }
}
