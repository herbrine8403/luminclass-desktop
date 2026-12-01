package com.luminclass.desktop.bridge

import com.luminclass.desktop.core.Paths
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

@Serializable
data class BridgeState(
    val phase: String = "unknown",
    val subject: String? = null,
    val lessonIndex: Int = 0,
    val remainingSeconds: Int = 0,
    @SerialName("lessonStart") val lessonStart: String? = null,
    @SerialName("lessonEnd") val lessonEnd: String? = null
)

@Serializable
data class BridgeHealth(val ok: Boolean = false, val version: String = "", val protocol: Int = 0)

/**
 * 与 ClassIsland 插件通信。
 *
 * 插件只监听 127.0.0.1，用最朴素的 HTTP/1.1 + Connection: close，
 * 不引入 WebSocket，也不需要鉴权——同机进程，别的机器连不上。
 */
class BridgeClient(private val port: Int = 51823) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun get(path: String, timeoutMs: Int = 800): String? = runCatching {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.getOutputStream().apply {
                write("GET $path HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            val raw = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).readText()
            val idx = raw.indexOf("\r\n\r\n")
            if (idx < 0) null else raw.substring(idx + 4)
        }
    }.getOrNull()

    fun health(): BridgeHealth? = get("/v1/health")
        ?.let { runCatching { json.decodeFromString<BridgeHealth>(it) }.getOrNull() }

    fun state(): BridgeState? = get("/v1/state")
        ?.let { runCatching { json.decodeFromString<BridgeState>(it) }.getOrNull() }

    fun isOnline(): Boolean = health()?.ok == true

    /** 排障用：把插件自报的服务与属性名落盘，方便我们按真实版本适配。 */
    fun dump(): String? = get("/v1/dump", 1500)?.also {
        runCatching {
            val f = java.io.File(Paths.data, "bridge-dump.json")
            Paths.writeAtomic(f, it)
        }
    }
}
