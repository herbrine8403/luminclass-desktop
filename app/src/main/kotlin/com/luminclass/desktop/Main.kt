package com.luminclass.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.loadImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.luminclass.desktop.audio.AudioCapture
import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.core.BuildInfo
import com.luminclass.desktop.core.Diagnostics
import com.luminclass.desktop.core.Engine
import com.luminclass.desktop.core.ExportTest
import com.luminclass.desktop.core.Paths
import com.luminclass.desktop.core.PipelineTest
import com.luminclass.desktop.core.SessionTest
import com.luminclass.desktop.core.ScheduleTest
import com.luminclass.desktop.core.SelfCheck
import com.luminclass.desktop.model.ModelManager
import com.luminclass.desktop.stt.LocalStt
import com.luminclass.desktop.system.SingleInstance
import com.luminclass.desktop.system.Startup
import com.luminclass.desktop.ui.LuminClassApp
import com.luminclass.desktop.ui.theme.LuminClassTheme
import kotlinx.coroutines.delay
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime
import kotlin.math.sqrt
import kotlin.system.exitProcess

/**
 * 入口。
 *
 * 无头模式都把结果写进 `%LOCALAPPDATA%\LuminClassData\*.log`（见 [Paths.data]）：
 * jpackage 产出的是 GUI 子系统程序，CI 里拿不到 stdout，只能落盘再读文件断言。
 *
 * 双击启动这条路尤其不能"静默失败"：javaw 没有控制台，异常默认凭空消失，
 * 用户只看到"双击没反应"。所以这里全程落 [bootLog]，未捕获异常另外写
 * fatal.log 并弹一个能截图的对话框。
 */
fun main(args: Array<String>) {
    // 必须赶在 Skiko 第一次取渲染器之前设置，所以放在方法第一行。
    // 启动器在硬件渲染失败会自动带这个参数重试一次（见 launcher/launcher.c）。
    if (args.contains("--software-render")) {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        System.setProperty("sun.java2d.opengl", "false")
        System.setProperty("sun.java2d.d3d", "false")
    }

    // 这些只是「怎么启动」的开关，不算无头任务，去掉它们后还有参数才是命令行模式。
    val switches = setOf("--software-render", "--autostart", "--hidden")

    // 开机自启：窗口一次都不许出现，出了事也不弹框——老师开机去倒水了，
    // 弹出来的框只会挡住下一个用电脑的人。
    val silentStart = args.any { it == "--autostart" || it == "--hidden" }

    // 带其它参数即无头模式：出错只落日志，绝不弹框，否则 CI 会卡在对话框上。
    val interactive = !silentStart && args.none { it !in switches }
    installCrashHandler(interactive)

    Paths.ensure()
    // 上一次的 boot.log 留一份再清空：现场重启一次就把崩溃前的现场抹了，
    // 只剩「这次启动正常」，等于自己把证据擦了。
    runCatching {
        if (bootLogFile.isFile && bootLogFile.length() > 0) {
            bootLogFile.copyTo(java.io.File(bootLogFile.parentFile, "boot.prev.log"), overwrite = true)
        }
    }
    runCatching { bootLogFile.writeText("") }
    bootLog("version=${BuildInfo.VERSION}")
    bootLog("start args=${args.joinToString(" ")}")
    bootLog("os=${System.getProperty("os.name")} ${System.getProperty("os.version")}")
    bootLog("java=${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
    bootLog("data=${Paths.data.absolutePath}")
    bootLog("user.dir=${System.getProperty("user.dir")}")
    bootLog("renderApi=${System.getProperty("skiko.renderApi") ?: "(default)"}")
    bootLog("screen=${runCatching { java.awt.Toolkit.getDefaultToolkit().screenSize }.getOrNull()}")

    when {
        args.contains("--self-check") -> exitProcess(SelfCheck.run())

        args.firstOrNull() == "--transcribe" -> {
            val modelDir = File(args.getOrNull(1) ?: "")
            val wav = File(args.getOrNull(2) ?: "")
            exitProcess(transcribeToFile(modelDir, wav))
        }

        args.firstOrNull() == "--pipeline-test" -> {
            val wav = File(args.getOrNull(1) ?: "")
            val modelDir = args.getOrNull(2)?.let(::File) ?: ModelManager.activeDir() ?: ModelManager.primaryDir()
            exitProcess(PipelineTest.run(wav, modelDir))
        }

        args.firstOrNull() == "--session-test" -> {
            val wav = File(args.getOrNull(1) ?: "")
            val modelDir = args.getOrNull(2)?.let(::File) ?: ModelManager.activeDir() ?: ModelManager.primaryDir()
            exitProcess(SessionTest.run(wav, modelDir))
        }

        args.contains("--schedule-test") -> exitProcess(ScheduleTest.run())

        args.contains("--export-test") -> exitProcess(ExportTest.run())

        // 界面进不去时的兜底：命令行跑一次，报告落在数据目录里
        args.contains("--diag") -> {
            val f = runCatching { Diagnostics.export(null) }
            f.onSuccess {
                println("诊断报告：${it.absolutePath}")
                // 装出来的 exe 是 GUI 子系统，在 PowerShell 里跑根本不显示 stdout，
                // 光 println 等于石沉大海。直接把文件在资源管理器里选出来，有没有控制台都能用。
                runCatching { Diagnostics.reveal(it) }
            }
            f.onFailure { println("导出失败：${it.message}") }
            exitProcess(if (f.isSuccess) 0 else 2)
        }

        args.firstOrNull() == "--ensure-model" -> {
            val cfg = AppConfig.load()
            val dir = ModelManager.ensure(ModelManager.PRIMARY, cfg.modelUrl, cfg.modelSha256) { p, m ->
                println("$m (${(p * 100).toInt()}%)")
            }
            val log = File(Paths.data, "model.log")
            log.writeText(if (dir != null) "MODEL=${dir.absolutePath}\nRESULT=PASS\n" else "RESULT=FAIL\n")
            exitProcess(if (dir != null) 0 else 2)
        }

        args.firstOrNull() == "--mic-test" -> {
            val seconds = args.getOrNull(1)?.toIntOrNull() ?: 3
            exitProcess(micTest(seconds))
        }

        else -> exitProcess(runGui(silentStart))
    }
}

private fun runGui(silentStart: Boolean = false): Int {
    val instance = SingleInstance.acquire()
    if (!instance.isPrimary) {
        // 开机自启时发现已经有一个在跑：什么都不做。
        // 这里绝不能走 requestShow——否则会在开机那一刻把窗口弹出来，
        // 正好是这次要根除的那个画面。
        if (silentStart) {
            bootLog("自启：已有实例在运行，静默退出")
            markGuiReady()
            return 0
        }
        // 已有一个常驻实例：请它把窗口亮出来，自己立刻退出。
        // 对方没应答（旧版本残留、或进程卡死）时要说人话，不能继续装死。
        val ack = runCatching { SingleInstance.requestShow() }.getOrDefault(false)
        bootLog("第二个实例：请求显示主界面，应答=$ack")
        if (!ack) reportStaleInstance()
        // 界面已经由常驻实例显示着了，对启动器来说这就是「有界面」
        markGuiReady()
        return 0
    }

    val config = runCatching { AppConfig.load() }.getOrElse {
        reportFatal("读取配置失败", it, interactive = !silentStart)
        return 2
    }
    // 每次启动都重写一遍：老版本写进注册表的是不带参数的裸 exe 路径，
    // 光靠升级客户端不会自己变，重写一次开机才会真的静默。
    val regOk = runCatching { Startup.apply(config.autoStart) }.getOrDefault(false)
    bootLog("autostart=${config.autoStart} silent=${config.silent} silentStart=$silentStart")
    bootLog("registry 写入=$regOk 状态=${Startup.describe()} config=${Paths.config.absolutePath}")

    return try {
        application {
            bootLog("application 已进入")
            val engine = remember { Engine(config) }
            // 开机自启：一帧都不画。之前这里写死 true，注册表里也只有裸 exe 路径，
            // 结果就是开机后主界面直接怼在屏幕上，谁路过都能看见。
            var windowVisible by remember { mutableStateOf(!silentStart) }

            DisposableEffect(Unit) {
                // 任何一个子系统（Hub 客户端、麦克风、模型）起不来，都不该让整个界面
                // 下不来台：Compose 会把组合期的异常吞成 "Error was captured in
                // composition."，进程照样 exit 0，用户看到的就是一片什么都没有。
                runCatching { engine.start() }.onFailure {
                    bootLog("engine.start 失败: ${it::class.simpleName}: ${it.message}")
                    Paths.log("engine", "start 失败: ${it.message}")
                }
                onDispose {
                    engine.stop()
                    instance.close()
                }
            }

            // 静默启动没有窗口可画，就无从确认「组合期没被吞异常」。
            // 引擎（麦克风、模型、课表）起来了对自启来说就够了，用它当凭证。
            LaunchedEffect(Unit) {
                if (silentStart) {
                    delay(1500)
                    markGuiReady()
                    bootLog("静默启动：引擎已就绪，窗口未显示（双击图标可唤出）")
                }
            }

            LaunchedEffect(Unit) {
                while (true) {
                    if (SingleInstance.showRequested()) {
                        windowVisible = true
                        runCatching { SingleInstance.ackShow() }
                        bootLog("收到二次启动请求，主界面已唤回")
                    }
                    delay(1000)
                }
            }

            val windowState = rememberWindowState(width = 1180.dp, height = 800.dp)
            // 注意：这里不能用 if (visible) 包住 Window——Compose Desktop 在最后一个窗口
            // 离开组合时会结束 application，后台就没人录了。必须用 visible 参数隐藏。
            Window(
                onCloseRequest = {
                    // 静默运行：关窗口不退出，后台继续录；再双击 exe 即可唤回
                    if (config.silent) {
                        windowVisible = false
                        bootLog("窗口已隐藏（后台继续运行，双击 exe 可唤回）")
                    } else {
                        exitProcess(0)
                    }
                },
                visible = windowVisible,
                state = windowState,
                // 标题带版本号：装了半天还是旧版的时候，看一眼标题栏就能确认，
                // 不用再翻日志、翻「应用和功能」——这两处对不上过好几次。
                title = "LuminClass v${com.luminclass.desktop.core.BuildInfo.VERSION}",
                icon = appIcon
            ) {
                LaunchedEffect(Unit) {
                    // 界面真的画出来了。除了写日志，还要落一个 flag 文件：
                    // 启动器只看退出码会被 Compose 骗（组合异常 → exit 0），
                    // 有了这个文件才能区分「真出界面」和「白屏后静默退出」。
                    markGuiReady()
                }
                LuminClassTheme {
                    LuminClassApp(engine)
                }
            }
        }
        0
    } catch (t: Throwable) {
        // 走到这里说明窗口根本没建起来：写 fatal.log，弹框，让启动器看到非零退出码后
        // 自动换软件渲染重试一次。
        reportFatal("GUI 启动失败", t, interactive = !silentStart)
        2
    }
}

/**
 * 「界面确实出来了」的凭证，给启动器看。
 *
 * 为什么需要它：Compose 在组合期抛异常时只打印 "Error was captured in
 * composition."，然后把 application 正常结束掉，进程退出码是 0。启动器
 * 如果只看退出码，就会把「白屏后悄悄退出」当成启动成功，用户那边就是
 * 双击一下，什么都不发生，也没有任何提示。
 */
internal fun markGuiReady() {
    runCatching { File(Paths.data, "gui-ready.flag").writeText(System.currentTimeMillis().toString()) }
    bootLog("GUI=ready")
}

/** 写启动引导日志：从双击到界面出现的每一步都留痕，避免"没反应"无从下手。 */
internal val bootLogFile: File by lazy { File(Paths.data, "boot.log") }

internal fun bootLog(message: String) {
    runCatching {
        bootLogFile.appendText("${LocalDateTime.now()} $message\n")
    }
}

private fun installCrashHandler(interactive: Boolean) {
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        reportFatal("未捕获异常 @${thread.name}", error, interactive)
    }
}

/** 把异常同时写进 fatal.log 和界面——老师截个图就能定位，不用远程桌面。 */
internal fun reportFatal(where: String, error: Throwable, interactive: Boolean) {
    val stack = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
    val text = buildString {
        appendLine("time=${LocalDateTime.now()}")
        appendLine("where=$where")
        appendLine("os=${System.getProperty("os.name")} ${System.getProperty("os.version")}")
        appendLine("java=${System.getProperty("java.version")} (${System.getProperty("java.vendor")})")
        appendLine("renderApi=${System.getProperty("skiko.renderApi") ?: "(default)"}")
        appendLine("user.dir=${System.getProperty("user.dir")}")
        appendLine("headless=${runCatching { java.awt.GraphicsEnvironment.isHeadless() }.getOrNull()}")
        appendLine(stack)
    }
    runCatching { File(Paths.data, "fatal.log").appendText(text + "\n") }
    Paths.log("fatal", "$where: ${error::class.simpleName}: ${error.message}")
    bootLog("FATAL $where: ${error::class.simpleName}: ${error.message}")

    if (!interactive) return
    runCatching {
        javax.swing.JOptionPane.showMessageDialog(
            null,
            "LuminClass 没能启动：${error.message ?: error::class.simpleName}\n\n" +
                "详细信息已写入\n%LOCALAPPDATA%\\LuminClassData\\fatal.log\n\n" +
                "请截下这张图发给开发者。",
            "LuminClass",
            javax.swing.JOptionPane.ERROR_MESSAGE
        )
    }
}

/** 二次双击但老进程不理会时的提示：这是"双击没反应"的常见真相。 */
private fun reportStaleInstance() {
    val msg = "检测到 LuminClass 已在后台运行，但它没有响应这次唤回。\n\n" +
        "多半是旧版本残留的进程。请打开任务管理器结束 LuminClass，\n" +
        "或直接重启电脑，然后再双击一次。\n\n" +
        "日志：%LOCALAPPDATA%\\LuminClassData\\launcher.log"
    runCatching {
        javax.swing.JOptionPane.showMessageDialog(
            null, msg, "LuminClass", javax.swing.JOptionPane.WARNING_MESSAGE
        )
    }
}

/**
 * 窗口图标。exe 的图标由 launcher.rc 嵌进 PE 资源，这里管的是标题栏和 Alt+Tab；
 * 加载失败不能让整个界面起不来，所以全程 runCatching。
 */
private val appIcon: Painter? by lazy {
    runCatching {
        val stream = ClassLoader.getSystemClassLoader().getResourceAsStream("icon.png")
            ?: return@runCatching null
        stream.use { BitmapPainter(loadImageBitmap(it)) }
    }.getOrNull()
}

private fun transcribeToFile(modelDir: File, wav: File): Int {
    val log = File(Paths.data, "transcribe.log")
    return runCatching {
        LocalStt.open(modelDir).use { stt ->
            val text = stt.transcribeWav(wav)
            log.writeText("TEXT=$text\nRESULT=${if (text.isNotBlank()) "PASS" else "EMPTY"}\n")
            println("TEXT=$text")
        }
        0
    }.getOrElse {
        log.writeText("ERROR=${it.message}\nRESULT=FAIL\n")
        System.err.println("转写失败: ${it.message}")
        2
    }
}

/** 现场排障：录 N 秒，报告设备名与响度。麦克风被系统隐私设置挡住时这里会直接报错。 */
private fun micTest(seconds: Int): Int {
    val log = File(Paths.data, "mic.log")
    val sb = StringBuilder()
    val cfg = runCatching { AppConfig.load() }.getOrDefault(AppConfig())
    return try {
        var frames = 0
        var energy = 0.0
        // 跟随设置里选定的设备：否则「设置里选了 USB 麦，--mic-test 却测的是板载麦」，
        // 测出来是 PASS，上课录出来还是空的。
        val cap = AudioCapture(preferred = cfg.audioDevice)
        sb.appendLine("configured=${cfg.audioDevice.ifBlank { "（自动）" }}")
        sb.appendLine("devices:")
        sb.append(AudioCapture.describeDevices())
        cap.start(
            onFrame = { frame ->
                frames++
                for (v in frame) energy += v * v
            },
            onError = { msg -> sb.appendLine("采集错误=$msg") }
        )
        Thread.sleep(seconds * 1000L)
        cap.stop()
        val rms = if (frames > 0) sqrt(energy / (frames * 320)).toFloat() else 0f
        val db = 20 * kotlin.math.log10(maxOf(rms, 1e-6f))
        sb.appendLine("device=${cap.deviceName}")
        if (cap.fallbackReason.isNotBlank()) sb.appendLine("fallback=${cap.fallbackReason}")
        sb.appendLine("sourceRate=${cap.sourceRate}")
        sb.appendLine("frames=$frames (~${frames * 20 / 1000} s)")
        sb.appendLine("rmsDb=%.1f".format(db))
        sb.appendLine("RESULT=${if (frames > 0) "PASS" else "FAIL"}")
        log.writeText(sb.toString())
        println(sb)
        if (frames > 0) 0 else 2
    } catch (t: Throwable) {
        sb.appendLine("ERROR=${t.message}")
        sb.appendLine("RESULT=FAIL")
        runCatching { log.writeText(sb.toString()) }
        2
    }
}
