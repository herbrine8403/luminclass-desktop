package com.luminclass.desktop.ai

import com.luminclass.desktop.config.AgnesConfig
import com.luminclass.desktop.core.Paths
import com.luminclass.desktop.session.LessonRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate

/**
 * 单节课的粗摘要。
 *
 * 走「省钱模式」：只发转写文本，不发音频、不发截图；一课一次，日上限默认 10 次。
 * 真正的全天终稿交给服务端（DeepSeek），客户端不碰最终汇总，避免重复计费。
 */
class AgnesClient(private val cfg: AgnesConfig) {

    data class Result(val text: String, val model: String)

    class QuotaExceeded(val limit: Int) : Exception("今日 AI 调用已达上限 $limit 次")
    class NotConfigured : Exception("未配置 AI 接口（设置里填 baseUrl 与 apiKey）")

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun isConfigured(): Boolean = cfg.baseUrl.isNotBlank() && cfg.apiKey.isNotBlank()

    fun summarize(lesson: LessonRecord): Result {
        if (!isConfigured()) throw NotConfigured()
        consumeQuota()
        val prompt = """
            你是一位中学教研助理。下面是一节${lesson.subject}课的课堂实录（自动语音转写，可能有错字和断句错误）。
            请输出：
            1. 本节课讲了什么（不超过 80 字）
            2. 3–5 个知识点
            3. 老师强调的易错点或作业（若有）
            要求：只依据转写内容，不要编造；转写残缺处直接跳过。
        """.trimIndent()

        return chat(prompt, lesson.transcriptForPrompt())
    }

    fun ask(question: String, context: String): Result {
        if (!isConfigured()) throw NotConfigured()
        consumeQuota()
        return chat(
            "你是班级学习助理。只根据给出的课堂摘要回答，信息不足就直说不知道。",
            "课堂摘要：\n$context\n\n问题：$question"
        )
    }

    private fun chat(system: String, user: String): Result {
        val body = buildJsonObject {
            put("model", cfg.model)
            put("temperature", 0.3)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system"); put("content", system)
                })
                add(buildJsonObject {
                    put("role", "user"); put("content", user)
                })
            })
        }.toString()

        val base = cfg.baseUrl.trimEnd('/')
        val url = if (base.endsWith("/v1")) "$base/chat/completions" else "$base/v1/chat/completions"

        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build()
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(90))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer ${cfg.apiKey}")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()

        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) {
            error("AI 接口返回 ${response.statusCode()}: ${response.body().take(300)}")
        }
        val root = json.parseToJsonElement(response.body()).jsonObject
        val content = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.content
            ?: error("AI 响应缺少 choices[0].message.content")
        return Result(content.trim(), cfg.model)
    }

    companion object {
        /** 按天计数的本地配额，防止接口被刷爆（也防止我们的账单被刷爆）。 */
        fun usedToday(): Int {
            val f = java.io.File(Paths.data, "ai-usage.txt")
            if (!f.isFile) return 0
            val line = f.readText().trim()
            val (date, count) = line.split(":", limit = 2).let { it.getOrNull(0) to it.getOrNull(1) }
            return if (date == LocalDate.now().toString()) count?.toIntOrNull() ?: 0 else 0
        }
    }

    private fun consumeQuota() {
        val limit = cfg.dailyLimit
        val used = usedToday()
        if (used >= limit) throw QuotaExceeded(limit)
        Paths.writeAtomic(java.io.File(Paths.data, "ai-usage.txt"), "${LocalDate.now()}:${used + 1}")
    }
}
