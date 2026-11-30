package com.luminclass.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.luminclass.desktop.core.SelfCheck
import com.luminclass.desktop.stt.LocalStt
import com.luminclass.desktop.ui.LuminClassApp
import com.luminclass.desktop.ui.theme.LuminClassTheme
import java.io.File
import kotlin.system.exitProcess

/**
 * 入口。
 *
 * 支持两种模式：
 * - `--self-check`：不开窗口，只做环境自检并退出（CI Smoke Test 与现场排障共用）
 * - 默认：打开主界面
 */
fun main(args: Array<String>) {
    if (args.contains("--self-check")) {
        exitProcess(SelfCheck.run())
    }

    // 模型链路自测：`LuminClass.exe --transcribe <模型目录> <wav>`，CI 与现场排障共用
    if (args.firstOrNull() == "--transcribe") {
        val modelDir = File(args.getOrNull(1) ?: "")
        val wav = File(args.getOrNull(2) ?: "")
        val log = File(SelfCheck.dataDir(), "transcribe.log")
        log.parentFile?.mkdirs()

        val code = runCatching {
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
        exitProcess(code)
    }

    application {
        val windowState = rememberWindowState(width = 1120.dp, height = 780.dp)

        Window(
            onCloseRequest = ::exitApplication,
            state = windowState,
            title = "LuminClass"
        ) {
            LuminClassTheme {
                LuminClassApp()
            }
        }
    }
}
