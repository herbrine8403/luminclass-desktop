package com.luminclass.desktop.session

import com.luminclass.desktop.config.AppConfig
import com.luminclass.desktop.config.Period
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * 上课节次的判定。
 *
 * 优先用 ClassIsland 的真实课表；桥接不可用时退回配置里的固定课表。
 * 两边都没有（比如临时调课）就退化为「跟随系统桌面活动」——不做，
 * 宁可少录，也不要录出一堆没有归属的音频。
 */
object LessonClock {

    /** 提前 2 分钟开始录，别等上课铃响了才开麦。 */
    private const val LEAD_MINUTES = 2L

    fun current(config: AppConfig, now: LocalDateTime = LocalDateTime.now()): Period? =
        config.timetable.firstOrNull { p ->
            val start = now.toLocalDate().atTime(p.startTime()).minusMinutes(LEAD_MINUTES)
            val end = now.toLocalDate().atTime(p.endTime())
            !now.isBefore(start) && !now.isAfter(end)
        }

    fun next(config: AppConfig, now: LocalDateTime = LocalDateTime.now()): Period? =
        config.timetable.filter { it.startTime() > now.toLocalTime() }.minByOrNull { it.startTime() }

    fun lessonId(date: LocalDate, index: Int, subject: String): String =
        "$date-${index.toString().padStart(2, '0')}-${subject}"
}
