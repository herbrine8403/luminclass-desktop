package com.luminclass.desktop.core

import com.luminclass.desktop.config.Period
import com.luminclass.desktop.session.DaySchedule
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * [SchedulePolicy] 的自测。
 *
 * 现场最气人的 bug 往往不是崩溃，而是「什么都没发生」：点开录、闪一下就停，
 * 既没有报错也没有提示。这类问题 CI 里的 GUI 冒烟测不出来（runner 没有麦克风，
 * 自动开录这条分支根本走不到），所以把判断抽成纯函数，在这里逐个分支断言。
 */
object ScheduleTest {

    fun run(): Int {
        val log = File(Paths.data, "schedule.log")
        log.parentFile?.mkdirs()
        val sb = StringBuilder()

        var pass = true
        fun check(name: String, actual: SchedulePolicy.Action, expected: SchedulePolicy.Action) {
            val ok = actual == expected
            if (!ok) pass = false
            sb.appendLine("${if (ok) "[OK]  " else "[FAIL]"} $name")
            sb.appendLine("        期望=$expected")
            if (!ok) sb.appendLine("        实际=$actual")
        }

        fun expect(name: String, actual: Any?, expected: Any?) {
            val ok = actual == expected
            if (!ok) pass = false
            sb.appendLine("${if (ok) "[OK]  " else "[FAIL]"} $name")
            sb.appendLine("        期望=$expected")
            if (!ok) sb.appendLine("        实际=$actual")
        }

        try {
            val physics = Period(4, "10:40", "11:20", "物理")
            val history = Period(5, "11:30", "12:10", "历史")

            // 0.2.3 的原 bug：课表外点「立即开录」，下一轮 tick 直接把它收掉。
            check(
                "课表外 + 手动开录 → 必须继续",
                SchedulePolicy.decide(active = true, manual = true, period = null, currentIndex = 4, sttReady = true),
                SchedulePolicy.Action.Keep
            )

            check(
                "课表外 + 自动开的会话 → 收掉（下课了）",
                SchedulePolicy.decide(active = true, manual = false, period = null, currentIndex = 4, sttReady = true),
                SchedulePolicy.Action.Finish("课表上这节课已结束")
            )

            check(
                "课表上有课 + 空闲 → 自动开录",
                SchedulePolicy.decide(active = false, manual = false, period = physics, currentIndex = -1, sttReady = true),
                SchedulePolicy.Action.Start(4, "物理")
            )

            check(
                "识别器没就绪 → 别开（录出来全是没文字的音频）",
                SchedulePolicy.decide(active = false, manual = false, period = physics, currentIndex = -1, sttReady = false),
                SchedulePolicy.Action.Keep
            )

            check(
                "同一节课 → 不动",
                SchedulePolicy.decide(active = true, manual = false, period = physics, currentIndex = 4, sttReady = true),
                SchedulePolicy.Action.Keep
            )

            check(
                "课表自动开的课，进入下一节 → 收尾并开新课",
                SchedulePolicy.decide(active = true, manual = false, period = history, currentIndex = 4, sttReady = true),
                SchedulePolicy.Action.Switch(5, "历史")
            )

            // 桥接报的节次和手动编的临时节次永远不相等，0.2.4 就在这里把手动录音
            // 秒切成新一节，现场表现和「课表把手动录音收掉」一模一样。
            check(
                "临时课堂录着，ClassIsland 报第 5 节 → 不许打断",
                SchedulePolicy.decide(active = true, manual = true, period = history, currentIndex = 9, sttReady = true),
                SchedulePolicy.Action.Keep
            )

            // 0.2.11 修的「点结束本节，两秒后又自己开起来」
            check(
                "手动结束本节 + 还在同一节 → 不许重开",
                SchedulePolicy.decide(
                    active = false, manual = false, period = physics,
                    currentIndex = -1, sttReady = true, suppressed = true
                ),
                SchedulePolicy.Action.Keep
            )

            check(
                "换到下一节 + 抑制已解除 → 照常开录",
                SchedulePolicy.decide(
                    active = false, manual = false, period = history,
                    currentIndex = -1, sttReady = true, suppressed = false
                ),
                SchedulePolicy.Action.Start(5, "历史")
            )

            // 桥接说下课了，就不能拿 config 里的固定课表把它续上——
            // 之前就是这里让「下课了还在录」。
            check(
                "桥接说没课 + 自动开的会话 → 必须收",
                SchedulePolicy.decide(active = true, manual = false, period = null, currentIndex = 4, sttReady = true),
                SchedulePolicy.Action.Finish("课表上这节课已结束")
            )

            // ---- DaySchedule 的时间边界（下课的那一刻必须算在课内，2 秒后才收）
            val today = LocalDate.now().toString()
            val day = DaySchedule(date = today, lessons = listOf(physics, history))
            fun at(h: Int, m: Int): LocalDateTime = LocalDateTime.of(2026, 12, 2, h, m)

            expect("提前 2 分钟算已开始", day.current(at(10, 38))?.index, 4)
            expect("提前 3 分钟还不算", day.current(at(10, 37)), null)
            expect("下课整点仍算课内", day.current(at(11, 20))?.index, 4)
            expect("下课 1 分钟后已收", day.current(at(11, 21)), null)
            expect("下一节", day.next(at(10, 41))?.index, 5)
            expect("节次标识稳定", day.keyOf(physics), "$today|4|10:40")
            expect("空课表不做任何判定", DaySchedule(date = today).current(at(10, 45)), null)

            // ---- 课表比对：相同就跳过覆盖，不同就必须覆盖
            expect(
                "同一份课表 → 认为相同（跳过写盘）",
                day.sameLessons(DaySchedule(date = today, lessons = listOf(physics, history))),
                true
            )
            expect(
                "换了科目 → 认为不同（必须覆盖）",
                day.sameLessons(DaySchedule(date = today, lessons = listOf(physics.copy(subject = "化学"), history))),
                false
            )
            expect(
                "调了时间 → 认为不同（必须覆盖）",
                day.sameLessons(DaySchedule(date = today, lessons = listOf(physics.copy(start = "10:45"), history))),
                false
            )
            expect(
                "少了一节 → 认为不同（必须覆盖）",
                day.sameLessons(DaySchedule(date = today, lessons = listOf(physics))),
                false
            )
            expect(
                "跨天 → 永远不同",
                day.sameLessons(DaySchedule(date = "2000-01-01", lessons = listOf(physics, history))),
                false
            )

            // ---- 直接模式：完全按 ClassIsland 的通知开关
            check(
                "直接模式 · 上课通知 + 空闲 → 开录",
                DirectPolicy.decide(
                    phase = "lesson", index = 3, active = false, currentIndex = -1,
                    sttReady = true, suppressed = false, sawLesson = false
                ),
                SchedulePolicy.Action.Start(3, "")
            )
            check(
                "直接模式 · 下课通知 + 刚上过课 → 收尾并总结",
                DirectPolicy.decide(
                    phase = "break", index = 3, active = true, currentIndex = 3,
                    sttReady = true, suppressed = false, sawLesson = true
                ),
                SchedulePolicy.Action.Finish("ClassIsland 通知下课")
            )
            // 开机时 ClassIsland 本来就是课间；老师这时手动开的临时课不能被「下课通知」停掉
            check(
                "直接模式 · 课间通知 + 从没上过课 → 不动手动录音",
                DirectPolicy.decide(
                    phase = "break", index = 0, active = true, currentIndex = 9,
                    sttReady = true, suppressed = false, sawLesson = false
                ),
                SchedulePolicy.Action.Keep
            )
            check(
                "直接模式 · 状态读不到 → 绝不停课",
                DirectPolicy.decide(
                    phase = "unknown", index = 0, active = true, currentIndex = 3,
                    sttReady = true, suppressed = false, sawLesson = true
                ),
                SchedulePolicy.Action.Keep
            )
            check(
                "直接模式 · 识别器没就绪 → 先不开",
                DirectPolicy.decide(
                    phase = "lesson", index = 3, active = false, currentIndex = -1,
                    sttReady = false, suppressed = false, sawLesson = false
                ),
                SchedulePolicy.Action.Keep
            )
            check(
                "直接模式 · 上课通知换到下一节 → 收旧开新",
                DirectPolicy.decide(
                    phase = "lesson", index = 4, active = true, currentIndex = 3,
                    sttReady = true, suppressed = false, sawLesson = true
                ),
                SchedulePolicy.Action.Switch(4, "")
            )
            check(
                "直接模式 · 手动结束本节后 → 不重开",
                DirectPolicy.decide(
                    phase = "lesson", index = 3, active = false, currentIndex = -1,
                    sttReady = true, suppressed = true, sawLesson = false
                ),
                SchedulePolicy.Action.Keep
            )

            // 桥接契约：插件用 camelCase 序列化，字段名对不上会静默变成空课表
            val raw = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                .decodeFromString<com.luminclass.desktop.bridge.BridgeSchedule>(
                    """{"date":"2026-12-02","note":"","lessons":[""" +
                        """{"index":1,"subject":"语文","start":"08:00","end":"08:40"},""" +
                        """{"index":2,"subject":"数学","start":"08:50","end":"09:30"}]}"""
                )
            expect("桥接课表 JSON 能解析", raw.lessons.size, 2)
            expect("桥接课表字段名对齐", raw.lessons[1].subject, "数学")

            sb.appendLine("RESULT=${if (pass) "PASS" else "FAIL"}")
            log.writeText(sb.toString())
            println(sb)
            return if (pass) 0 else 2
        } catch (t: Throwable) {
            sb.appendLine("ERROR=${t.message}")
            sb.appendLine("RESULT=FAIL")
            runCatching { log.writeText(sb.toString()) }
            System.err.println(sb)
            return 2
        }
    }
}
