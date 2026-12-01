package com.luminclass.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.luminclass.desktop.audio.AudioCapture
import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.core.Engine
import com.luminclass.desktop.core.Paths
import com.luminclass.desktop.core.PipelineTest
import com.luminclass.desktop.core.SessionTest
import com.luminclass.desktop.core.SelfCheck
import com.luminclass.desktop.model.ModelManager
import com.luminclass.desktop.stt.LocalStt
import com.luminclass.desktop.system.SingleInstance
import com.luminclass.desktop.system.Startup
import com.luminclass.desktop.ui.LuminClassApp
import com.luminclass.desktop.ui.theme.LuminClassTheme
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.sqrt
import kotlin.system.exitProcess

/**
 * 入口。
 *
 * 无头模式都把结果写进 `%LOCALAPPDATA%\LuminClassData\*.log`（见 [Paths.data]）：
 * jpackage 产出的是 GUI 子系统程序，CI 里拿不到 stdout，只能落盘再读文件断言。
 */
fun main(args: Array<String>) {
    Paths.ensure()

    when {
        args.contains("--self-check") -> exitProcess(SelfCheck.run())

        args.firstOrNull() == "--transcribe" -> {
            val modelDir = File(args.getOrNull(1) ?: "")
            val wav = File(args.getOrNull(2) ?: "")
            exitProcess(transcribeToFile(modelDir, wav))
        }

        args.firstOrNull() == "--pipeline-test" -> {
            val wav = File(args.getOrNull(1) ?: "")
            val modelDir = args.getOrNull(2)?.let(::File) ?: ModelManager.modelDir()
            exitProcess(PipelineTest.run(wav, modelDir))
        }

        args.firstOrNull() == "--session-test" -> {
            val wav = File(args.getOrNull(1) ?: "")
            val modelDir = args.getOrNull(2)?.let(::File) ?: ModelManager.modelDir()
            exitProcess(SessionTest.run(wav, modelDir))
        }

        args.firstOrNull() == "--ensure-model" -> {
            val cfg = AppConfig.load()
            val dir = ModelManager.ensure(cfg.modelUrl, cfg.modelSha256) { p, m ->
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

        else -> runGui()
    }
}

private fun runGui() {
    val instance = SingleInstance.acquire()
    if (!instance.isPrimary) {
        // 已有一个常驻实例：写旗标让它亮出窗口，自己立刻退出
        exitProcess(0)
    }
    val config = AppConfig.load()
    if (config.autoStart) runCatching { Startup.setEnabled(true) }

    application {
        val engine = remember { Engine(config) }
        var windowVisible by remember { mutableStateOf(true) }

        DisposableEffect(Unit) {
            engine.start()
            onDispose {
                engine.stop()
                instance.close()
            }
        }

        LaunchedEffect(Unit) {
            while (true) {
                if (SingleInstance.showRequested()) windowVisible = true
                delay(1000)
            }
        }

        val windowState = rememberWindowState(width = 1180.dp, height = 800.dp)
        // 注意：这里不能用 if (visible) 包住 Window——Compose Desktop 在最后一个窗口
        // 离开组合时会结束 application，后台就没人录了。必须用 visible 参数隐藏。
        Window(
            onCloseRequest = {
                // 静默运行：关窗口不退出，后台继续录；再双击 exe 即可唤回
                if (config.silent) windowVisible = false else exitProcess(0)
            },
            visible = windowVisible,
            state = windowState,
            title = "LuminClass"
        ) {
            LuminClassTheme {
                LuminClassApp(engine)
            }
        }
    }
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
    return try {
        var frames = 0
        var energy = 0.0
        val cap = AudioCapture()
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
