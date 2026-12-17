package com.aliothmoon.maafw.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 任务队列里的「特殊任务」：不投递 PI，不跑 pipeline，只占一条让队列停在这儿等
 *
 * 对应梦手盒子「特殊任务」面板里的倒计时与定时等待：能插在任意位置、能上下移、能删。
 * 存在 [ConfiguredTask.special] 上，taskName 只是占位，项目里没有同名任务
 */
@Serializable
sealed interface TaskSpecialStep {

    /** 从这一条开始往后数 [seconds] 秒；取值范围与盒子一致：1~86400（24 小时） */
    @Serializable
    @SerialName("countdown")
    data class Countdown(val seconds: Int) : TaskSpecialStep

    /** 等到当天 [minuteOfDay]（0 点起算的分钟数）；当天已经过了就等到次日同一时刻 */
    @Serializable
    @SerialName("wait_until")
    data class WaitUntil(val minuteOfDay: Int) : TaskSpecialStep
}

/** 特殊任务在 [ConfiguredTask.taskName] 上的占位名；配置里没有对应定义，解析时走 [ConfiguredTask.special] 分支 */
const val SPECIAL_TASK_NAME = "#special"

/** 日志与回调用的语言无关写法：倒计时给时长，定时等待给时刻 */
fun TaskSpecialStep.plainLabel(): String = when (this) {
    is TaskSpecialStep.Countdown -> "%d:%02d".format(seconds / 60, seconds % 60)
    is TaskSpecialStep.WaitUntil -> "%02d:%02d".format(minuteOfDay / 60, minuteOfDay % 60)
}
