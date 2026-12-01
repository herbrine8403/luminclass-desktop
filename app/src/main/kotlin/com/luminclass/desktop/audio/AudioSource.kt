package com.luminclass.desktop.audio

/**
 * 音频源抽象。
 *
 * 麦克风之外还要有「回放 wav」的实现：CI 的 Windows runner 没有麦克风，
 * 但我们希望把录制会话（队列、VAD、切句、落盘、心跳）整条链路也测到，
 * 而不是只测识别器本身。
 */
interface AudioSource {
    val deviceName: String

    fun start(onFrame: (FloatArray) -> Unit, onError: (String) -> Unit = {})

    fun stop()
}
