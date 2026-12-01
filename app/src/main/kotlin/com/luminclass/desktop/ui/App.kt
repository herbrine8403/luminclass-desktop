package com.luminclass.desktop.ui

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Article
import androidx.compose.material.icons.outlined.QuestionAnswer
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminclass.desktop.core.Engine
import com.luminclass.desktop.ui.pages.AskPage
import com.luminclass.desktop.ui.pages.ReportPage
import com.luminclass.desktop.ui.pages.SettingsPage
import com.luminclass.desktop.ui.pages.TodayPage
import kotlinx.coroutines.delay

private val destinations = listOf(
    "今日" to Icons.Outlined.Today,
    "报告" to Icons.Outlined.Article,
    "问答" to Icons.Outlined.QuestionAnswer,
    "设置" to Icons.Outlined.Settings
)

@Composable
fun LuminClassApp(engine: Engine) {
    var index by remember { mutableStateOf(0) }
    var state by remember { mutableStateOf(engine.snapshot()) }

    // 引擎每秒刷新一次视图状态就够了；课堂应用不需要 60 fps 的指标跳动
    LaunchedEffect(Unit) {
        while (true) {
            state = engine.snapshot()
            delay(800)
        }
    }

    Scaffold { innerPadding ->
        Row(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            NavigationRail(
                header = {
                    Column(
                        modifier = Modifier.padding(vertical = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "LC",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            ) {
                destinations.forEachIndexed { i, (label, icon) ->
                    NavigationRailItem(
                        selected = index == i,
                        onClick = { index = i },
                        icon = { Icon(imageVector = icon, contentDescription = label) },
                        label = { Text(text = label) }
                    )
                }
            }

            Box(
                modifier = Modifier
                    .width(1.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.outlineVariant)
            )

            Spacer(modifier = Modifier.width(0.dp))

            Crossfade(targetState = index, label = "page") { page ->
                Box(modifier = Modifier.fillMaxSize()) {
                    when (page) {
                        0 -> TodayPage(engine, state)
                        1 -> ReportPage(engine, state)
                        2 -> AskPage(engine, state)
                        else -> SettingsPage(engine, state)
                    }
                }
            }
        }
    }
}
