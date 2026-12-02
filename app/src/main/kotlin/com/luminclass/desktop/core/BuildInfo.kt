package com.luminclass.desktop.core

/**
 * 构建版本号，唯一来源在此。
 *
 * 为什么要写进代码：现场反馈「问题还在」时，第一件事是确认他装的是哪一版。
 * 以前只能去右键 exe 看属性，来回问一轮；现在 boot.log 第一行、界面右下角、
 * 退出日志里都有。CI 会校验它和 build.gradle.kts / .iss / .rc 一致。
 */
object BuildInfo {
    const val VERSION = "0.2.12"
}
