package com.luminclass.desktop.system

import com.luminclass.desktop.core.Paths
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption

/**
 * 开机自启：写 HKCU\...\Run，不需要管理员权限。
 */
object Startup {
    private const val KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private const val NAME = "LuminClass"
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

    fun isEnabled(): Boolean {
        if (!isWindows) return false
        val out = runCatching {
            ProcessBuilder("reg", "query", KEY, "/v", NAME)
                .redirectErrorStream(true).start().inputStream.bufferedReader().readText()
        }.getOrDefault("")
        return out.contains(NAME, ignoreCase = true)
    }

    fun setEnabled(enabled: Boolean): Boolean {
        if (!isWindows) return false
        return runCatching {
            val cmd = if (enabled) {
                listOf("reg", "add", KEY, "/v", NAME, "/t", "REG_SZ", "/d", "\"${exePath()}\"", "/f")
            } else {
                listOf("reg", "delete", KEY, "/v", NAME, "/f")
            }
            ProcessBuilder(cmd).redirectErrorStream(true).start().waitFor() == 0
        }.getOrDefault(false)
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
