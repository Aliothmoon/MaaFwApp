package com.aliothmoon.maafw.runner

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * 哪几块虚拟屏正在跑
 *
 * 前台保活服务与屏保原先只看「当前那一路」的 RunnerPort：多开时后台屏跑着它也不认，
 * 第一块屏跑完就把通知撤了，剩下几块裸奔。每路的 RunnerPort 在这里登记自己，
 * 服务改看「最小编号那块还在跑的」，全部结束才收。
 *
 * 只有进程内状态，没有落盘：进程一死这些运行态本来也就没了
 */
object RunBusyRegistry {

    /**
     * 进程级那套运行件的键
     *
     * 它绑的是「当前屏」，不是 0 号屏自己；固定占 0 会与 session(0) 抢同一个键
     */
    const val PROCESS_LEVEL_BUSY_KEY: Int = -1

    private val states = MutableStateFlow<Map<Int, RunnerState>>(emptyMap())

    val allStates: StateFlow<Map<Int, RunnerState>> = states.asStateFlow()

    fun update(slot: Int, state: RunnerState) {
        states.update { it + (slot to state) }
    }

    fun clear(slot: Int) {
        states.update { it - slot }
    }

    /** 正在跑里编号最小的那一路；都没有在跑时返回 null */
    fun activeBusy(): RunnerState? = states.value
        .filterValues { it.phase.isBusy }
        .minByOrNull { it.key }
        ?.value
}
