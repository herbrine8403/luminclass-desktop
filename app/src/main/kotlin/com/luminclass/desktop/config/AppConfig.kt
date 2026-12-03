package com.luminclass.desktop.config

import com.luminclass.desktop.core.Paths
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.LocalTime

/**
 * 和 ClassIsland 的两种对接方式。
 *
 * 之前只有一种「混着来」的实现：既拉课表、又看 phase，两边都不完整时互相拆台，
 * 于是出现了「已连接 / 未读到课表」「课上显示课间」这种自相矛盾的界面。
 * 现在明确分开，各走各的路，各自都能独立解释清楚。
 */
@Serializable
enum class BridgeMode {
    /**
     * 间接模式（默认）。
     *
     * 每 5 分钟向 ClassIsland 要一份今天的课表和时间表，存到本地，按它定时开关录音。
     * 只借 ClassIsland 的「课表数据」，不依赖它实时的状态判断——课表是死的，
     * 比 phase 稳，也不会被「读不到科目名」这类反射问题带偏。
     * 这也补上了 LuminClass 自己不能编辑课表的短板。
     */
    INDIRECT,

    /**
     * 直接模式。
     *
     * 完全听 ClassIsland 的：插件说上课，就开始录并告知第几节、什么课；
     * 插件说下课，就结束并总结。本地不存课表、不做时间推算。
     * 适合课表结构特别复杂、或学校已经在 ClassIsland 里把课表维护得很准的场景。
     */
    DIRECT
}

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

    /**
     * 识别模型分发地址（自建 Release 资产）。
     *
     * 换过一代：原来那个中文 14M 小模型，课堂这种要读得懂的话确实不够用，
     * 「八点三十分」能认成「而三十」。现在是 X-ASR 中英双语带标点流式模型
     * （480 ms 切片，int8 约 134 MB），同一批朗读录音上错误率差一倍以上。
     */
    val modelUrl: String =
        "https://github.com/herbrine8403/luminclass-desktop/releases/download/model-xasr-v1/asr-xasr.zip",
    /**
     * 下载后校验。
     *
     * 留空是有意的：这个 zip 由 CI 重新打包，每次的字节流不完全一致，
     * 写死哈希只会在下一次重新打包后全部失效。篡改/截断的防线放在两处——
     * 下载阶段的 Content-Length 比对，以及解压后的模型结构检查。
     */
    val modelSha256: String = "",

    val autoStart: Boolean = true,
    val silent: Boolean = true,

    /** 截屏：定时抓屏 + 感知哈希去重，避免一节课存几百张几乎一样的图。 */
    val screenshots: Boolean = true,
    val screenshotIntervalSec: Int = 90,
    val screenshotMaxPerLesson: Int = 60,

    /** 是否保留原始音频。8 小时 16 kHz 单声道约 900 MB/天，默认关。 */
    val saveAudio: Boolean = false,

    /**
     * 指定录音设备（AudioSystem 混音器全名）。空 = 自动挑选。
     *
     * 教室机的坑：插了 USB 领夹麦，系统里同时存在板载阵列麦和 USB 麦，
     * 自动挑只看名字和采样率，选中哪个全看枚举顺序。选错了照样「有声音」，
     * 但录的是讲台背面的风扇声或隔壁班。所以要能钉死一个。
     */
    val audioDevice: String = "",

    /** ClassIsland 桥接端口。 */
    val bridgePort: Int = 51823,

    /**
     * 与 ClassIsland 的对接方式。
     *
     * 默认间接模式：绝大多数教室的场景是「ClassIsland 排课、LuminClass 跟着录」，
     * 让 LC 每 5 分钟抄一份课表本地存着，既不怕 ClassIsland 中途退出，
     * 也不受插件读实时状态是否准确的影响。
     */
    val bridgeMode: BridgeMode = BridgeMode.INDIRECT,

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
