package com.luminclass.desktop.core

import com.luminclass.desktop.audio.LinearResampler
import com.luminclass.desktop.audio.Vad
import com.luminclass.desktop.session.LessonRecord
import com.luminclass.desktop.session.LessonState
import com.luminclass.desktop.session.SessionStore
import com.luminclass.desktop.stt.LocalStt
import com.luminclass.desktop.stt.StreamingTranscriber
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 无麦环境下的全链路自测：wav → VAD → 流式识别 → 切句 → 落盘。
 *
 * CI 的 Windows runner 没有麦克风，但这条链路里最容易出错的部分（帧切分、
 * 端点切句、JSON 落盘）都能被它覆盖。用真实中文 wav 跑，断言必须出字。
 */
object PipelineTest {

    fun run(wav: File, modelDir: File): Int {
        val log = File(Paths.data, "pipeline.log")
        log.parentFile?.mkdirs()
        val sb = StringBuilder()

        return try {
            require(wav.isFile) { "wav 不存在: $wav" }
            require(LocalStt.isModelDir(modelDir)) { "模型目录无效: $modelDir" }

            val stt = LocalStt.open(modelDir)
            stt.use {
                val reader = com.k2fsa.sherpa.onnx.WaveReader(wav.absolutePath)
                var samples = reader.getSamples()
                val rate = reader.sampleRate
                if (rate != LocalStt.SAMPLE_RATE) {
                    samples = LinearResampler(rate, LocalStt.SAMPLE_RATE).process(samples)
                }

                val vad = Vad()
                val transcriber = StreamingTranscriber(stt)
                val segments = mutableListOf<com.luminclass.desktop.session.TranscriptSegment>()

                var pos = 0
                val frame = 320 // 20 ms
                var speechMs = 0L
                while (pos + frame <= samples.size) {
                    val chunk = samples.copyOfRange(pos, pos + frame)
                    pos += frame
                    val timeMs = pos * 1000L / LocalStt.SAMPLE_RATE
                    when (vad.accept(chunk).kind) {
                        Vad.Kind.SPEECH_START, Vad.Kind.SPEECH -> transcriber.feed(chunk, timeMs)?.let { segments += it }
                        Vad.Kind.SPEECH_END -> {
                            transcriber.feed(chunk, timeMs)?.let { segments += it }
                            transcriber.flush(timeMs)?.let { segments += it }
                            speechMs += timeMs
                        }
                        Vad.Kind.SILENCE -> Unit
                    }
                }
                transcriber.flush(pos * 1000L / LocalStt.SAMPLE_RATE)?.let { segments += it }
                transcriber.close()

                val text = segments.joinToString("\n") { it.text }
                sb.appendLine("samples=${samples.size} rate=$rate")
                sb.appendLine("segments=${segments.size}")
                sb.appendLine("chars=${text.length}")
                sb.appendLine("TEXT=$text")

                // 真落一次盘，验证原子写与 JSON 序列化
                val today = LocalDate.now()
                val record = LessonRecord(
                    id = "pipeline-test-${today}",
                    date = today.toString(),
                    classId = "test",
                    className = "自测班",
                    index = 0,
                    subject = "自测",
                    startAt = LocalDateTime.now().toString(),
                    endAt = LocalDateTime.now().toString(),
                    state = LessonState.TRANSCRIBED,
                    segments = segments,
                    speechMs = speechMs
                )
                SessionStore.save(record)
                val readBack = SessionStore.load(record.id, record.date)
                sb.appendLine("roundtrip=${readBack?.segments?.size == segments.size}")
                // 自测数据不留在正式记录里，否则首页会多出一条「自测」课
                runCatching { java.io.File(com.luminclass.desktop.session.SessionStore.dir(record.date), "${record.id}.json").delete() }
                val pass = segments.isNotEmpty() && text.isNotBlank() && readBack != null
                sb.appendLine("RESULT=${if (pass) "PASS" else "FAIL"}")
                log.writeText(sb.toString())
                println(sb)
                if (pass) 0 else 2
            }
        } catch (t: Throwable) {
            sb.appendLine("ERROR=${t.message}")
            sb.appendLine("RESULT=FAIL")
            runCatching { log.writeText(sb.toString()) }
            System.err.println(sb)
            2
        }
    }
}
