package com.luminclass.desktop.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.rememberDialogState
import com.luminclass.desktop.ai.AgnesClient
import com.luminclass.desktop.audio.AudioCapture
import com.luminclass.desktop.audio.InputDevice
import com.luminclass.desktop.audio.ProbeResult
import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.config.BridgeMode
import com.luminclass.desktop.core.BuildInfo
import com.luminclass.desktop.core.ClassroomExport
import com.luminclass.desktop.core.Diagnostics
import com.luminclass.desktop.core.Engine
import com.luminclass.desktop.system.Startup
import com.luminclass.desktop.model.ModelManager
import com.luminclass.desktop.session.LessonRecord
import com.luminclass.desktop.session.LessonState
import com.luminclass.desktop.session.ScheduleSource
import com.luminclass.desktop.ui.theme.LuminClassTheme
import com.luminclass.desktop.ui.touchScroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.system.exitProcess

private val dateFormatter = DateTimeFormatter.ofPattern("yyyy年M月d日")

@Composable
fun TodayPage(engine: Engine, state: Engine.State) {
    // 用 id 记，不用对象引用：录制中 LessonRecord 每隔几秒就被替换一次，
    // 存引用的话弹窗里的句子会停在打开那一刻，看着像"识别卡住了"。
    var detailId by remember { mutableStateOf<String?>(null) }
    val timelineState = rememberLazyListState()

    Column(Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 24.dp)) {
        Header(
            title = "今日",
            subtitle = "${LocalDate.now().format(dateFormatter)} · ${engine.config.className}"
        )

        StatusLine(state)
        Spacer(Modifier.height(16.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            StatCard(
                value = if (state.recording) "录制中" else state.phase,
                label = if (state.recording) state.currentLesson?.subject ?: "课堂" else "当前状态",
                modifier = Modifier.weight(1f)
            )
            StatCard("${state.speechSeconds / 60} 分", "本节语音时长", Modifier.weight(1f))
            StatCard("${state.today.count { it.summary != null }} / ${state.today.size}", "已总结 / 今日课", Modifier.weight(1f))
            StatCard("${state.pendingUpload}", "待上传", Modifier.weight(1f))
        }

        Spacer(Modifier.height(20.dp))

        Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            Column(Modifier.weight(1.15f)) {
                Text("课程时间轴", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                if (state.today.isEmpty()) {
                    EmptyHint("今天还没有记录。上课时间到会自动开始，也可以点下面的按钮手动开录。")
                    Spacer(Modifier.height(12.dp))
                } else {
                    LazyColumn(
                        modifier = Modifier.touchScroll(timelineState),
                        state = timelineState,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(state.today) { lesson ->
                            LessonCard(lesson, onClick = { detailId = lesson.id })
                        }
                    }
                }
            }

            Column(Modifier.weight(1f)) {
                Text("实时", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                LiveCard(engine, state)
            }
        }
    }

    state.today.firstOrNull { it.id == detailId }?.let { lesson ->
        TranscriptDialog(lesson, engine.config, onClose = { detailId = null })
    }
}

/**
 * 一节课的转写全文。
 *
 * 之前识别到的句子只活在「实时」卡片那一行里，下一句就把它顶掉了；
 * 今日页的卡片又只显示「N 句」这个数字。也就是说，老师能看见「识别到了一句话」，
 * 却没有任何地方能读到那句话——这是个功能缺口，不是显示问题。
 */
@Composable
private fun TranscriptDialog(lesson: LessonRecord, config: AppConfig, onClose: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var exporting by remember { mutableStateOf(false) }
    var exportMsg by remember { mutableStateOf<String?>(null) }
    val transcriptState = rememberLazyListState()
    Dialog(
        onCloseRequest = onClose,
        title = "${lesson.index.toString().padStart(2, '0')} ${lesson.subject} · 转写全文",
        state = rememberDialogState(width = 780.dp, height = 640.dp)
    ) {
        // Dialog 是独立窗口，不在主组合树里，主题得自己包一层
        LuminClassTheme {
            Column(Modifier.fillMaxSize().padding(20.dp)) {
                Text(
                    "${lesson.startAt.hhmm()} – ${lesson.endAt?.hhmm() ?: "进行中"} · ${lesson.segments.size} 句 · ${lesson.speechMs / 1000} 秒语音",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))

                if (lesson.segments.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        Text(
                            if (lesson.state == LessonState.RECORDING) "还没识别到句子。等一会儿，说完一句就会出现。"
                            else "这节课没有识别到语音。可能是麦克风没声音，或者音量太小没过 VAD 门限。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f).fillMaxWidth().touchScroll(transcriptState),
                        state = transcriptState,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(lesson.segments) { seg ->
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(
                                    seg.startMs.mmss(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.outline,
                                    modifier = Modifier.width(46.dp)
                                )
                                Text(
                                    seg.text,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                exportMsg?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                }

                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { clipboard.setText(AnnotatedString(lesson.text)) },
                        enabled = lesson.segments.isNotEmpty()
                    ) { Text("复制全文") }
                    // 导出要读几十张截图并写文件，放后台；导出完直接在资源管理器里选中，
                    // 不需要用户再去找路径——文档目录对很多人来说是个陌生的地方。
                    OutlinedButton(
                        enabled = lesson.segments.isNotEmpty() && !exporting,
                        onClick = {
                            exporting = true
                            exportMsg = "正在导出…"
                            Thread {
                                runCatching { ClassroomExport.exportLesson(lesson, config) }
                                    .onSuccess { f ->
                                        Diagnostics.reveal(f)
                                        exportMsg = "已导出：${f.parentFile.absolutePath}"
                                    }
                                    .onFailure { exportMsg = "导出失败：${it.message}" }
                                exporting = false
                            }.apply { isDaemon = true }.start()
                        }
                    ) { Text(if (exporting) "导出中…" else "导出文档") }
                    OutlinedButton(onClick = {
                        Thread { runCatching { Diagnostics.openFolder() } }.apply { isDaemon = true }.start()
                    }) { Text("打开数据目录") }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onClose) { Text("关闭") }
                }
            }
        }
    }
}

/** 毫秒转 mm:ss，弹窗左侧那列时间轴用。 */
private fun Long.mmss(): String {
    val total = this / 1000
    return "%02d:%02d".format(total / 60, total % 60)
}

@Composable
private fun StatusLine(state: Engine.State) {
    val scheme = MaterialTheme.colorScheme
    val (container, content) = when {
        !state.modelReady -> scheme.errorContainer to scheme.onErrorContainer
        state.recording -> scheme.primaryContainer to scheme.onPrimaryContainer
        else -> scheme.secondaryContainer to scheme.onSecondaryContainer
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.background(container, RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Text(state.phase, style = MaterialTheme.typography.labelMedium, color = content)
        }
        Spacer(Modifier.width(12.dp))
        Text(
            buildString {
                append(state.modelMessage.ifBlank { if (state.modelReady) "本地识别就绪" else "准备中" })
                if (state.bridgeOnline) {
                    append(" · ClassIsland 已连接")
                    // 「上课中 / 课间」只看 activeIndex——它来自课表或上/下课通知，
                    // 不再拿插件自报的 phase 猜。插件读不到科目名时 phase 会说课间，
                    // 这就是 0.2.12 界面上「明明在上课却显示课间」的来源。
                    append(if (state.activeIndex > 0) "（第 ${state.activeIndex} 节）" else "（课间）")
                    if (state.scheduleSource == ScheduleSource.PHASE) append(" · 课表未读到")
                }
                if (state.serverConfigured) append(" · 服务端已配置")
            },
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant
        )
    }
    if (!state.modelReady && state.modelProgress in 0f..1f && state.modelProgress > 0f) {
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(progress = { state.modelProgress }, modifier = Modifier.fillMaxWidth())
    }
    state.message?.let {
        Spacer(Modifier.height(8.dp))
        Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error)
    }
}

@Composable
private fun Header(title: String, subtitle: String) {
    Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(4.dp))
    Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(16.dp))
}

@Composable
private fun EmptyHint(text: String) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))) {
        Text(
            text,
            modifier = Modifier.padding(20.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LiveCard(engine: Engine, state: Engine.State) {
    var diagPath by remember { mutableStateOf<String?>(null) }
    var scheduleOpen by remember { mutableStateOf(false) }
    val liveScroll = rememberScrollState()
    Card(modifier = Modifier.fillMaxWidth()) {
        // 卡片内容比屏幕高时（1080p 竖屏、或系统缩放 150%），底部的按钮会被裁掉，
        // 而且窗口不能整体滚。这里让卡片自己滚，触摸和大屏都能到底。
        Column(
            Modifier.padding(20.dp)
                .verticalScroll(liveScroll)
                .touchScroll(liveScroll)
        ) {
            Text(
                if (state.recording) "正在听" else "空闲",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(8.dp))
            if (state.recentSentences.isEmpty()) {
                Text(
                    if (state.recording) "等待说话…（静音段不送识别器，省 CPU）" else "未开始录制",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                // 新的在上，旧的渐隐，最新的那句加粗——一眼能看出识别是不是还在走
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    state.recentSentences.forEachIndexed { i, line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (i == 0) FontWeight.Medium else FontWeight.Normal,
                            color = if (i == 0) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f + 0.1f * (3 - i).coerceAtLeast(0)),
                            maxLines = 3
                        )
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(12.dp))
            InfoRow("麦克风", state.micName.ifBlank { "未打开" })
            InfoRow("版本", "v" + com.luminclass.desktop.core.BuildInfo.VERSION)
            InfoRow("语音时长", "${state.speechSeconds / 60} 分 ${state.speechSeconds % 60} 秒")
            InfoRow(
                "今日课表",
                when (state.scheduleSource) {
                    ScheduleSource.CLASSISLAND -> buildString {
                        append("${state.todaySchedule.size} 节 · 来自 ClassIsland")
                        if (state.scheduleSyncedAt.isNotBlank()) append(" · ${state.scheduleSyncedAt} 同步")
                    }
                    ScheduleSource.DIRECT -> "不保存课表 · 按 ClassIsland 通知开关"
                    ScheduleSource.PHASE -> "课表未读到 · 按上下课状态"
                    ScheduleSource.CONFIG -> "${state.todaySchedule.size} 节 · 固定课表"
                    ScheduleSource.NONE -> "未获取"
                },
                onClick = if (state.todaySchedule.isNotEmpty()) {
                    { scheduleOpen = true }
                } else null
            )
            InfoRow("当前节次", state.currentPeriodLabel.ifBlank { "无课" })
            InfoRow(
                "对接方式",
                if (state.bridgeMode == BridgeMode.DIRECT) "直接模式 · 听 ClassIsland 通知"
                else "间接模式 · 每 5 分钟同步课表"
            )
            InfoRow(
                "ClassIsland",
                when {
                    // 插件端口通了、但读不到 ClassIsland 内部状态：这不是「未连接」，
                    // 说成「未连接」会让人去查网络，其实该查的是插件和 CI 的版本搭配。
                    // 括号里是插件给的判定理由（provider-null / lessons-service-missing…），
                    // 换机器排障时不用再让对方跑 /v1/dump。
                    !state.bridgeOnline && state.bridgePhase == "unknown" ->
                        "插件在，但读不到课堂状态" +
                            state.bridgePhaseReason.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                    !state.bridgeOnline -> "未连接"
                    state.activeIndex > 0 -> "已连接 · 第 ${state.activeIndex} 节"
                    else -> "已连接 · 课间"
                }
            )
            InfoRow(
                "模型",
                if (state.modelReady) {
                    "${state.modelLabel} · ${state.modelPath}"
                } else state.modelMessage
            )
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!state.recording) {
                    OutlinedButton(onClick = { engine.startNow() }) { Text("立即开录") }
                } else {
                    OutlinedButton(onClick = { engine.stopNow() }) { Text("结束本节") }
                }
                OutlinedButton(onClick = { engine.refresh() }) { Text("刷新") }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    Thread { runCatching { Diagnostics.openFolder() } }.apply { isDaemon = true }.start()
                }) { Text("打开数据目录") }
                OutlinedButton(onClick = {
                    // 导出要读几个日志文件，别卡住 UI 线程
                    Thread {
                        runCatching { Diagnostics.export(engine) }
                            .onSuccess { f ->
                                Diagnostics.reveal(f)
                                diagPath = f.absolutePath
                            }
                            .onFailure { diagPath = "导出失败：${it.message}" }
                    }.apply { isDaemon = true }.start()
                }) { Text("导出诊断") }
            }
            diagPath?.let {
                Spacer(Modifier.height(6.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
            }
        }
        if (scheduleOpen) ScheduleDialog(state, onClose = { scheduleOpen = false })
    }
}

/**
 * 今日课表。
 *
 * 老师最常问的一句是「下一节几点、是不是我的课」。课表拉错或没拉到的时候，
 * 光看「今日 8 节」这个数字排不了障，所以把每一节的科目和起止都摊开，
 * 当前这一节高亮——一眼能看出自动开关录有没有按对时间走。
 */
@Composable
private fun ScheduleDialog(state: Engine.State, onClose: () -> Unit) {
    val scheduleListState = rememberLazyListState()
    Dialog(
        onCloseRequest = onClose,
        title = "今日课表 · ${LocalDate.now().format(dateFormatter)}",
        state = rememberDialogState(width = 460.dp, height = 560.dp)
    ) {
        LuminClassTheme {
            Column(Modifier.fillMaxSize().padding(20.dp)) {
                Text(
                    when (state.scheduleSource) {
                        ScheduleSource.CLASSISLAND -> "来自 ClassIsland，每 5 分钟对一次；内容没变就不覆盖。"
                        ScheduleSource.DIRECT -> "直接模式下不保存课表：上课、下课都由 ClassIsland 当场通知。"
                        ScheduleSource.PHASE -> "课表没读到，正在按 ClassIsland 的上下课状态开关录音。可在设置里改用直接模式。"
                        ScheduleSource.CONFIG -> "未连接 ClassIsland，用的是固定课表（config.json 可改）。"
                        ScheduleSource.NONE -> "还没拿到课表。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (state.scheduleNote.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        state.scheduleNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))

                LazyColumn(
                    Modifier.weight(1f).touchScroll(scheduleListState),
                    state = scheduleListState,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(state.todaySchedule) { p ->
                        val current = p.index == state.activeIndex
                        Row(
                            Modifier.fillMaxWidth()
                                .background(
                                    if (current) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                    else Color.Transparent,
                                    RoundedCornerShape(4.dp)
                                )
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                p.index.toString().padStart(2, '0'),
                                modifier = Modifier.width(32.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline
                            )
                            Text(
                                p.subject,
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal
                            )
                            Text(
                                "${p.start}–${p.end}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClose) { Text("关闭") }
                }
            }
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String, onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable { onClick() } else Modifier)
            .padding(vertical = 3.dp)
    ) {
        Text(
            label,
            modifier = Modifier.width(96.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.outline
        )
        Text(
            if (onClick != null) "$value ›" else value,
            style = MaterialTheme.typography.bodySmall,
            color = if (onClick != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun StatCard(value: String, label: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Column(Modifier.padding(18.dp)) {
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
private fun LessonCard(lesson: LessonRecord, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    lesson.index.toString().padStart(2, '0'),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.width(32.dp)
                )
                Column(Modifier.weight(1f)) {
                    Text(lesson.subject, style = MaterialTheme.typography.titleSmall)
                    Text(
                        buildString {
                            append("${lesson.startAt.hhmm()} – ${lesson.endAt?.hhmm() ?: "进行中"}")
                            append(" · ${lesson.segments.size} 句")
                            append(" · ${lesson.speechMs / 60000} 分语音")
                            if (lesson.segments.isNotEmpty()) append(" · 点击看全文")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                StatusPill(lesson.state)
            }
            lesson.summary?.let {
                Spacer(Modifier.height(8.dp))
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3
                )
            }
        }
    }
}

private fun String.hhmm(): String = if (length >= 16) substring(11, 16) else this

@Composable
private fun StatusPill(state: LessonState) {
    val scheme = MaterialTheme.colorScheme
    val (label, container, content) = when (state) {
        LessonState.RECORDING -> Triple("录制中", scheme.primaryContainer, scheme.onPrimaryContainer)
        LessonState.TRANSCRIBED -> Triple("已转写", scheme.tertiaryContainer, scheme.onTertiaryContainer)
        LessonState.SUMMARIZED -> Triple("已总结", scheme.secondaryContainer, scheme.onSecondaryContainer)
        LessonState.SYNCED -> Triple("已同步", scheme.surfaceVariant, scheme.onSurfaceVariant)
        LessonState.INTERRUPTED -> Triple("中断", scheme.errorContainer, scheme.onErrorContainer)
    }
    Box(Modifier.background(container, RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 6.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = content)
    }
}

@Composable
fun ReportPage(engine: Engine, state: Engine.State) {
    var detailId by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var exportMsg by remember { mutableStateOf<String?>(null) }
    val reportListState = rememberLazyListState()

    Column(Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 24.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("报告", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "每节课的摘要与板书截图，可以导出成文档带走、打印或投屏",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(
                enabled = state.today.isNotEmpty() && !exporting,
                onClick = {
                    exporting = true
                    exportMsg = "正在导出…"
                    val lessons = state.today.toList()
                    Thread {
                        runCatching {
                            ClassroomExport.exportDay(LocalDate.now().toString(), lessons, engine.config)
                        }.onSuccess { f ->
                            Diagnostics.reveal(f)
                            exportMsg = "已导出 ${lessons.size} 节课 → ${f.parentFile.absolutePath}"
                        }.onFailure { exportMsg = "导出失败：${it.message}" }
                        exporting = false
                    }.apply { isDaemon = true }.start()
                }
            ) { Text(if (exporting) "导出中…" else "导出今天") }
        }
        exportMsg?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
        }
        Spacer(Modifier.height(16.dp))

        if (state.today.isEmpty()) {
            EmptyHint("今天还没有可汇总的课。上完一节再来，这里会按时间顺序列出摘要与板书截图。")
            return@Column
        }
        LazyColumn(
            modifier = Modifier.touchScroll(reportListState),
            state = reportListState,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(state.today) { lesson ->
                Card(Modifier.fillMaxWidth().clickable { detailId = lesson.id }) {
                    Column(Modifier.padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${lesson.index.toString().padStart(2, '0')} ${lesson.subject}",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "${lesson.startAt.hhmm()} · ${lesson.shots.size} 张截图",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            lesson.summary ?: if (lesson.segments.isEmpty()) "没有识别到语音。" else "摘要未生成（未配置 AI 或仍在排队）。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (lesson.summary != null) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (lesson.shots.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            val sorted = lesson.shots.sortedBy { it.atMs }
                            Text(
                                "板书截图 ${sorted.size} 张（${sorted.first().atMs.mmss()} – ${sorted.last().atMs.mmss()}）" +
                                    " · 点开看全文，导出后图文对照",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.outline,
                                maxLines = 2
                            )
                        }
                    }
                }
            }
        }
    }

    state.today.firstOrNull { it.id == detailId }?.let { lesson ->
        TranscriptDialog(lesson, engine.config, onClose = { detailId = null })
    }
}

@Composable
fun AskPage(engine: Engine, state: Engine.State) {
    var question by remember { mutableStateOf("") }
    var answer by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val configured = AgnesClient(engine.config.agnes).isConfigured()

    Column(Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 24.dp)) {
        Header("问答", "基于今天已生成的摘要回答，不重复上传原文")
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(24.dp)) {
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("例如：今天数学课讲了哪些易错点？") },
                    enabled = !busy
                )
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Button(
                        enabled = question.isNotBlank() && !busy,
                        onClick = {
                            val q = question
                            busy = true
                            scope.launch {
                                val context = state.today.mapNotNull { r ->
                                    r.summary?.let { "${r.subject}：$it" }
                                }.joinToString("\n") { it }
                                answer = withContext(Dispatchers.IO) {
                                    runCatching {
                                        AgnesClient(engine.config.agnes).ask(q, context).text
                                    }.getOrElse { "调用失败：${it.message}" }
                                }
                                busy = false
                            }
                        }
                    ) { Text(if (busy) "思考中…" else "发送") }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        if (answer.isNotBlank()) {
            Card(Modifier.fillMaxWidth()) {
                Text(answer, Modifier.padding(20.dp), style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            Text(
                if (configured) "今天已用 ${AgnesClient.usedToday()} / ${engine.config.agnes.dailyLimit} 次 AI 调用。"
                else "未配置 AI 接口，问答不可用。到「设置」里填 baseUrl 与 apiKey。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline
            )
        }
    }
}

@Composable
fun SettingsPage(engine: Engine, state: Engine.State) {
    var cfg by remember { mutableStateOf(engine.config) }
    var saved by remember { mutableStateOf(false) }
    val settingsScroll = rememberScrollState()

    // 设备清单要真去问系统，枚举混音器在部分机器上会卡几百毫秒，所以放 IO 线程、只做一次
    val scope = rememberCoroutineScope()
    var devices by remember { mutableStateOf<List<InputDevice>>(emptyList()) }
    var devicesLoading by remember { mutableStateOf(true) }
    var deviceMenu by remember { mutableStateOf(false) }
    var micProbe by remember { mutableStateOf("") }
    var probing by remember { mutableStateOf(false) }

    suspend fun reloadDevices() {
        devicesLoading = true
        devices = withContext(Dispatchers.IO) {
            runCatching { AudioCapture.listInputDevices() }.getOrDefault(emptyList())
        }
        devicesLoading = false
    }

    LaunchedEffect(Unit) { reloadDevices() }

    fun patch(block: (AppConfig) -> AppConfig) {
        cfg = block(cfg)
        saved = false
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 24.dp)) {
        Header("设置", "改完记得点保存；保存后立即生效，不用重启")
        Column(
            Modifier.weight(1f)
                .verticalScroll(settingsScroll)
                .touchScroll(settingsScroll)
        ) {
            SectionCard("班级") {
                Field("班级名称", cfg.className) { v -> patch { it.copy(className = v) } }
                Field("班级 ID", cfg.classId) { v -> patch { it.copy(classId = v) } }
                Field("教师", cfg.teacher) { v -> patch { it.copy(teacher = v) } }
            }
            Spacer(Modifier.height(16.dp))

            SectionCard("ClassIsland 对接") {
                ModeOption(
                    title = "间接模式（推荐）",
                    desc = "每 5 分钟同步一次今日课表，按课表时间自动开始/结束；" +
                        "ClassIsland 中途退出也能录完这一天。课表内容没变就不覆盖。",
                    selected = cfg.bridgeMode == BridgeMode.INDIRECT
                ) { patch { it.copy(bridgeMode = BridgeMode.INDIRECT) } }
                Spacer(Modifier.height(8.dp))
                ModeOption(
                    title = "直接模式",
                    desc = "完全听 ClassIsland：上课通知即开始录制并带上课程信息，" +
                        "下课通知即结束并生成单课总结；本地不保存课表。",
                    selected = cfg.bridgeMode == BridgeMode.DIRECT
                ) { patch { it.copy(bridgeMode = BridgeMode.DIRECT) } }
                Spacer(Modifier.height(6.dp))
                Text(
                    "切换后点「保存」生效；正在录的这一节不会被打断。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
            Spacer(Modifier.height(16.dp))

            SectionCard("服务端") {
                Field("地址（留空则纯本地）", cfg.serverUrl, "http://192.168.1.10:8080") { v ->
                    patch { it.copy(serverUrl = v) }
                }
                Field("上传密钥", cfg.serverKey) { v -> patch { it.copy(serverKey = v) } }
            }
            Spacer(Modifier.height(16.dp))

            SectionCard("AI（Agnes，单课摘要）") {
                Field("baseUrl", cfg.agnes.baseUrl, "https://api.example.com/v1") { v ->
                    patch { it.copy(agnes = it.agnes.copy(baseUrl = v)) }
                }
                Field("apiKey", cfg.agnes.apiKey) { v ->
                    patch { it.copy(agnes = it.agnes.copy(apiKey = v)) }
                }
                Field("模型", cfg.agnes.model) { v ->
                    patch { it.copy(agnes = it.agnes.copy(model = v)) }
                }
                Field("每日上限", cfg.agnes.dailyLimit.toString(), keyboard = KeyboardType.Number) { v ->
                    v.toIntOrNull()?.let { n -> patch { it.copy(agnes = it.agnes.copy(dailyLimit = n)) } }
                }
            }
            Spacer(Modifier.height(16.dp))

            SectionCard("麦克风") {
                Text(
                    if (cfg.audioDevice.isBlank()) "自动选择（推荐）" else cfg.audioDevice,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    if (cfg.audioDevice.isBlank()) {
                        "按名字和采样率挑最像麦克风的那个。插了 USB 麦又想确保用它，就在这里钉死。"
                    } else {
                        "已钉死这个设备；它不存在或打不开时会自动回退，原因写在日志与下面的测试结果里。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        OutlinedButton(onClick = { deviceMenu = true }) { Text("选择设备") }
                        DropdownMenu(
                            expanded = deviceMenu,
                            onDismissRequest = { deviceMenu = false },
                            // 设备名普遍很长（"麦克风阵列 (Realtek(R) Audio)"），
                            // 不给宽度会折成两行、每行都断开，反而更难选
                            modifier = Modifier.widthIn(min = 340.dp, max = 560.dp)
                        ) {
                            DropdownMenuItem(
                                text = { Text("自动选择（推荐）") },
                                onClick = {
                                    patch { it.copy(audioDevice = "") }
                                    micProbe = ""
                                    deviceMenu = false
                                }
                            )
                            devices.forEach { d ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            buildString {
                                                append(d.name)
                                                append(" · ")
                                                append(d.sampleRate)
                                                append("Hz")
                                                // 回环设备也列出来（有人确实要录系统声音），但必须标出来
                                                if (d.loopback) append(" · 回环，别选")
                                            }
                                        )
                                    },
                                    onClick = {
                                        patch { it.copy(audioDevice = d.name) }
                                        micProbe = ""
                                        deviceMenu = false
                                    }
                                )
                            }
                        }
                    }
                    OutlinedButton(onClick = { scope.launch { reloadDevices() } }) {
                        Text(if (devicesLoading) "读取中…" else "刷新列表")
                    }
                    OutlinedButton(
                        enabled = !probing,
                        onClick = {
                            probing = true
                            micProbe = "正在录音 3 秒，请对着麦克风说话…"
                            scope.launch {
                                val r = withContext(Dispatchers.IO) {
                                    runCatching { AudioCapture.probe(cfg.audioDevice, 3) }
                                        .getOrElse { ProbeResult(false, note = it.message ?: "测试失败") }
                                }
                                // 回退过就把原因带上：否则「怎么不是我刚选的麦」会一直是个谜
                                val note = if (r.note.isNotBlank()) "（${r.note}）" else ""
                                micProbe = when {
                                    !r.ok -> "打不开：${r.note.ifBlank { "没有采到任何音频" }}"
                                    r.rmsDb < -55 -> "已打开「${r.device}」，但几乎没声音（${"%.0f".format(r.rmsDb)} dB）$note。" +
                                        "检查系统隐私设置，或换一个设备。"
                                    else -> "正常：「${r.device}」，电平 ${"%.0f".format(r.rmsDb)} dB，" +
                                        "采到 ${r.frames * 20 / 1000} 秒音频$note。"
                                }
                                probing = false
                            }
                        }
                    ) { Text(if (probing) "测试中…" else "测试 3 秒") }
                }
                if (micProbe.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        micProbe,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (micProbe.startsWith("正常")) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error
                    )
                }
                if (!devicesLoading && devices.isEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "一个可录音的设备都没读到：可能是系统隐私设置挡了麦克风，或声卡驱动没装。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "「测试 3 秒」用的是上面选中的设备（还没点保存也生效），会临时占用麦克风；" +
                        "正在录课时先别测。设备名跟驱动走，换了 USB 口可能改名，那时要重新选一次。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
            Spacer(Modifier.height(16.dp))

            SectionCard("运行") {
                SettingRow("静默运行", "关窗口不退出，后台继续录；再双击 exe 唤回", cfg.silent) { v ->
                    patch { it.copy(silent = v) }
                }
                SettingRow("开机静默启动", "开机后在后台待着，不显示任何界面；双击图标才唤出", cfg.autoStart) { v ->
                    patch { it.copy(autoStart = v) }
                }
                SettingRow("定时截屏", "按 dHash 去重，只保留画面明显变化的帧", cfg.screenshots) { v ->
                    patch { it.copy(screenshots = v) }
                }
            }
            Spacer(Modifier.height(16.dp))

            SectionCard("模型与诊断") {
                InfoRow("模型目录", state.modelPath.ifBlank { "未加载" })
                InfoRow("模型状态", if (state.modelReady) "就绪" else state.modelMessage)
                InfoRow("桥接", if (state.bridgeOnline) "已连接" else "未连接")
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { engine.retryModel() }) { Text("重试模型") }
                    if (state.recording) {
                        OutlinedButton(onClick = { engine.stopNow() }) { Text("结束本节") }
                    } else {
                        OutlinedButton(onClick = { engine.startNow() }) { Text("立即开录") }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = {
                AppConfig.save(cfg)
                engine.config = cfg
                // 自启开关以前只写配置、不碰注册表：关掉之后开机照样自启，
                // 打开之后要等下一次重启才生效。这里补上真正的落地动作。
                runCatching { Startup.apply(cfg.autoStart) }
                saved = true
            }) { Text("保存") }
            Spacer(Modifier.width(12.dp))
            if (saved) {
                Text("已保存", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.weight(1f))
            Text("LuminClass v${BuildInfo.VERSION}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

/**
 * 二选一的模式卡片。
 *
 * 用整块可点，而不是只让那个小圆点可点：教室大屏上手指比鼠标粗得多，
 * 只有 20px 的 radio 基本点不中。
 */
@Composable
private fun ModeOption(title: String, desc: String, selected: Boolean, onSelect: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().clickable { onSelect() },
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
        )
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = selected, onClick = onSelect)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun Field(
    label: String,
    value: String,
    placeholder: String = "",
    keyboard: KeyboardType = KeyboardType.Text,
    onChange: (String) -> Unit
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        placeholder = { if (placeholder.isNotBlank()) Text(placeholder) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        modifier = Modifier.fillMaxWidth().widthIn(max = 640.dp).padding(bottom = 12.dp)
    )
}

@Composable
private fun SettingRow(title: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
