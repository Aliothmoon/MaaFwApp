package com.aliothmoon.maafw.config

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map

/**
 * 所有虚拟屏上存在的运行配置 id
 *
 * 配置跟屏走：播种到子屏时那份配置换成了新 id，同一条规则绑的 id 只存在建它的那块屏上。
 * 所以「这份配置还在不在」必须横着看所有屏——只看当前屏，切一块屏就会把仍在的配置读成已删除。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SlotConfigurationIds(
    private val slotListStore: SlotListStore,
    private val configurationStore: MultiSlotUserConfigurationStore,
) {

    val present: Flow<Set<String>> = slotListStore.slots
        .flatMapLatest { slots ->
            combine(
                slots.map { slot ->
                    configurationStore.dataForSlot(slot).map { config ->
                        config.configurations.mapTo(HashSet()) { it.id.value }
                    }
                },
            ) { sets -> sets.fold(HashSet<String>()) { acc, one -> acc.apply { addAll(one) } } }
        }
        .distinctUntilChanged()
}
