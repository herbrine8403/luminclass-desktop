package com.luminclass.desktop.stt

import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * sherpa-onnx 原生库加载器。
 *
 * 官方把 JVM 绑定与原生库拆成两个 jar，原生库放在 `sherpa-onnx/native/<os>-<arch>/` 下，
 * 不会自动加载。这里在首次使用时把 .so/.dll 解压到临时目录并按依赖顺序 load：
 * 先 onnxruntime（被依赖），再 sherpa-onnx-jni（依赖方）。
 *
 * 加载失败不抛异常到调用方，而是返回结果对象——语音能力可以整体降级，
 * 但不能因此拖垮采集与上传主链路。
 */
object SherpaNative {

    private val state = AtomicReference<Result>(Result.NotTried)

    sealed interface Result {
        data object NotTried : Result
        data class Loaded(val dir: File, val platform: String) : Result
        data class Unavailable(val reason: String) : Result
    }

    val current: Result get() = state.get()

    @Synchronized
    fun ensureLoaded(): Result {
        state.get().let { if (it is Result.Loaded) return it }

        return runCatching { doLoad() }
            .fold(
                onSuccess = { state.set(it); it },
                onFailure = { e ->
                    val r = Result.Unavailable(e.message ?: e::class.simpleName.orEmpty())
                    state.set(r)
                    r
                }
            )
    }

    private fun doLoad(): Result.Loaded {
        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val (dirName, ext) = when {
            os.contains("win") -> "win-x64" to ".dll"
            os.contains("mac") -> "osx-aarch64" to ".dylib"
            else -> "linux-x64" to ".so"
        }
        require(arch.contains("64") || arch.contains("x86_64") || arch.contains("aarch64")) {
            "不支持的架构: $arch"
        }

        val runtimeLib = if (ext == ".dll") "onnxruntime.dll" else "libonnxruntime$ext"
        val jniLib = if (ext == ".dll") "sherpa-onnx-jni.dll" else "libsherpa-onnx-jni$ext"

        val target = File(System.getProperty("java.io.tmpdir"), "luminclass-sherpa-$dirName")
        target.mkdirs()

        val runtimeFile = extract("sherpa-onnx/native/$dirName/$runtimeLib", File(target, runtimeLib))
        val jniFile = extract("sherpa-onnx/native/$dirName/$jniLib", File(target, jniLib))

        System.load(runtimeFile.absolutePath)
        System.load(jniFile.absolutePath)

        return Result.Loaded(target, dirName)
    }

    private fun extract(resource: String, dest: File): File {
        val loader = SherpaNative::class.java.classLoader
            ?: error("classloader 不可用")
        if (dest.exists() && dest.length() > 0) return dest

        val stream = loader.getResourceAsStream(resource)
            ?: error("classpath 缺少 $resource（原生库 jar 未打入产物）")

        stream.use { input ->
            dest.outputStream().use { out -> input.copyTo(out) }
        }
        dest.setExecutable(true)
        return dest
    }
}
