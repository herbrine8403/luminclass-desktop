package com.luminclass.desktop.session

import com.luminclass.desktop.config.Period
import com.luminclass.desktop.core.Paths
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

@Serializable
enum class ScheduleSource {
    /** 还没拿到任何课表。 */
    NONE,

    /** 来自 ClassIsland 的真实课表（/v1/schedule）。 */
    CLASSISLAND,

    /** 桥接连上了但课表读不到，只能跟着 phase 判断上下课。 */
    PHASE,

    /** 直接模式：ClassIsland 通知一节，就录一节，本地没有课表。 */
    DIRECT,

    /** 没有 ClassIsland，用 config.json 里的固定课表。 */
    CONFIG
}

/**
 * 今天这一天的课表。
 *
 * 为什么要单独一个类型：课表不是「配置」，是「今天的事实」。早上 7 点拉一次，
 * 一整天按它开关录音；跨天、调课、ClassIsland 重启都不能把它弄丢或弄错。
 * 落盘按天存（`schedule-<日期>.json`），开机自启时 ClassIsland 可能还没起来，
 * 先读缓存就能立刻按正确课表走，而不是掉进固定课表里录错节次。
 *
 * @param lessons 按 start 升序；节次 index 与 ClassIsland 的节次一致
 */
@Serializable
data class DaySchedule(
    val date: String = "",
    val source: ScheduleSource = ScheduleSource.NONE,
    val lessons: List<Period> = emptyList(),
    /** 拉取时刻，排障用。 */
    val fetchedAt: String = "",
    /** 拉取失败原因，只在 PHASE/NONE 时可能有值。 */
    val note: String = ""
) {
    fun validOn(day: LocalDate): Boolean = date == day.toString() && lessons.isNotEmpty()

    /**
     * 和另一份课表是不是「同一份」。
     *
     * 只比真正影响录制的三样：节次、科目、起止时间。序号和拉取时刻不参与比较——
     * 每次拉取都会换个 fetchedAt，比进去就永远「不相同」，等于每 5 分钟都白写一次盘。
     * 也不能只看数量：调过课的两份课表长度一样、内容不同，恰恰是最该覆盖的情况。
     */
    fun sameLessons(other: DaySchedule): Boolean {
        if (date != other.date) return false
        if (lessons.size != other.lessons.size) return false
        return lessons.zip(other.lessons).all { (a, b) ->
            a.index == b.index && a.subject == b.subject && a.start == b.start && a.end == b.end
        }
    }

    /**
     * 此刻正在上的那一节。
     *
     * 提前 [leadMinutes] 分钟算「已开始」：老师通常提前两分钟进教室开机，
     * 等铃响才开麦就漏掉开场那句「把书翻到第 42 页」。
     */
    fun current(now: LocalDateTime, leadMinutes: Long = LEAD_MINUTES): Period? =
        lessons.firstOrNull { p ->
            val start = now.toLocalDate().atTime(p.startTime()).minusMinutes(leadMinutes)
            val end = now.toLocalDate().atTime(p.endTime())
            !now.isBefore(start) && !now.isAfter(end)
        }

    /** 下一节；今天已经上完返回 null。 */
    fun next(now: LocalDateTime): Period? =
        lessons.filter { it.startTime() > now.toLocalTime() }.minByOrNull { it.startTime() }

    /** 这一节的稳定标识：用来记住「老师已经手动结束过这一节」。 */
    fun keyOf(period: Period): String = "$date|${period.index}|${period.start}"

    fun describe(): String = when {
        lessons.isEmpty() -> "今日课表未获取"
        else -> "今日 ${lessons.size} 节：" +
            lessons.joinToString("，") { "${it.index}.${it.subject} ${it.start}–${it.end}" }
    }

    companion object {
        const val LEAD_MINUTES = 2L
    }
}

/**
 * 按天缓存课表。
 *
 * 只保留最近 7 天，剩下的删掉——教室机器磁盘小，而且没人会去翻上周的课表。
 */
object DayScheduleStore {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun fileOf(date: LocalDate): File = File(Paths.data, "schedule-$date.json")

    fun load(date: LocalDate = LocalDate.now()): DaySchedule? {
        val f = fileOf(date)
        if (!f.isFile) return null
        return runCatching { json.decodeFromString<DaySchedule>(f.readText()) }
            .getOrNull()
            ?.takeIf { it.validOn(date) }
    }

    fun save(schedule: DaySchedule) {
        if (schedule.date.isBlank() || schedule.lessons.isEmpty()) return
        runCatching {
            Paths.writeAtomic(fileOf(LocalDate.parse(schedule.date)), json.encodeToString(schedule))
        }.onFailure { Paths.log("schedule", "课表缓存写入失败: ${it.message}") }
        prune()
    }

    /** 清掉 7 天前的缓存；顺手清掉更早日期的临时文件。 */
    fun prune() {
        val cutoff = LocalDate.now().minusDays(7)
        runCatching {
            Paths.data.listFiles { f -> f.name.startsWith("schedule-") && f.name.endsWith(".json") }
                ?.forEach { f ->
                    val d = runCatching { LocalDate.parse(f.name.removePrefix("schedule-").removeSuffix(".json")) }
                        .getOrNull()
                    if (d != null && d.isBefore(cutoff)) f.delete()
                }
        }
    }
}
