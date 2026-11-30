package com.luminclass.desktop.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

private data class Lesson(
    val index: String,
    val time: String,
    val subject: String,
    val state: String
)

private val sampleLessons = listOf(
    Lesson("01", "08:00 – 08:40", "语文", "已总结"),
    Lesson("02", "08:50 – 09:30", "数学", "已总结"),
    Lesson("03", "09:50 – 10:30", "英语", "已总结"),
    Lesson("04", "10:40 – 11:20", "物理", "已总结"),
    Lesson("05", "11:30 – 12:10", "历史", "总结中"),
    Lesson("06", "14:00 – 14:40", "地理", "未开始"),
    Lesson("07", "14:50 – 15:30", "生物", "未开始"),
    Lesson("08", "15:40 – 16:20", "体育", "未开始")
)

@Composable
fun TodayPage() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp, vertical = 24.dp)
    ) {
        Text("今日", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(
            "2026年11月30日 周一 · 七年级 3 班",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(20.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            StatCard("5 / 8", "已完成总结", Modifier.weight(1f))
            StatCard("4h 12m", "已采集时长", Modifier.weight(1f))
            StatCard("0", "待上传", Modifier.weight(1f))
        }

        Spacer(Modifier.height(24.dp))
        Text("课程时间轴", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(sampleLessons) { lesson ->
                LessonCard(lesson)
            }
        }
    }
}

@Composable
private fun StatCard(value: String, label: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Column(Modifier.padding(20.dp)) {
            Text(
                value,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
            Spacer(Modifier.height(4.dp))
            Text(
                label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}

@Composable
private fun LessonCard(lesson: Lesson) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                lesson.index,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.width(32.dp)
            )
            Column(Modifier.weight(1f)) {
                Text(lesson.subject, style = MaterialTheme.typography.titleSmall)
                Text(
                    lesson.time,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            StatusPill(lesson.state)
        }
    }
}

@Composable
private fun StatusPill(state: String) {
    val scheme = MaterialTheme.colorScheme
    val container: Color
    val content: Color
    when (state) {
        "已总结" -> {
            container = scheme.secondaryContainer
            content = scheme.onSecondaryContainer
        }
        "总结中" -> {
            container = scheme.primaryContainer
            content = scheme.onPrimaryContainer
        }
        else -> {
            container = scheme.surfaceVariant
            content = scheme.onSurfaceVariant
        }
    }
    Box(
        modifier = Modifier
            .background(container, RoundedCornerShape(50))
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(state, style = MaterialTheme.typography.labelMedium, color = content)
    }
}

@Composable
fun ReportPage() {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 24.dp)
    ) {
        Text("报告", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(
            "图文报告 · 截图标注时间与课程 · 时间轴与图表",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(24.dp)) {
                Text("全天报告", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "M4 交付：每节课一张卡片，附该课截图（含拍摄时间与课程标注）、要点摘要与关键片段定位。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(20.dp))
                LinearProgressIndicator(progress = { 0.4f }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text(
                    "骨架阶段：仅占位",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
    }
}

@Composable
fun AskPage() {
    var question by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 24.dp)
    ) {
        Text("问答", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(4.dp))
        Text(
            "基于当天已生成的摘要提问，不重复上传原文",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(24.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(24.dp)) {
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("例如：今天数学课讲了哪些易错点？") }
                )
                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Button(
                        enabled = question.isNotBlank(),
                        onClick = { question = "" }
                    ) {
                        Text("发送")
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            "M2 交付：接入 Agnes，按当天摘要回答；超预算时降级为「仅摘要」。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline
        )
    }
}

@Composable
fun SettingsPage() {
    var cloudStt by remember { mutableStateOf(true) }
    var silent by remember { mutableStateOf(true) }
    var autoStart by remember { mutableStateOf(true) }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 24.dp)
    ) {
        Text("设置", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(24.dp))

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(vertical = 8.dp)) {
                SettingRow(
                    title = "上课时云端实时转写",
                    description = "下课自动切本地批量转写，失败片段本地兜底",
                    checked = cloudStt,
                    onCheckedChange = { cloudStt = it }
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                SettingRow(
                    title = "静默运行",
                    description = "关闭主界面后不显示任务栏与托盘图标",
                    checked = silent,
                    onCheckedChange = { silent = it }
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 20.dp))
                SettingRow(
                    title = "开机自启",
                    description = "随系统启动并静默驻留",
                    checked = autoStart,
                    onCheckedChange = { autoStart = it }
                )
            }
        }

        Spacer(Modifier.height(24.dp))
        Text(
            "LuminClass 0.1.0 · M0 骨架",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline
        )
    }
}

@Composable
private fun SettingRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(2.dp))
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
