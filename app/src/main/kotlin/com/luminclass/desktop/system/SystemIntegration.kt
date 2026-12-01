package com.luminclass.desktop.system

import com.luminclass.desktop.core.Paths
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption

/** 开机自启：写 HKCU\...\Run，不需要管理员权限。 */
object Startup {
    private const val KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private const val NAME = "LuminClass"
    private val isWindows = System.getProperty("os.name").lowercase().contains("win")

    fun exePath(): String {
        // jpackage 用 jpackage.app-path 指向真实 exe；开发态退回 java 命令
        System.getProperty("jpackage.app-path")?.let { return it }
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

        fun acquire(): SingleInstance {
            Paths.ensure()
            val file = File(Paths.data, "instance.lock")
            val channel = FileChannel.open(
                file.toPath(),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE
            )
            val lock = runCatching { channel.tryLock() }.getOrNull()
            if (lock == null) {
                runCatching {
                    File(Paths.data, "show.flag").writeText(System.currentTimeMillis().toString())
                }
                channel.close()
            }
            return SingleInstance(lock, channel)
        }
    }
}
