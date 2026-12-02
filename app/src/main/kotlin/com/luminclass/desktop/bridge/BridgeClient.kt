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
    @SerialName("lessonEnd") val lessonEnd: String? = null,
    /**
     * 状态变更序号：插件每检测到一次「上课 / 下课 / 换节」就 +1。
     *
     * 直接模式靠它判断「这是一次新通知」还是「同一状态的重复播报」。
     * 老插件没有这个字段，反序列化后恒为 0，此时退回比较 phase + index。
     */
    val revision: Long = 0,
    /** phase 是怎么判出来的：state-enum / item-type / active-flag / subject / clock / none。排障用。 */
    val phaseReason: String = ""
)

@Serializable
data class BridgeHealth(val ok: Boolean = false, val version: String = "", val protocol: Int = 0)

@Serializable
data class BridgeLesson(
    val index: Int = 0,
    val subject: String = "",
    val start: String = "",
    val end: String = ""
)

@Serializable
data class BridgeSchedule(
    val date: String = "",
    val lessons: List<BridgeLesson> = emptyList(),
    /** 读不到时的原因（provider-null、class-plan-missing…），排障用。 */
    val note: String = ""
)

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

    /**
     * 今天这一天的课表。
     *
     * 超时给到 1.5 秒：插件那边是反射遍历课表对象，比 health/state 慢一个量级，
     * 用 800 ms 会在课表大的学校上偶发超时，然后被误判成「没有课表」。
     */
    fun schedule(): BridgeSchedule? = get("/v1/schedule", 1500)
        ?.let { runCatching { json.decodeFromString<BridgeSchedule>(it) }.getOrNull() }

    fun isOnline(): Boolean = health()?.ok == true

    /** 排障用：把插件自报的服务与属性名落盘，方便我们按真实版本适配。 */
    fun dump(): String? = get("/v1/dump", 1500)?.also {
        runCatching {
            val f = java.io.File(Paths.data, "bridge-dump.json")
            Paths.writeAtomic(f, it)
        }
    }
}
