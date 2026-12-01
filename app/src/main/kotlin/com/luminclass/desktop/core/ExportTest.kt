package com.luminclass.desktop.core

import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.session.LessonRecord
import com.luminclass.desktop.session.LessonState
import com.luminclass.desktop.session.ShotRef
import com.luminclass.desktop.session.TranscriptSegment
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.time.LocalDate
import javax.imageio.ImageIO

/**
 * [ClassroomExport] 的自测。
 *
 * 导出这件事有个讨厌的性质：它从来不报错。文件写出来了、大小也不为 0，
 * 双击打开却是满屏 HTML 标签或者裂图——而发现这件事的人往往是已经站在讲台上、
 * 准备投屏的老师。所以生成的产物必须在 CI 里被真的读回来检查一遍。
 *
 * 断言里最要紧的两条：
 * 1. 截图必须**落在正确位置**（讲到那句时拍的那张，要挨着那句）；
 * 2. 老师话里的 `<` `&` 必须被转义，否则一段代码板书就能把整页排版冲垮。
 */
object ExportTest {

    fun run(): Int {
        // 自测跑在 CI 的 runner 上，那里没有显示器。AWT 默认会去连 X server，
        // 一失败就是 NoClassDefFoundError: GraphicsEnvironment$LocalGE。
        // 必须在第一次碰 AWT 之前声明无头模式。
        System.setProperty("java.awt.headless", "true")

        val log = File(Paths.data, "export.log")
        log.parentFile?.mkdirs()
        val sb = StringBuilder()

        var pass = true
        fun check(name: String, ok: Boolean, detail: String = "") {
            if (!ok) pass = false
            sb.appendLine("${if (ok) "[OK]  " else "[FAIL]"} $name")
            if (!ok && detail.isNotBlank()) sb.appendLine("        $detail")
        }

        val tmp = File(Paths.data, "export-test")
        try {
            tmp.deleteRecursively()
            tmp.mkdirs()
            ClassroomExport.rootOverride = tmp

            val today = LocalDate.now().toString()
            val lessonId = "export-test-1"
            val shotDir = File(Paths.sessions, "$today/shots/$lessonId")
            shotDir.mkdirs()
            writeJpeg(File(shotDir, "shot-6000.jpg"))
            writeJpeg(File(shotDir, "shot-12000.jpg"))

            val lesson = LessonRecord(
                id = lessonId,
                date = today,
                classId = "test",
                className = "七年级 3 班",
                index = 3,
                subject = "语文",
                startAt = "${today}T08:55:00",
                endAt = "${today}T09:40:00",
                state = LessonState.SUMMARIZED,
                segments = mutableListOf(
                    TranscriptSegment(0, 4000, "今天我们讲《背影》，先看第一段。"),
                    // 故意带 HTML 特殊字符：真实课堂上老师念一段代码或数学不等式太常见了
                    TranscriptSegment(5000, 9000, "注意这个 a < b && c > d 的写法。"),
                    TranscriptSegment(10000, 15000, "这句话在第二张截图之后。")
                ),
                shots = mutableListOf(
                    ShotRef("shot-6000.jpg", 6_000, "h1"),
                    ShotRef("shot-12000.jpg", 12_000, "h2")
                ),
                summary = "本课讲了《背影》的段落结构与情感线索。",
                speechMs = 15_000
            )

            val html = ClassroomExport.exportLesson(lesson, AppConfig())
            val text = html.readText()

            check("HTML 已生成", html.isFile && html.length() > 800, "长度=${html.length()}")
            check("同目录有 Markdown", File(html.parentFile, "课堂记录.md").isFile)
            check("含课程标题", text.contains("七年级 3 班") && text.contains("语文"))
            check("含摘要原文", text.contains("《背影》的段落结构"))
            check("三句都在", listOf("先看第一段", "的写法", "第二张截图之后").all { text.contains(it) })
            check("时间戳是 mm:ss", text.contains(">00:00<") || text.contains("00:00"))

            // 转义：原文的 `<` 若原样落进 HTML，浏览器会把后面的内容当标签吃掉
            check("HTML 尖括号已转义", text.contains("a &lt; b"), "未找到 a &lt; b")
            check("ampersand 已转义", text.contains("&amp;&amp;"))
            check("没有裸标签残留", !text.contains("< b &&") && !text.contains("c > d 的写法"))

            // 图片真的被搬过去了——只写 img 标签而文件没拷，就是裂图
            val imgDir = File(html.parentFile, "截图")
            check("截图已复制到导出目录", File(imgDir, "shot-6000.jpg").isFile && File(imgDir, "shot-12000.jpg").isFile)
            check("HTML 引用相对路径", text.contains("src=\"截图/shot-6000.jpg\""))

            // 位置：第一张图应在「第二张截图之后」那句之前，第二张在其之后
            val i1 = text.indexOf("shot-6000.jpg")
            val i2 = text.indexOf("第二张截图之后")
            val i3 = text.indexOf("shot-12000.jpg")
            check(
                "截图按时间插在对应句旁",
                i1 in 1 until i2 && i2 in 1 until i3,
                "位置 img1=$i1 句子=$i2 img2=$i3"
            )

            // 一天的合并导出
            val second = lesson.copy(
                id = "export-test-2", index = 4, subject = "数学",
                summary = "讲了一元一次方程的解法。",
                shots = mutableListOf(),
                segments = mutableListOf(TranscriptSegment(0, 3000, "今天讲方程。"))
            )
            val dayHtml = ClassroomExport.exportDay(today, listOf(lesson, second), AppConfig())
            val dayText = dayHtml.readText()
            check("一天合并导出含两节课", dayText.contains("语文") && dayText.contains("数学"))
            check("合并页有总览", dayText.contains("共 2 节"))
            check("没截图的课也能导出", dayText.contains("讲了一元一次方程的解法"))

            // 空课不该崩，也不该悄悄生成一个空文件
            val empty = lesson.copy(id = "export-test-3", index = 9, segments = mutableListOf(), shots = mutableListOf(), summary = null)
            val emptyHtml = ClassroomExport.exportLesson(empty, AppConfig())
            check("空课导出不崩且写明原因", emptyHtml.readText().contains("没有识别到语音"))

            // 留一段成品给 CI 日志看：断言只能证明「结构对」，排版坏了它看不出来
            sb.appendLine()
            sb.appendLine("---- 成品片段 ----")
            sb.appendLine(text.substringAfter("<header>").take(1200))
            sb.appendLine("---- 片段结束 ----")

            sb.appendLine()
            sb.appendLine(if (pass) "RESULT=PASS" else "RESULT=FAIL")
        } catch (e: Throwable) {
            pass = false
            sb.appendLine("[FAIL] 抛出异常: ${e::class.simpleName}: ${e.message}")
            sb.appendLine("RESULT=FAIL")
        } finally {
            ClassroomExport.rootOverride = null
            runCatching { tmp.deleteRecursively() }
            log.writeText(sb.toString())
            println(sb.toString())
        }
        return if (pass) 0 else 2
    }

    /** 生成一张真的 jpeg：导出只是复制文件，但用假字节会让「能打开」这件事失去意义。 */
    private fun writeJpeg(target: File) {
        val ok = runCatching {
            val img = BufferedImage(64, 36, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            g.color = Color(240, 240, 235)
            g.fillRect(0, 0, 64, 36)
            g.color = Color(40, 60, 50)
            g.drawLine(4, 18, 60, 18)
            g.dispose()
            ImageIO.write(img, "jpg", target)
        }.isSuccess
        // 极少数环境连无头 AWT 都起不来；导出逻辑只关心文件在不在，
        // 这时退化成占位字节，别让一个与主题无关的环境问题把自测判死。
        if (!ok || !target.isFile || target.length() == 0L) {
            target.parentFile?.mkdirs()
            target.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        }
    }
}
