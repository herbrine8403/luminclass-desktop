package com.luminclass.desktop.config

import com.luminclass.desktop.core.Paths
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.LocalTime

@Serializable
data class Period(
    val index: Int,
    val start: String,
    val end: String,
    val subject: String
) {
    fun startTime(): LocalTime = LocalTime.parse(start)
    fun endTime(): LocalTime = LocalTime.parse(end)
}

@Serializable
data class AgnesConfig(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "agnes-2.0",
    /** 单日调用上限（省钱模式），超过就只用本地转写。 */
    val dailyLimit: Int = 10
)

@Serializable
data class AppConfig(
    val className: String = "七年级 3 班",
    val classId: String = "class-7-3",
    val teacher: String = "",

    /** 服务端地址；留空表示纯本地，不上传。 */
    val serverUrl: String = "",
    val serverKey: String = "",

    val agnes: AgnesConfig = AgnesConfig(),

    /** 模型分发地址（自建 Release 资产，约 100 MB）。 */
    val modelUrl: String =
        "https://github.com/herbrine8403/luminclass-desktop/releases/download/model-zh14-v1/asr-zh14.zip",
    val modelSha256: String = "",

    val autoStart: Boolean = true,
    val silent: Boolean = true,

    /** 截屏：定时抓屏 + 感知哈希去重，避免一节课存几百张几乎一样的图。 */
    val screenshots: Boolean = true,
    val screenshotIntervalSec: Int = 90,
    val screenshotMaxPerLesson: Int = 60,

    /** 是否保留原始音频。8 小时 16 kHz 单声道约 900 MB/天，默认关。 */
    val saveAudio: Boolean = false,

    /** ClassIsland 桥接端口。 */
    val bridgePort: Int = 51823,

    /** 没有桥接时的兜底课表。 */
    val timetable: List<Period> = defaultTimetable()
) {
    companion object {
        private val json = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun defaultTimetable(): List<Period> = listOf(
            Period(1, "08:00", "08:40", "语文"),
            Period(2, "08:50", "09:30", "数学"),
            Period(3, "09:50", "10:30", "英语"),
            Period(4, "10:40", "11:20", "物理"),
            Period(5, "11:30", "12:10", "历史"),
            Period(6, "14:00", "14:40", "地理"),
            Period(7, "14:50", "15:30", "生物"),
            Period(8, "15:40", "16:20", "体育")
        )

        fun load(): AppConfig {
            Paths.ensure()
            val file = Paths.config
            if (!file.isFile) {
                val fresh = AppConfig()
                save(fresh)
                return fresh
            }
            return runCatching { json.decodeFromString<AppConfig>(file.readText()) }
                .getOrElse {
                    Paths.log("config", "配置损坏，已重置: ${it.message}")
                    // 保留坏文件，方便老师回滚或我们排障
                    file.renameTo(java.io.File(file.parentFile, "config.broken.json"))
                    val fresh = AppConfig()
                    save(fresh)
                    fresh
                }
        }

        fun save(config: AppConfig) {
            Paths.writeAtomic(Paths.config, json.encodeToString(config))
        }
    }
}
