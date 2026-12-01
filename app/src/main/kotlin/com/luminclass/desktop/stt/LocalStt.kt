package com.luminclass.desktop.stt

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.WaveReader
import com.luminclass.desktop.core.Paths
import java.io.File

/**
 * 本地流式识别（sherpa-onnx / zipformer）。
 *
 * 两个入口：
 * - [transcribeWav]：整段离线跑，用于课后批量重转与自测
 * - [newSession]：边喂边出字，用于上课实时
 *
 * 模型目录需包含 encoder/decoder/joiner（int8 或 fp32）与 tokens.txt，
 * 文件名按 sherpa 官方发布结构自动发现，不写死版本号。
 */
class LocalStt private constructor(
    private val recognizer: OnlineRecognizer,
    val modelDir: File,
) : AutoCloseable {

    /** 流式会话：调用方按 100 ms 左右的块持续 [accept]。 */
    inner class Session internal constructor(private val stream: OnlineStream) {
        fun accept(samples: FloatArray, sampleRate: Int) {
            stream.acceptWaveform(samples, sampleRate)
            drain()
        }

        /** 当前已识别的文本（未定稿）。 */
        fun text(): String = recognizer.getResult(stream).text

        /** 是否检测到一句话结束（端点），可用于切分句子。 */
        fun isEndpoint(): Boolean = recognizer.isEndpoint(stream)

        fun reset() = recognizer.reset(stream)

        /** 把缓冲里剩余的帧推完，然后取结果。 */
        fun finish(): String {
            // 尾巴会丢字。流式 transducer 在 inputFinished 之后就不再往外吐 token，
            // 可最后一两个字还压在最后几帧里——「……是星期三」收成「……是」。
            // 补 1 秒静音再收口，让模型把话说完。
            stream.acceptWaveform(FloatArray(SAMPLE_RATE), SAMPLE_RATE)
            stream.inputFinished()
            drain()
            return text()
        }

        private fun drain() {
            while (recognizer.isReady(stream)) recognizer.decode(stream)
        }

        fun close() = stream.release()
    }

    fun newSession(): Session = Session(recognizer.createStream())

    fun transcribeWav(file: File): String {
        val reader = WaveReader(file.absolutePath)
        val session = newSession()
        try {
            session.accept(reader.getSamples(), reader.sampleRate)
            return session.finish()
        } finally {
            session.close()
        }
    }

    override fun close() = recognizer.release()

    companion object {
        private val ENCODER = Regex("encoder.*\\.onnx")
        private val DECODER = Regex("decoder.*\\.onnx")
        private val JOINER = Regex("joiner.*\\.onnx")

        const val SAMPLE_RATE = 16000

        /**
         * 两代模型的架构不一样，传错会直接崩在加载阶段。
         *
         * 老的 14M 中文模型是标准 zipformer；X-ASR 是 zipformer2，
         * encoder 元数据里没有 attention_dims，用 zipformer 去解就是
         * `'attention_dims' does not exist in the metadata`。
         */
        private fun modelTypeOf(dir: File): String =
            if (dir.name.contains("xasr") || dir.name.contains("x-asr")) "zipformer2" else "zipformer"

        fun isModelDir(dir: File): Boolean = dir.isDirectory &&
            dir.listFiles()?.any { ENCODER.matches(it.name) } == true &&
            File(dir, "tokens.txt").isFile

        /** 优先 int8（体积小、CPU 更快），没有则退回 fp32。 */
        private fun pick(dir: File, pattern: Regex): File {
            val all = dir.listFiles { f -> pattern.matches(f.name) }?.sortedBy { it.name }
                ?: error("模型目录不可读: $dir")
            require(all.isNotEmpty()) { "缺少 ${pattern.pattern} 于 $dir" }
            return all.firstOrNull { it.name.contains("int8") } ?: all.first()
        }

        fun open(modelDir: File, threads: Int = 2): LocalStt {
            val native = SherpaNative.ensureLoaded()
            if (native is SherpaNative.Result.Unavailable) error("原生库不可用: ${native.reason}")
            require(isModelDir(modelDir)) { "不是有效的模型目录: $modelDir" }

            // 架构判断错了不该直接罢工：先按目录名猜，猜错再换另一种。
            // 用户把模型目录改个名就崩在这里，太脆。
            val preferred = modelTypeOf(modelDir)
            val alternate = if (preferred == "zipformer2") "zipformer" else "zipformer2"
            var lastError: Throwable? = null
            for (type in listOf(preferred, alternate)) {
                val loaded = runCatching { LocalStt(build(modelDir, type, threads), modelDir) }
                loaded.onSuccess {
                    if (type != preferred) Paths.log("stt", "按 $preferred 加载失败，改以 $type 加载成功")
                    return it
                }
                lastError = loaded.exceptionOrNull()
                Paths.log("stt", "模型(${modelDir.name}) 按 $type 加载失败: ${lastError?.message}")
            }
            throw lastError ?: IllegalStateException("模型加载失败: $modelDir")
        }

        private fun build(modelDir: File, modelType: String, threads: Int): OnlineRecognizer {
            val modelConfig = OnlineModelConfig.Builder()
                .setTransducer(
                    OnlineTransducerModelConfig.Builder()
                        .setEncoder(pick(modelDir, ENCODER).absolutePath)
                        .setDecoder(pick(modelDir, DECODER).absolutePath)
                        .setJoiner(pick(modelDir, JOINER).absolutePath)
                        .build()
                )
                .setTokens(File(modelDir, "tokens.txt").absolutePath)
                .setNumThreads(threads)
                .setModelType(modelType)
                .setDebug(false)
                .build()

            val config = OnlineRecognizerConfig.Builder()
                .setFeatureConfig(
                    FeatureConfig.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setFeatureDim(80)
                        .build()
                )
                .setOnlineModelConfig(modelConfig)
                .setDecodingMethod("greedy_search")
                .setEnableEndpoint(true)
                .build()

            return OnlineRecognizer(config)
        }
    }
}
