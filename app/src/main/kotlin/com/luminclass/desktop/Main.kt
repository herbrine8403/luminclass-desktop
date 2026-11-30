package com.luminclass.desktop

import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.luminclass.desktop.ui.LuminClassApp
import com.luminclass.desktop.ui.theme.LuminClassTheme

fun main() = application {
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
