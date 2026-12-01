package com.luminclass.desktop.model

import com.luminclass.desktop.core.Paths
import com.luminclass.desktop.stt.LocalStt
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * 模型分发。
 *
 * 目录里同时躺着两套模型，不是覆盖关系：
 * - [PRIMARY]：X-ASR 中英双语带标点流式 zipformer（480 ms 切片，int8 约 134 MB）
 * - [LEGACY]：中文 14M 流式，老机器上已经有的那一份
 *
 * 分开放的理由很实在：下载 134 MB 在教室网里说断就断，断了不能把能用的旧模型
 * 一起弄坏。新模型校验通过、加载成功，引擎才切过去；中途失败就当没这回事。
 */
object ModelManager {

    const val PRIMARY = "xasr"
    const val LEGACY = "zh14"

    fun dir(name: String): File = File(Paths.models, name)

    fun primaryDir(): File = dir(PRIMARY)

    fun legacyDir(): File = dir(LEGACY)

    fun isReady(name: String): Boolean = LocalStt.isModelDir(dir(name))

    /** 当前真正能用的模型：优先新模型，没下成/下坏了退回旧的。null 表示一个都没有。 */
    fun activeDir(): File? =
        sequenceOf(primaryDir(), legacyDir()).firstOrNull { LocalStt.isModelDir(it) }

    /**
     * 界面和诊断里显示的名字。
     *
     * 吃过「装上的到底是不是新版」的亏，模型也得能一眼认出来——
     * 不然又会出现「换了模型怎么没变化」，其实是根本没加载上。
     */
    fun label(dir: File?): String = when {
        dir == null -> "未加载"
        dir.name == PRIMARY -> "X-ASR 中英带标点 · 480ms int8"
        dir.name == LEGACY -> "中文 14M 流式（旧）"
        else -> dir.name
    }

    /**
     * 确保指定模型可用。阻塞调用，放在后台线程；返回 null 表示失败。
     * @param onProgress 0f..1f，-1f 表示不确定进度（解压阶段）
     */
    fun ensure(
        name: String,
        url: String,
        expectedSha256: String = "",
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): File? {
        Paths.ensure()
        val target = dir(name)
        if (LocalStt.isModelDir(target)) return target

        // 1) 随包 / 手动放置：exe 同级的 models/<name>
        bundledModel(name)?.let { bundled ->
            onProgress(-1f, "使用随包模型 ${bundled.absolutePath}")
            return if (copyInto(bundled, target)) target else null
        }

        if (url.isBlank()) {
            onProgress(0f, "未配置模型地址，且未找到随包模型")
            return null
        }

        // 2) 已下载的 zip
        val zip = File(Paths.models, "asr-$name.zip")
        if (!zip.isFile || zip.length() < 1024L * 1024L) {
            if (!downloadAny(url, zip, expectedSha256, onProgress)) return null
        }

        onProgress(-1f, "解压模型…")
        return if (extract(name, zip, target) && looksIntact(target)) {
            runCatching { zip.delete() }
            onProgress(1f, "模型就绪")
            target
        } else {
            onProgress(0f, "模型解压失败")
            null
        }
    }

    /**
     * 解压完再看一眼：文件在不在、够不够大。
     *
     * 代理返回错误页、连接断在半路，都可能留下一个"能解开"但内容残缺的包。
     * encoder 是模型主体（X-ASR 是 155 MB），小于 5 MB 基本可以断定是残包。
     * 校验通不过就不写进正式目录，旧模型继续用。
     */
    private fun looksIntact(dir: File): Boolean {
        if (!LocalStt.isModelDir(dir)) return false
        val encoder = dir.listFiles { f -> f.name.startsWith("encoder") && f.name.endsWith(".onnx") }
            ?.maxByOrNull { it.length() } ?: return false
        return encoder.length() > 5L * 1024 * 1024
    }

    private fun bundledModel(name: String): File? {
        val candidates = buildList {
            // jpackage 安装后，exe 位于 app/ 目录，模型若随包则同级
            val appHome = System.getProperty("jpackage.app-path")?.let { File(it).parentFile }
            if (appHome != null) add(File(appHome, "models/$name"))
            add(File(Paths.data, "bundled/$name"))
        }
        return candidates.firstOrNull { LocalStt.isModelDir(it) }
    }

    private fun copyInto(source: File, target: File): Boolean = runCatching {
        target.deleteRecursively()
        target.mkdirs()
        source.listFiles()?.forEach { f ->
            if (f.isDirectory) f.copyRecursively(File(target, f.name), overwrite = true)
            else f.copyTo(File(target, f.name), overwrite = true)
        }
        LocalStt.isModelDir(target)
    }.getOrDefault(false)

    /**
     * GitHub 在国内教室网里经常慢到几十 KB/s，甚至直接握手失败。
     *
     * 134 MB 的模型靠单一路径下载，断一次就得从头来。这里排好几个通道，
     * 前一个彻底失败就换下一个；断点文件是共用的，换通道接着下，不浪费已下载的部分。
     * 用户自己配的地址如果不是 GitHub，就只下那一个，不擅自套代理。
     */
    private fun sources(url: String): List<String> {
        if (!url.startsWith("https://github.com/")) return listOf(url)
        return listOf(
            url,
            "https://hk.gh-proxy.com/$url",
            "https://cdn.gh-proxy.com/$url"
        )
    }

    private fun downloadAny(
        url: String,
        target: File,
        expectedSha256: String,
        onProgress: (Float, String) -> Unit
    ): Boolean {
        val list = sources(url)
        for ((index, src) in list.withIndex()) {
            if (index > 0) {
                Paths.log("model", "换下载通道 #${index + 1}: ${src.substringBefore("/https")}")
                onProgress(0f, "直连失败，换备用通道（${index + 1}/${list.size}）")
            }
            if (download(src, target, expectedSha256, onProgress)) return true
        }
        return false
    }

    private fun download(
        url: String,
        target: File,
        expectedSha256: String,
        onProgress: (Float, String) -> Unit
    ): Boolean {
        val part = File(target.parentFile, target.name + ".part")
        var attempt = 0
        // 每个通道只试两次：外层还有多个通道，总共能试六次，
        // 但不会在某一个死掉的通道上耗掉五分钟。
        while (attempt < 2) {
            attempt++
            try {
                val existing = if (part.isFile) part.length() else 0L
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    onProgress(0f, "下载失败 HTTP $code")
                    return false
                }

                // 只有服务器真回了 206，才算续传。
                //
                // GitHub Release 会 302 到 objects.githubusercontent.com，而
                // HttpURLConnection 跨域重定向时不带自定义请求头，Range 直接丢了，
                // 服务器照样回 200 + 全量数据。还按「已有 existing 字节」去追加写，
                // 文件就是前半截旧数据 + 整个新文件的缝合怪，解压必炸。
                // 之前那个 100 MB 的包没暴露，是因为大多数时候一路写完了；
                // 换成 134 MB，断一次就废。
                val resuming = existing > 0 && code == 206
                if (existing > 0 && !resuming) {
                    Paths.log("model", "服务器没按续传回（HTTP $code），从头下 ${target.name}")
                }
                val base = if (resuming) existing else 0L
                val total = if (conn.contentLengthLong > 0) conn.contentLengthLong + base else -1L
                var written = base
                conn.inputStream.use { input ->
                    java.io.FileOutputStream(part, resuming).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            written += n
                            if (total > 0) onProgress(
                                (written.toFloat() / total).coerceIn(0f, 0.99f),
                                "下载模型 ${written / 1048576} / ${total / 1048576} MB"
                            )
                        }
                    }
                }
                if (total > 0 && written != total) error("连接中断（$written/$total 字节）")
                if (expectedSha256.isNotBlank() && !sha256(part).equals(expectedSha256, ignoreCase = true)) {
                    part.delete()
                    error("校验和不匹配")
                }
                part.renameTo(target)
                return true
            } catch (e: Exception) {
                Paths.log("model", "第 $attempt 次下载失败: ${e.message}")
                onProgress(0f, "下载中断，重试中（$attempt/3）")
            }
        }
        return false
    }

    private fun extract(name: String, zip: File, target: File): Boolean = runCatching {
        val tmp = File(Paths.models, "$name.tmp")
        tmp.deleteRecursively()
        tmp.mkdirs()
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            var entry = zin.nextEntry
            while (entry != null) {
                val entryName = entry.name
                if (!entryName.endsWith("/")) {
                    val out = File(tmp, entryName)
                    // 防目录穿越
                    if (!out.canonicalPath.startsWith(tmp.canonicalPath)) error("非法压缩包路径: $entryName")
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zin.copyTo(it) }
                }
                entry = zin.nextEntry
            }
        }
        val root = tmp.walkTopDown().firstOrNull { it.isDirectory && LocalStt.isModelDir(it) }
            ?: tmp.takeIf { LocalStt.isModelDir(it) }
            ?: error("压缩包里找不到模型文件")
        target.deleteRecursively()
        target.mkdirs()
        root.listFiles()?.forEach { f ->
            if (f.isDirectory) f.copyRecursively(File(target, f.name), overwrite = true)
            else f.copyTo(File(target, f.name), overwrite = true)
        }
        tmp.deleteRecursively()
        true
    }.onFailure { Paths.log("model", "解压失败: ${it.message}") }.getOrDefault(false)

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
