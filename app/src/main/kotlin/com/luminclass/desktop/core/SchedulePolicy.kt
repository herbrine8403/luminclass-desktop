package com.luminclass.desktop.core

import com.luminclass.desktop.config.Period

/**
 * 主循环每 2 秒问一次「现在该开录、该收、该换节，还是继续」。
 *
 * 为什么单独抽出来：这段判断以前直接写在 [Engine.tick] 里，只能靠真机 + 麦克风
 * 才能触发。0.2.3 的「点立即开录，三秒后自己停」就是这里漏了「手动开录」这一态——
 * 课表上没有课，下一轮 tick 立刻把会话收掉。抽成纯函数后 `--schedule-test`
 * 能在没有声卡、没有桌面的 CI 里把所有分支跑一遍。
 */
internal object SchedulePolicy {

    sealed interface Action {
        data object Keep : Action
        data class Start(val index: Int, val subject: String) : Action
        data class Finish(val reason: String) : Action
        data class Switch(val index: Int, val subject: String) : Action
    }

    /**
     * @param active 当前是否有会话在跑
     * @param manual 这个会话是不是「立即开录」开的（老师自己点的，课表管不着）
     * @param period 课表/ClassIsland 此刻认定的课，课表外为 null
     * @param currentIndex 正在录的节次
     * @param sttReady 识别器是否就绪（没就绪就别开，否则会录出一堆没有文字的音频）
     * @param suppressed 这一节老师已经手动结束过，本节内不再自动开
     */
    fun decide(
        active: Boolean,
        manual: Boolean,
        period: Period?,
        currentIndex: Int,
        sttReady: Boolean,
        suppressed: Boolean = false
    ): Action = when {
        // 课表上有课，但还没开录 → 自动开。
        // suppressed 只挡「同一节」：换到下一节时 Engine 会清掉它。
        !active && period != null && sttReady && !suppressed ->
            Action.Start(period.index, period.subject)

        // 课表上这节课没了：自动开的收掉，手动开的不动。
        // 桥接在线时 period 只来自 ClassIsland（课表或 phase），绝不回退固定课表——
        // 0.2.11 之前这里会拿默认 8 节课兜底，ClassIsland 说下课了、默认课表
        // 却认为还在上课，于是「下课了还在录」，甚至 Switch 成下一节。
        active && !manual && period == null ->
            Action.Finish("课表上这节课已结束")

        // 换节次：只有课表自己开的课才换。手动开的课编号是临时编的（第 9 节之类），
        // 拿它跟课表节次比大小必然不相等——0.2.4 就是在这儿把手动录音秒切成新一节，
        // 现场看起来仍然像"点完就停"。手动录的课只由老师点结束。
        active && !manual && period != null && period.index != currentIndex ->
            Action.Switch(period.index, period.subject)

        else -> Action.Keep
    }
}
