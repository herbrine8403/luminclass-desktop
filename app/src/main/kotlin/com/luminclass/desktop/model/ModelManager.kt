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

    /**
     * 被停用的模型。
     *
     * 有些坏法 Java 抓不住：sherpa 的 C++ 侧直接访问空指针，进程当场消失，
     * 连一行异常都留不下。用户看到的是「界面闪一下就没」，重启还是闪——
     * 因为下次启动照样去加载同一个模型。
     *
     * 所以加载前先落个戳，加载成功再抹掉。下次启动发现戳还在，就说明
     * 上次正是死在这一步，把这个模型停掉，退回能用的那个。宁可准确率低，
     * 也不能让整个程序打不开。
     */
    private val disabledFile: File get() = File(Paths.models, "disabled.txt")

    fun disabled(): Set<String> = runCatching {
        disabledFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }.getOrDefault(emptySet())

    fun disable(name: String) {
        if (name.isBlank() || name in disabled()) return
        runCatching {
            Paths.models.mkdirs()
            disabledFile.appendText("$name\n")
        }
    }

    fun enable(name: String) {
        val keep = disabled() - name
        runCatching {
            if (keep.isEmpty()) disabledFile.delete()
            else disabledFile.writeText(keep.joinToString("\n", postfix = "\n"))
        }
    }

    /** 当前真正能用的模型：优先新模型，没下成/下坏了/崩过就退回旧的。null 表示一个都没有。 */
    fun activeDir(): File? {
        val off = disabled()
        return sequenceOf(primaryDir(), legacyDir())
            .filter { it.name !in off }
            .firstOrNull { LocalStt.isModelDir(it) && (it.name != PRIMARY || verified(it)) }
    }

    // ------------------------------------------------------------ 完整性

    /**
     * 已知正确模型的文件指纹。
     *
     * 为什么非要有这一步：走 GitHub 代理下 131 MB，断一次就会拿 Range 续传。
     * 而代理对 Range 的支持并不可靠——回 206 但偏移对不上，拼出来的 zip
     * **结构完好、内容错位**。ZipInputStream 根本不校验 CRC，于是解压"成功"了，
     * 解出来的却是一堆错字节。encoder 的元数据少了 query_head_dims，sherpa 的
     * C++ 侧读到就 exit(-1)，JVM 连异常都抛不出来，用户看到的是「界面闪一下
     * 就没了」，重装、重启全都没用。
     *
     * 校验在解压完成、搬进正式目录之前做。坏包当场扔掉，绝不落到能加载的位置。
     */
    private val EXPECTED = linkedMapOf(
        "encoder.int8.onnx" to "908596dcc137a73b95be908ca55e88caa1b3dbbe8027c171615f4b0609c5eb1e",
        "decoder.onnx" to "a1cbc9eac2d5e3fb6617a218c67ad6daaa7f4e0fd225f08b2c22ab0413c8c257",
        "joiner.int8.onnx" to "aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3"
    )

    /** 一次会话里验过就不重复算——155 MB 的 SHA-256 要一秒多，UI 线程等不起。 */
    @Volatile private var verifiedPath: String? = null

    private fun fingerprintKey(): String = EXPECTED.values.joinToString(",").hashCode().toString()

    /**
     * 目录里的模型文件是不是原样。
     *
     * 算一次就在目录里留个 `.verified` 标记，之后每次启动秒过。重下解压时
     * 整个目录先删，标记自然跟着没了，不会出现「文件换了但标记还在」。
     */
    fun verified(dir: File): Boolean {
        if (verifiedPath == dir.absolutePath) return true
        val key = fingerprintKey()
        val mark = File(dir, ".verified")
        if (mark.isFile && runCatching { mark.readText().trim() }.getOrNull() == key) {
            verifiedPath = dir.absolutePath
            return true
        }
        for ((name, want) in EXPECTED) {
            val f = File(dir, name)
            if (!f.isFile) {
                Paths.log("model", "${dir.name} 缺少 $name")
                return false
            }
            val got = runCatching { sha256(f) }.getOrNull()
            if (got == null || !got.equals(want, ignoreCase = true)) {
                Paths.log("model", "${dir.name}/$name 指纹不符（期望 $want，实际 ${got ?: "读不出"}）")
                return false
            }
        }
        runCatching { mark.writeText(key) }
        verifiedPath = dir.absolutePath
        return true
    }

    /** 忽略缓存重新验一次（诊断用）。 */
    fun verifyFresh(dir: File): Boolean {
        verifiedPath = null
        runCatching { File(dir, ".verified").delete() }
        return verified(dir)
    }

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

        // 崩过一次的模型不再自动加载，哪怕文件看起来是完整的——
        // 文件完整不等于这台机器跑得动它。
        if (name in disabled()) {
            onProgress(0f, "模型 $name 已停用（上次加载时程序崩溃）")
            return null
        }

        val target = dir(name)
        if (LocalStt.isModelDir(target)) {
            // 已有目录也要验。上一次很可能就是"解压成功、内容错位"留下的，
            // 不验的话每次启动都去加载它，每次都崩。
            if (name != PRIMARY || verified(target)) return target
            Paths.log("model", "已有模型 ${name} 指纹不通过，删掉重下")
            target.deleteRecursively()
            verifiedPath = null
        }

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
        return if (extract(name, zip, target)) {
            runCatching { zip.delete() }
            onProgress(1f, "模型就绪")
            target
        } else {
            onProgress(0f, "模型包损坏（解压后校验不通过），已丢弃")
            null
        }
    }

    /**
     * 解压完再看一眼：文件在不在、够不够大。
     *
     * 代理返回错误页、连接断在半路，都可能留下一个"能解开"但内容残缺的包。
     * 只查大小是不够的——错位的字节大小照样对。真正的判定在 [verified]，
     * 这里留着是给没有指纹的老模型兜底。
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
                // 代理通道一律从头下。
                //
                // 它们对 Range 的支持不可靠：回 206，但内容偏移对不上。
                // 拼出来的 zip 结构完好、内容错位，ZipInputStream 又不校验 CRC，
                // 解压"成功"了，字节是错的——比明着失败恶劣得多。
                // 宁可多下一次，也不要一个悄悄坏掉的包。
                val resumable = url.startsWith("https://github.com/")
                if (!resumable && part.isFile) part.delete()
                val existing = if (resumable && part.isFile) part.length() else 0L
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

        // 在搬进正式目录之前判死活。
        // 放到加载时才发现，代价是进程被 native 直接带走，用户连原因都看不见。
        if (name == PRIMARY) {
            for ((file, want) in EXPECTED) {
                val f = File(root, file)
                if (!f.isFile) error("压缩包里缺少 $file")
                val got = sha256(f)
                if (!got.equals(want, ignoreCase = true)) {
                    error("$file 解压后内容损坏（期望 ${want.take(12)}…，实际 ${got.take(12)}…）")
                }
            }
        } else if (!looksIntact(root)) {
            error("解压后文件不完整")
        }

        target.deleteRecursively()
        target.mkdirs()
        verifiedPath = null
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
