package com.luminclass.desktop.core

import java.io.File
import java.time.Instant
import javax.sound.sampled.AudioSystem

/**
 * 启动自检：不依赖 UI、不依赖网络，可在 CI 与老师机器上直接跑。
 *
 * 设计意图有两个：
 * 1. CI 的 Windows runner 没有可见桌面，无法断言"窗口画出来了"，
 *    但可以断言"这个 exe 在这台机器上能起来并把关键运行时检查走完"。
 * 2. 老师报障时，双击 `LuminClass.exe --self-check` 就能拿到一份可贴回的环境报告。
 */
object SelfCheck {

    private data class Item(val name: String, val ok: Boolean, val detail: String)

    fun run(): Int {
        val items = mutableListOf<Item>()

        items += check("os") {
            val os = System.getProperty("os.name") + " " + System.getProperty("os.version")
            val arch = System.getProperty("os.arch")
            "$os / $arch"
        }

        items += check("java") {
            val v = System.getProperty("java.version")
            val vendor = System.getProperty("java.vendor")
            "$v ($vendor)"
        }

        items += check("dataDir") {
            val dir = dataDir()
            if (!dir.exists() && !dir.mkdirs()) error("无法创建 $dir")
            val probe = File(dir, ".write-probe")
            probe.writeText(Instant.now().toString())
            probe.delete()
            dir.absolutePath
        }

        items += check("audioMixers") {
            // 只枚举，不打开设备：CI 机器没有声卡也应通过。
            val mixers = AudioSystem.getMixerInfo()
            "${mixers.size} 个混音器"
        }

        items += check("sherpaNative") {
            when (val r = com.luminclass.desktop.stt.SherpaNative.ensureLoaded()) {
                is com.luminclass.desktop.stt.SherpaNative.Result.Loaded ->
                    "已加载 ${r.platform} → ${r.dir.absolutePath}"
                is com.luminclass.desktop.stt.SherpaNative.Result.Unavailable ->
                    error(r.reason)
                com.luminclass.desktop.stt.SherpaNative.Result.NotTried ->
                    error("未尝试加载")
            }
        }

        val failed = items.count { !it.ok }
        val lines = items.map { "  [${if (it.ok) "OK" else "FAIL"}] ${it.name}: ${it.detail}" } +
            (if (failed == 0) "SELF-CHECK PASSED (${items.size} checks)" else "SELF-CHECK FAILED ($failed/${items.size})")

        lines.forEach(::println)

        // jpackage 产出的是 GUI 子系统程序，标准输出在 CI 里可能拿不到；
        // 结果同时落盘，由调用方读文件判定。
        runCatching {
            val log = File(dataDir(), "selfcheck.log")
            log.parentFile?.mkdirs()
            log.writeText(lines.joinToString("\n") + "\nRESULT=${if (failed == 0) "PASS" else "FAIL"}\n")
        }

        return if (failed == 0) 0 else 1
    }

    private fun check(name: String, block: () -> String): Item =
        runCatching { Item(name, true, block()) }
            .getOrElse { Item(name, false, it.message ?: it::class.simpleName.orEmpty()) }

    /** 数据目录：Windows 用 %LOCALAPPDATA%，其他平台退回用户目录。 */
    fun dataDir(): File {
        val local = System.getenv("LOCALAPPDATA")
        return if (local != null) File(local, "LuminClass")
        else File(System.getProperty("user.home"), ".luminclass")
    }
}
