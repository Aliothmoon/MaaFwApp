package com.aliothmoon.maafw.config

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 当前 UI 正在操作的虚拟屏号
 *
 * 真相只有一份：界面切屏、配置读写、会话启停都从这里取「现在说的是哪块屏」。
 * 0 是上游本来就有的那块主屏。
 *
 * 放在 config 层而不是特权连接层，是因为配置存储与界面都要读它，
 * 而它们不该反向依赖特权服务（那样 Koin 的单例图会成环）。
 */
object ActiveSlotProvider {

    private val _slot = MutableStateFlow(0)

    val flow: StateFlow<Int> = _slot.asStateFlow()

    val current: Int get() = _slot.value

    fun set(slot: Int) {
        if (_slot.value != slot) _slot.value = slot
    }
}
