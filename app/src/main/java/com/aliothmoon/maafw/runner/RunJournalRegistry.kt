package com.aliothmoon.maafw.runner

import java.util.concurrent.ConcurrentHashMap

/**
 * 虚拟屏号 → 这一路的运行日志记录器
 *
 * 前台保活服务要在一块屏的**自己的**记录器里取状态句：多开时各屏各有一份记录器，
 * 服务原先读的是进程级那一份（0 号），于是五号屏在跑、通知里写的却是 0 号屏的日志。
 *
 * 只有进程内引用，没有落盘：进程死了记录器也跟着没了
 */
object RunJournalRegistry {

    private val journals = ConcurrentHashMap<Int, RunLogRecorder>()

    fun register(slot: Int, recorder: RunLogRecorder) {
        journals[slot] = recorder
    }

    fun forSlot(slot: Int?): RunLogRecorder? = slot?.let { journals[it] }
}
