package com.luminclass.desktop.audio

import com.k2fsa.sherpa.onnx.WaveReader
import java.io.File

/**
 * 回放 wav 当麦克风。按 20 ms 实时节流，让会话层的队列、心跳、VAD 逻辑走真实时序。
 *
 * 只用于自测与排障（`--session-test`），不参与正式录制。
 */
class WavAudioSource(
    private val wav: File,
    private val targetRate: Int = 16_000
) : AudioSource {

    override val deviceName: String = "wav:${wav.name}"

    @Volatile private var running = false
    private var thread: Thread? = null

    override fun start(onFrame: (FloatArray) -> Unit, onError: (String) -> Unit) {
        running = true
        thread = Thread({
            try {
                val reader = WaveReader(wav.absolutePath)
                var samples = reader.getSamples()
                if (reader.sampleRate != targetRate) {
                    samples = LinearResampler(reader.sampleRate, targetRate).process(samples)
                }
                val frameSamples = targetRate / 50
                var pos = 0
                while (running && pos + frameSamples <= samples.size) {
                    onFrame(samples.copyOfRange(pos, pos + frameSamples))
                    pos += frameSamples
                    Thread.sleep(20)
                }
            } catch (t: Throwable) {
                if (running) onError(t.message ?: t::class.simpleName.orEmpty())
            }
        }, "luminclass-wav").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        thread?.join(1000)
        thread = null
    }
}
