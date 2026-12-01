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
 * 打包装进去会让安装包多 100 MB、每次升级都重传；首启下载则依赖教室网络。
 * 折中：优先找随包的 `models/zh14`（现场 U 盘拷贝也行），没有才下载，
 * 下载支持断点续传——教室网动不动就断，重下 100 MB 谁都受不了。
 */
object ModelManager {

    private const val DIR_NAME = "zh14"

    fun modelDir(): File = File(Paths.models, DIR_NAME)

    fun isReady(): Boolean = LocalStt.isModelDir(modelDir())

    /**
     * 确保模型可用。阻塞调用，放在后台线程；返回 null 表示失败。
     * @param onProgress 0f..1f，-1f 表示不确定进度（解压阶段）
     */
    fun ensure(
        url: String,
        expectedSha256: String = "",
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): File? {
        Paths.ensure()
        val target = modelDir()
        if (LocalStt.isModelDir(target)) return target

        // 1) 随包 / 手动放置：exe 同级的 models/zh14
        bundledModel()?.let { bundled ->
            onProgress(-1f, "使用随包模型 ${bundled.absolutePath}")
            return if (copyInto(bundled, target)) target else null
        }

        if (url.isBlank()) {
            onProgress(0f, "未配置模型地址，且未找到随包模型")
            return null
        }

        // 2) 已下载的 zip
        val zip = File(Paths.models, "asr-zh14.zip")
        if (!zip.isFile || zip.length() < 1024L * 1024L) {
            val ok = download(url, zip, expectedSha256, onProgress)
            if (!ok) return null
        }

        onProgress(-1f, "解压模型…")
        return if (extract(zip, target) && LocalStt.isModelDir(target)) {
            runCatching { zip.delete() }
            onProgress(1f, "模型就绪")
            target
        } else {
            onProgress(0f, "模型解压失败")
            null
        }
    }

    private fun bundledModel(): File? {
        val candidates = buildList {
            // jpackage 安装后，exe 位于 app/ 目录，模型若随包则同级
            val appHome = System.getProperty("jpackage.app-path")?.let { File(it).parentFile }
            if (appHome != null) add(File(appHome, "models/$DIR_NAME"))
            add(File(Paths.data, "bundled/$DIR_NAME"))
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

    private fun download(
        url: String,
        target: File,
        expectedSha256: String,
        onProgress: (Float, String) -> Unit
    ): Boolean {
        val part = File(target.parentFile, target.name + ".part")
        var attempt = 0
        while (attempt < 3) {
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
                val total = conn.contentLengthLong + existing
                var written = existing
                conn.inputStream.use { input ->
                    java.io.FileOutputStream(part, existing > 0).use { out ->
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
                if (total > 0 && written < total) error("连接中断")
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

    private fun extract(zip: File, target: File): Boolean = runCatching {
        val tmp = File(Paths.models, "$DIR_NAME.tmp")
        tmp.deleteRecursively()
        tmp.mkdirs()
        ZipInputStream(zip.inputStream().buffered()).use { zin ->
            var entry = zin.nextEntry
            while (entry != null) {
                val name = entry.name
                if (!name.endsWith("/")) {
                    val out = File(tmp, name)
                    // 防目录穿越
                    if (!out.canonicalPath.startsWith(tmp.canonicalPath)) error("非法压缩包路径: $name")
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
