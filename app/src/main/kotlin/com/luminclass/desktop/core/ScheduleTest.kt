package com.luminclass.desktop.core

import com.luminclass.desktop.config.Period
import java.io.File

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
