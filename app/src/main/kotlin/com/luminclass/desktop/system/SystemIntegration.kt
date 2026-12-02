package com.luminclass.desktop.system

import com.luminclass.desktop.core.Paths
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption

/**
 * 开机自启：写 HKCU\...\Run，不需要管理员权限。
 *
 * 命令行里必须带 [ARG]。0.2.11 之前写的是裸 exe 路径，于是每次开机都
 * 把主界面推到屏幕中央——老师一进教室就是「程序自己开着」。
 * 加参数后由 JVM 侧决定窗口初始不可见，把「自启」和「打开」彻底分开。
 */
object Startup {
    private const val KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private const val NAME = "LuminClass"

    /** 自启标记。启动器认这一条走静默分支，见 launcher/launcher.c 的 guiSwitchOnly()。 */
    private const val ARG = "--autostart"

    private val isWindows = System.getProperty("os.name").lowercase().contains("win")

    /**
     * 要写进注册表的那条命令。
     *
     * 必须是启动器 exe，不能是 javaw——我们的启动器把工作目录设成安装目录，
     * 所以 exe 就在 user.dir 旁边直接判断即可（这条路径带中文也没关系，
     * 注册表本来就是 UTF-16）。以前退回 `ProcessHandle.command()` 会写进
     * runtime\bin\javaw.exe，开机时 javaw 没有主类，等于自启失效。
     */
    fun exePath(): String {
        System.getProperty("jpackage.app-path")?.let { if (File(it).isFile) return it }

        val cwd = System.getProperty("user.dir")
        if (cwd != null) {
            val exe = File(cwd, "LuminClass.exe")
            if (exe.isFile) return exe.absolutePath
        }

        val cmd = ProcessHandle.current().info().command().orElse("")
        return cmd.ifBlank { "javaw" }
    }

    /** 注册表里那条命令的原文；没配自启时返回 null。 */
    fun readValue(): String? {
        if (!isWindows) return null
        val out = runReg(listOf("query", KEY, "/v", NAME)) ?: return null
        // reg 的输出是系统 ANSI 编码，中文路径读进来会花，但路径不影响判断：
        // 我们只关心「参数在不在」，不解析路径本身。
        val line = out.lineSequence().firstOrNull {
            it.contains(NAME, ignoreCase = true) && it.contains("REG_SZ", ignoreCase = true)
        } ?: return null
        return line.substringAfter("REG_SZ", "").trim().ifBlank { null }
    }

    fun isEnabled(): Boolean = readValue() != null

    fun setEnabled(enabled: Boolean): Boolean {
        if (!isWindows) return false
        if (!enabled) {
            runReg(listOf("delete", KEY, "/v", NAME, "/f"))
            return readValue() == null
        }
        // 优先走 .reg 导入。
        //
        // 为什么不直接 `reg add /d "..."`：这个值**既含空格又含内层引号**
        // （"C:\Program Files\...\LuminClass.exe" --autostart），Java 传到
        // reg.exe 中间要过一层命令行转义，转坏了就是「命令返回 0、值却没落地」。
        // 0.2.12 的 CI 正是这么挂的：boot.log 里 registry=未启用，reg query 全空。
        // .reg 是纯文本，引号和反斜杠只按文件格式转义一次，稳得多。
        if (importReg()) return true
        // 兜底：万一 .reg 被组策略拦了，再试命令行写法，但仍以「读回来对不对」为准
        runReg(listOf("add", KEY, "/v", NAME, "/t", "REG_SZ", "/d", "\"${exePath()}\" $ARG", "/f"))
        return readValue()?.contains(ARG) == true
    }

    /**
     * 用 .reg 文件写一遍。
     *
     * 内容全是 ASCII 时 reg import 也要 UTF-16LE + BOM 才稳（路径里可能有中文），
     * 所以自己写 BOM，不能指望 writeText 帮忙。
     */
    private fun importReg(): Boolean {
        val exe = exePath().replace("\\", "\\\\")
        val content = buildString {
            append("Windows Registry Editor Version 5.00\r\n\r\n")
            append("[HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Run]\r\n")
            // 值里的引号要写成 \" ，这是 .reg 格式的规定
            append("\"$NAME\"=\"\\\"$exe\\\" $ARG\"\r\n")
        }
        val file = File(Paths.data, "autostart.reg")
        return runCatching {
            file.outputStream().use { os ->
                os.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte())) // UTF-16LE BOM
                os.write(content.toByteArray(Charsets.UTF_16LE))
            }
            runReg(listOf("import", file.absolutePath)) != null &&
                readValue()?.contains(ARG) == true
        }.also { file.delete() }.getOrDefault(false)
    }

    /** 跑一次 reg.exe，返回它的输出；失败返回 null。全程留日志，现场只看 boot.log。 */
    private fun runReg(args: List<String>): String? = runCatching {
        val cmd = listOf(regExe()) + args
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        Paths.log("startup", "reg ${args.firstOrNull()} → exit=$code out=${out.trim().take(300)}")
        if (code == 0) out else null
    }.onFailure {
        Paths.log("startup", "reg 调用异常: ${it::class.simpleName}: ${it.message}")
    }.getOrNull()

    /** reg.exe 的绝对路径。依赖 PATH 在某些机器上会静默失败，宁可拼死路径。 */
    private fun regExe(): String {
        val root = System.getenv("SystemRoot") ?: System.getenv("windir")
        if (root != null) {
            val f = File(root, "System32\\reg.exe")
            if (f.isFile) return f.absolutePath
        }
        return "reg"
    }

    /**
     * 让注册表和配置对齐。
     *
     * 每次启动都调用：老版本留下的「裸路径」这一条只有在这里才会被改写，
     * 用户升级完客户端、下次开机就静默了，不用手动关一次再开一次。
     */
    fun apply(enabled: Boolean): Boolean {
        if (!isWindows) return false
        if (!enabled) return setEnabled(false)

        val cur = readValue()
        if (cur != null && cur.contains(ARG) && cur.contains("LuminClass.exe", ignoreCase = true)) {
            return true // 已经是对的形式，别再动注册表
        }
        return setEnabled(true)
    }

    /** 给 boot.log 和设置页看的一句话，不解析路径（编码不可靠）。 */
    fun describe(): String {
        if (!isWindows) return "非 Windows"
        val v = readValue() ?: return "未启用"
        return if (v.contains(ARG)) "已启用 · 静默" else "已启用但缺 $ARG（本次已重写）"
    }
}

/**
 * 单实例。
 *
 * 需求里没有托盘，老师「再双击一次」是最自然的唤起方式；
 * 所以第二个实例不报错、不弹窗，只把「显示主界面」的旗标写进文件，然后退出，
 * 由常驻实例轮询到旗标后把窗口亮出来。
 */
class SingleInstance private constructor(private val lock: FileLock?, private val channel: FileChannel?) {

    val isPrimary: Boolean get() = lock != null

    fun close() {
        runCatching { lock?.release() }
        runCatching { channel?.close() }
    }

    companion object {
        /** 常驻实例轮询：一旦有人再次双击，就把窗口亮出来。 */
        fun showRequested(): Boolean {
            val flag = File(Paths.data, "show.flag")
            return if (flag.isFile) {
                flag.delete()
                true
            } else false
        }

        /** 常驻实例已经把窗口亮出来了，给第二个实例回个话。 */
        fun ackShow() {
            runCatching {
                File(Paths.data, "show.ack").writeText(System.currentTimeMillis().toString())
            }
        }

        /**
         * 第二个实例：请求显示主界面，并等常驻实例应答。
         *
         * 返回 false 意味着「有人占着锁但不理人」——旧版本残留、或进程卡死。
         * 这种情况必须给用户一句人话，否则就是「双击没反应」。
         */
        fun requestShow(timeoutMs: Long = 4000): Boolean {
            Paths.ensure()
            val ack = File(Paths.data, "show.ack")
            runCatching { ack.delete() }
            runCatching {
                File(Paths.data, "show.flag").writeText(System.currentTimeMillis().toString())
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (ack.isFile) {
                    runCatching { ack.delete() }
                    return true
                }
                Thread.sleep(100)
            }
            return false
        }

        fun acquire(): SingleInstance {
            Paths.ensure()
            val file = File(Paths.data, "instance.lock")
            val channel = FileChannel.open(
                file.toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE
            )
            val lock = runCatching { channel.tryLock() }.getOrNull()
            if (lock == null) channel.close()
            return SingleInstance(lock, channel)
        }
    }
}
