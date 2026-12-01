package com.luminclass.desktop.core

import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.session.LessonRecord
import com.luminclass.desktop.session.LessonState
import com.luminclass.desktop.session.ShotRef
import com.luminclass.desktop.session.TranscriptSegment
import java.io.File
import java.time.format.DateTimeFormatter

/**
 * 把课堂记录导出成「能带走的东西」。
 *
 * 为什么要有这一层：录下来、转出来、总结完，成果一直锁在程序的 JSON 里。
 * 老师真正要做的事——写教案复盘、发给请假的学生、家长会上投屏——一件都做不了。
 * 这是 M4「报告可直接投屏」缺的那一半。
 *
 * 产物是**一个文件夹**，不是单文件：
 *
 * ```
 * 文档\LuminClass\2026-12-01 七年级3班\
 *     课堂记录.html      ← 双击就开，可投屏、可打印成 PDF
 *     课堂记录.md        ← 能贴进任何笔记软件
 *     截图\              ← 相对路径引用，整个文件夹拷走都不散
 * ```
 *
 * 截图**按时间穿插**在转写之间，而不是堆在文末。老师翻记录时想看的是
 * 「讲到这段时黑板上是什么」，图和文对不上位置就等于没有。
 */
object ClassroomExport {

    private val dateFmt = DateTimeFormatter.ofPattern("yyyy年M月d日")

    // ---------------------------------------------------------------- 对外入口

    /** 导出单独一节课。返回 HTML 主文件。 */
    fun exportLesson(lesson: LessonRecord, config: AppConfig): File =
        write(lesson.date, config.className, listOf(lesson), single = true)

    /**
     * 导出一天的全部课。
     *
     * @return HTML 主文件。当天一节课都没有时抛异常，由调用方提示。
     */
    fun exportDay(date: String, lessons: List<LessonRecord>, config: AppConfig): File {
        require(lessons.isNotEmpty()) { "这一天还没有课" }
        return write(date, config.className, lessons, single = false)
    }

    /** 测试用：把导出根临时指到别处，避免自测污染真实的「文档」目录。 */
    @Volatile
    var rootOverride: File? = null

    /** 导出目录的根：我的文档\LuminClass。 */
    fun rootDir(): File = rootOverride ?: File(documentsDir(), "LuminClass")

    // ---------------------------------------------------------------- 写盘

    private fun write(
        date: String,
        className: String,
        lessons: List<LessonRecord>,
        single: Boolean
    ): File {
        val day = runCatching { java.time.LocalDate.parse(date) }.getOrNull()
        val dayLabel = day?.format(dateFmt) ?: date
        val folderName = when {
            single && lessons.size == 1 ->
                "${date} ${className} 第${lessons[0].index}节 ${lessons[0].subject}"
            else -> "$date $className"
        }
        val dir = File(rootDir(), safeName(folderName))
        dir.mkdirs()
        val imgDir = File(dir, "截图")

        // 先把截图搬过来。文件名带毫秒时间戳，天然不会重名，
        // 同一天导第二次也只会覆盖同名文件，不会越积越多。
        val copied = mutableMapOf<String, Boolean>()
        for (l in lessons) {
            for (s in l.shots) {
                val key = "${l.id}/${s.file}"
                if (copied.containsKey(key)) continue
                val src = shotFile(l, s)
                val ok = src != null && src.isFile && runCatching {
                    imgDir.mkdirs()
                    src.copyTo(File(imgDir, s.file), overwrite = true)
                }.isSuccess
                copied[key] = ok
            }
        }

        val html = File(dir, "课堂记录.html")
        Paths.writeAtomic(html, renderHtml(dayLabel, className, lessons, copied))
        Paths.writeAtomic(File(dir, "课堂记录.md"), renderMarkdown(dayLabel, className, lessons, copied))

        Paths.log("export", "导出 ${lessons.size} 节课 → ${html.absolutePath}")
        return html
    }

    /** 截图原始位置：sessions/<date>/shots/<lessonId>/<file>。 */
    private fun shotFile(lesson: LessonRecord, shot: ShotRef): File =
        File(Paths.sessions, "${lesson.date}/shots/${lesson.id}/${shot.file}")

    // ---------------------------------------------------------------- HTML

    private fun renderHtml(
        dayLabel: String,
        className: String,
        lessons: List<LessonRecord>,
        copied: Map<String, Boolean>
    ): String {
        val title = if (lessons.size == 1) {
            "$className 第${lessons[0].index}节 ${lessons[0].subject}"
        } else {
            "$className · $dayLabel"
        }

        val sb = StringBuilder()
        sb.append(
            """
            <!doctype html>
            <html lang="zh-CN">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>${esc(title)}</title>
            <style>
            :root {
              --ink: #1b1c1e;
              --dim: #5b5f66;
              --faint: #8b9098;
              --line: #e3e5e9;
              --accent: #2f6b4f;
              --chip: #eef3ef;
            }
            * { box-sizing: border-box; }
            body {
              margin: 0;
              padding: 56px 24px 96px;
              background: #fff;
              color: var(--ink);
              font-family: "Microsoft YaHei", "PingFang SC", "Noto Sans CJK SC", "Source Han Sans SC", sans-serif;
              font-size: 18px;
              line-height: 1.85;
            }
            .wrap { max-width: 820px; margin: 0 auto; }
            header { border-bottom: 2px solid var(--ink); padding-bottom: 18px; margin-bottom: 32px; }
            h1 { font-size: 30px; margin: 0 0 8px; letter-spacing: .5px; }
            .meta { color: var(--dim); font-size: 15px; margin: 0; }
            h2 {
              font-size: 19px; margin: 40px 0 16px; padding-left: 11px;
              border-left: 4px solid var(--accent); line-height: 1.3;
            }
            .summary {
              background: var(--chip); border-radius: 10px; padding: 20px 24px;
              white-space: pre-wrap; margin-bottom: 8px;
            }
            .summary.empty { color: var(--faint); background: #f6f7f8; }
            .sec-head { display: flex; align-items: baseline; gap: 12px; margin: 44px 0 4px; }
            .sec-head h2 { margin: 0; }
            .sec-head .sub { color: var(--faint); font-size: 14px; }
            .row { display: flex; gap: 16px; margin: 0 0 10px; }
            .t {
              flex: 0 0 58px; color: var(--faint); font-size: 14px;
              font-variant-numeric: tabular-nums; padding-top: 3px;
            }
            .row p { margin: 0; flex: 1; }
            figure { margin: 20px 0 24px; }
            /* 板书动辄 1600×900，铺满宽度一张就吃掉整屏。
               一节课几十张，页面会长到没法翻。限高之后按比例缩，
               想看细节点一下就能开原图。 */
            figure a { display: block; }
            figure img {
              display: block;
              max-width: 100%;
              max-height: 42vh;
              width: auto;
              margin: 0 auto;
              border: 1px solid var(--line);
              border-radius: 8px;
            }
            figcaption { color: var(--faint); font-size: 13px; margin-top: 8px; text-align: center; }
            .empty-note { color: var(--faint); padding: 14px 0; }
            footer {
              margin-top: 64px; padding-top: 18px; border-top: 1px solid var(--line);
              color: var(--faint); font-size: 13px; line-height: 1.7;
            }
            /* 手机上打开（老师转给学生看）时四周留白太宽 */
            @media (max-width: 640px) {
              body { padding: 28px 16px 64px; }
              h1 { font-size: 24px; }
              .row { gap: 10px; }
              .t { flex-basis: 46px; font-size: 13px; }
            }
            @media print {
              body { padding: 0; font-size: 12pt; line-height: 1.7; }
              .wrap { max-width: none; }
              h2 { page-break-after: avoid; }
              figure { page-break-inside: avoid; }
              .row { page-break-inside: avoid; }
              figure img { max-height: 110mm; }
            }
            </style>
            </head>
            <body>
            <div class="wrap">
            <header>
              <h1>${esc(title)}</h1>
              <p class="meta">${esc(metaLine(lessons))}</p>
            </header>
            """.trimIndent()
        )

        for (lesson in lessons) {
            if (lessons.size > 1) {
                sb.append("<div class=\"sec-head\"><h2>")
                sb.append(esc("第${lesson.index}节 ${lesson.subject}"))
                sb.append("</h2><span class=\"sub\">")
                sb.append(esc("${lesson.startAt.hhmm()} – ${lesson.endAt?.hhmm() ?: "未收尾"}"))
                sb.append("</span></div>")
            }

            sb.append("<h2>本课摘要</h2>")
            val summary = lesson.summary?.trim().orEmpty()
            if (summary.isEmpty()) {
                sb.append("<div class=\"summary empty\">没有生成摘要。")
                sb.append(if (lesson.segments.isEmpty()) "这节课没有识别到语音。" else "未配置 AI，或仍在排队。")
                sb.append("</div>")
            } else {
                sb.append("<div class=\"summary\">").append(esc(summary)).append("</div>")
            }

            sb.append("<h2>课堂记录</h2>")
            if (lesson.segments.isEmpty()) {
                sb.append("<p class=\"empty-note\">这节课没有识别到语音。</p>")
            } else {
                sb.append(timeline(lesson, copied, html = true))
            }
        }

        sb.append("<footer>")
        sb.append("由 LuminClass v${BuildInfo.VERSION} 生成 · ")
        sb.append(esc(java.time.LocalDateTime.now().toString().substringBefore('.').replace('T', ' ')))
        sb.append("<br>文字由本地语音识别产生，可能有个别错字；截图按课堂时间点自动采集。")
        sb.append("</footer></div></body></html>")
        return sb.toString()
    }

    private fun metaLine(lessons: List<LessonRecord>): String {
        if (lessons.size == 1) {
            val l = lessons[0]
            return buildString {
                append(l.startAt.hhmm()).append(" – ").append(l.endAt?.hhmm() ?: "未收尾")
                append(" · ").append(l.segments.size).append(" 句")
                append(" · ").append(l.speechMs / 60000).append(" 分钟语音")
                if (l.shots.isNotEmpty()) append(" · ").append(l.shots.size).append(" 张截图")
            }
        }
        val totalSeg = lessons.sumOf { it.segments.size }
        val totalMin = lessons.sumOf { it.speechMs } / 60000
        val totalShot = lessons.sumOf { it.shots.size }
        return "共 ${lessons.size} 节 · $totalSeg 句 · $totalMin 分钟语音 · $totalShot 张截图"
    }

    /**
     * 图文时间轴：截图插到「它被拍下时正在讲的那句话」之前。
     *
     * 直接按 atMs 与 startMs 比较即可——两者都来自同一个采样时钟，
     * 不存在对齐问题。
     */
    private fun timeline(lesson: LessonRecord, copied: Map<String, Boolean>, html: Boolean): String {
        val sb = StringBuilder()
        val shots = lesson.shots.sortedBy { it.atMs }
        var si = 0

        fun flush(until: Long) {
            while (si < shots.size && shots[si].atMs <= until) {
                appendShot(sb, lesson, shots[si], copied, html)
                si++
            }
        }

        for (seg in lesson.segments.sortedBy { it.startMs }) {
            flush(seg.startMs)
            appendSegment(sb, seg, html)
        }
        flush(Long.MAX_VALUE)
        return sb.toString()
    }

    private fun appendSegment(sb: StringBuilder, seg: TranscriptSegment, html: Boolean) {
        if (html) {
            sb.append("<div class=\"row\"><span class=\"t\">")
                .append(seg.startMs.mmss())
                .append("</span><p>")
                .append(esc(seg.text))
                .append("</p></div>\n")
        } else {
            sb.append("- **").append(seg.startMs.mmss()).append("** ").append(seg.text).append('\n')
        }
    }

    private fun appendShot(
        sb: StringBuilder,
        lesson: LessonRecord,
        shot: ShotRef,
        copied: Map<String, Boolean>,
        html: Boolean
    ) {
        val ok = copied["${lesson.id}/${shot.file}"] == true
        if (html) {
            if (!ok) return
            // 图缩了，但板书上的字得能看清：包一层链接，点开就是原图。
            // 用 <a> 而不是 JS，因为这份文件会被拷到 U 盘、发到群里，
            // 任何多余的脚本都可能被拦。
            val src = "截图/" + esc(shot.file)
            sb.append("<figure><a href=\"").append(src).append("\" target=\"_blank\">")
                .append("<img src=\"").append(src).append("\" alt=\"板书截图\">")
                .append("</a><figcaption>").append(shot.atMs.mmss())
                .append(" 板书 / 投影</figcaption></figure>\n")
        } else {
            if (!ok) return
            sb.append('\n').append("![板书 ").append(shot.atMs.mmss()).append("](截图/")
                .append(shot.file).append(")\n\n")
        }
    }

    // ---------------------------------------------------------------- Markdown

    private fun renderMarkdown(
        dayLabel: String,
        className: String,
        lessons: List<LessonRecord>,
        copied: Map<String, Boolean>
    ): String {
        val title = if (lessons.size == 1) {
            "$className 第${lessons[0].index}节 ${lessons[0].subject}"
        } else {
            "$className · $dayLabel"
        }
        val sb = StringBuilder()
        sb.append("# ").append(title).append("\n\n")
        sb.append("> ").append(metaLine(lessons)).append("\n\n")

        for (lesson in lessons) {
            if (lessons.size > 1) {
                sb.append("## 第").append(lesson.index).append("节 ").append(lesson.subject)
                    .append("（").append(lesson.startAt.hhmm()).append(" – ")
                    .append(lesson.endAt?.hhmm() ?: "未收尾").append("）\n\n")
            }
            sb.append("### 本课摘要\n\n")
            val summary = lesson.summary?.trim().orEmpty()
            sb.append(summary.ifEmpty { "（没有生成摘要）" }).append("\n\n")
            sb.append("### 课堂记录\n\n")
            if (lesson.segments.isEmpty()) {
                sb.append("（这节课没有识别到语音）\n\n")
            } else {
                sb.append(timeline(lesson, copied, html = false)).append('\n')
            }
        }
        sb.append("---\n\n由 LuminClass v").append(BuildInfo.VERSION).append(" 生成。")
        sb.append("文字由本地语音识别产生，可能有个别错字。\n")
        return sb.toString()
    }

    // ---------------------------------------------------------------- 工具

    private fun Long.mmss(): String {
        val total = this / 1000
        return "%02d:%02d".format(total / 60, total % 60)
    }

    private fun String.hhmm(): String = if (length >= 16) substring(11, 16) else this

    private fun esc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    /** Windows 文件名里不能出现的字符，外加长度上限。 */
    private fun safeName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]"), "_").trim()
        return cleaned.ifBlank { "课堂记录" }.take(80)
    }

    /**
     * 文档目录。
     *
     * Windows 中文系统的「文档」真实目录名仍是 `Documents`，但被重定向到
     * OneDrive 时位置会变，所以先问 Shell 要，问不到再退回常见路径。
     */
    private fun documentsDir(): File {
        runCatching {
            javax.swing.filechooser.FileSystemView.getFileSystemView().defaultDirectory
        }.getOrNull()?.let { if (it.isDirectory) return it }

        val home = File(System.getProperty("user.home"))
        return sequenceOf(File(home, "Documents"), File(home, "文档"))
            .firstOrNull { it.isDirectory } ?: home
    }

    /** 给界面用的一句人话：这节课导出会包含什么。 */
    fun describe(lesson: LessonRecord): String = buildString {
        if (lesson.summary.isNullOrBlank()) append("摘要未生成") else append("含摘要")
        append(" · ").append(lesson.segments.size).append(" 句转写")
        if (lesson.shots.isNotEmpty()) append(" · ").append(lesson.shots.size).append(" 张截图")
        if (lesson.state == LessonState.RECORDING) append(" · 正在录制，建议下课后导出")
    }
}
