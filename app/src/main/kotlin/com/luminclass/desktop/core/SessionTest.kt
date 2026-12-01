package com.luminclass.desktop.core

import com.k2fsa.sherpa.onnx.WaveReader
import com.luminclass.desktop.audio.WavAudioSource
import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.session.LessonRecord
import com.luminclass.desktop.session.LessonState
import com.luminclass.desktop.session.RecordingSession
import com.luminclass.desktop.session.SessionStore
import com.luminclass.desktop.stt.LocalStt
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 把一段 wav 当成麦克风，跑完整的录制会话：队列 → VAD → 流式识别 → 落盘 → 收尾。
 *
 * 和 [PipelineTest] 的区别：这里测的是「会话层」，包括有界队列、心跳落盘、
 * 结束时的 flush 与状态迁移。CI 没有麦克风，但这一层的死锁和丢数据才是现场最痛的。
 */
object SessionTest {

    fun run(wav: File, modelDir: File): Int {
        val log = File(Paths.data, "session.log")
        log.parentFile?.mkdirs()
        val sb = StringBuilder()

        return try {
            require(wav.isFile) { "wav 不存在: $wav" }
            require(LocalStt.isModelDir(modelDir)) { "模型目录无效: $modelDir" }

            val reader = WaveReader(wav.absolutePath)
            val durationMs = reader.getSamples().size * 1000L / reader.sampleRate

            val stt = LocalStt.open(modelDir)
            val config = AppConfig(screenshots = false)
            val today = LocalDate.now()
            val record = LessonRecord(
                id = "session-test-${System.currentTimeMillis()}",
                date = today.toString(),
                classId = "test",
                className = "自测班",
                index = 0,
                subject = "自测",
                startAt = LocalDateTime.now().toString()
            )

            val session = RecordingSession(record, stt, config, WavAudioSource(wav))
            val started = System.currentTimeMillis()
            session.start()
            if (session.lastError != null) error("采集启动失败: ${session.lastError}")

            // 等回放放完，再多留 2 秒让最后一句话走完端点
            Thread.sleep(durationMs + 2000)

            val finished = session.finish()
            val elapsed = System.currentTimeMillis() - started
            stt.close()

            val text = finished.segments.joinToString("\n") { it.text }
            val onDisk = SessionStore.load(finished.id, finished.date)

            sb.appendLine("wav=${wav.name}")
            sb.appendLine("durationMs=$durationMs elapsedMs=$elapsed")
            sb.appendLine("segments=${finished.segments.size}")
            sb.appendLine("chars=${text.length}")
            sb.appendLine("state=${finished.state}")
            sb.appendLine("onDisk=${onDisk != null} diskSegments=${onDisk?.segments?.size}")
            sb.appendLine("TEXT=$text")

            val pass = finished.segments.isNotEmpty() &&
                text.isNotBlank() &&
                onDisk != null &&
                onDisk.segments.isNotEmpty() &&
                finished.state == LessonState.TRANSCRIBED
            sb.appendLine("RESULT=${if (pass) "PASS" else "FAIL"}")

            // 自测数据不留在正式记录里
            runCatching { File(SessionStore.dir(finished.date), "${finished.id}.json").delete() }

            log.writeText(sb.toString())
            println(sb)
            if (pass) 0 else 2
        } catch (t: Throwable) {
            sb.appendLine("ERROR=${t.message}")
            sb.appendLine("RESULT=FAIL")
            runCatching { log.writeText(sb.toString()) }
            System.err.println(sb)
            2
        }
    }
}
