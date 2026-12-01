package com.luminclass.desktop.net

import com.luminclass.desktop.core.Paths
import com.luminclass.desktop.session.LessonRecord
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * 把一节课的成品推到服务端。
 *
 * 只推文本与截图元数据，不推音频（音频默认不落盘）。
 * 服务端用 (classId, date, index) 做幂等，重复推同一个 id 不会产生重复记录。
 */
class HubClient(
    private val baseUrl: String,
    private val apiKey: String = ""
) {
    private val json = Json { encodeDefaults = true; prettyPrint = false }
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

    fun isConfigured(): Boolean = baseUrl.isNotBlank()

    fun upload(record: LessonRecord, shotsDir: java.io.File? = null): Boolean {
        if (!isConfigured()) return false
        val url = baseUrl.trimEnd('/') + "/api/sessions"
        val payload = json.encodeToString(LessonRecord.serializer(), record)

        repeat(3) { attempt ->
            val ok = runCatching {
                val req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json")
                    .apply { if (apiKey.isNotBlank()) header("X-Api-Key", apiKey) }
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build()
                val resp = client.send(req, HttpResponse.BodyHandlers.ofString())
                resp.statusCode() in 200..299
            }.getOrElse {
                Paths.log("hub", "上传失败(${attempt + 1}/3): ${it.message}")
                false
            }
            if (ok) return true
            Thread.sleep(2000L * (attempt + 1))
        }
        return false
    }
}
