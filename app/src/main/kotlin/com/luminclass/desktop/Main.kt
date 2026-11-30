package com.luminclass.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.luminclass.desktop.core.SelfCheck
import com.luminclass.desktop.ui.LuminClassApp
import com.luminclass.desktop.ui.theme.LuminClassTheme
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
