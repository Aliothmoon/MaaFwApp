package com.aliothmoon.maafw.config

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import com.aliothmoon.maafw.domain.RunConfigurationId
import com.aliothmoon.maafw.domain.UserConfiguration
import com.aliothmoon.maafw.domain.duplicate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** 主虚拟屏：沿用 App 原有的那一份配置，也是其它虚拟屏播种的来源 */
private const val PRIMARY_SLOT = 0

/**
 * 每块虚拟屏各记一套运行配置
 *
 * 0 号仍旧读写原来的 `user_configuration.json`——用户既有那份配置原样留在它身上，不迁移；
 * 其余虚拟屏各占一个 `user_configuration_<slot>.json`。
 *
 * 某块屏第一次被访问时，以 0 号**当时**的配置为起点复制一份（配置组与任务换新身份、
 * 名称与选项原样保留），此后互不影响：切到屏 2 看到的是屏 1 的副本，在屏 2 改包名只落在屏 2。
 *
 * 主题这类外观项只认 0 号——切块屏让界面忽明忽暗不是用户要的。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MultiSlotUserConfigurationStore(
    private val context: Context,
    /** 0 号的存储：注入 App 本来那一个，同文件开两个 DataStore 会被框架拒绝 */
    private val primary: DataStore<UserConfiguration>,
    private val activeSlot: () -> Int = { ActiveSlotProvider.current },
    activeSlotFlow: Flow<Int> = ActiveSlotProvider.flow,
) : UserConfigurationStore {

    private val stores = ConcurrentHashMap<Int, DataStore<UserConfiguration>>()

    private fun fileOf(slot: Int) = context.dataStoreFile("user_configuration_$slot.json")

    private fun store(slot: Int): DataStore<UserConfiguration> =
        if (slot == PRIMARY_SLOT) {
            primary
        } else {
            stores.computeIfAbsent(slot) {
                DataStoreFactory.create(
                    serializer = UserConfigurationSerializer,
                    corruptionHandler = ReplaceFileCorruptionHandler { UserConfiguration() },
                    produceFile = { fileOf(slot) },
                )
            }
        }

    /**
     * 取某一路的存储，必要时先播种
     *
     * 判「有没有配过」看文件在不在而不是看字段：`DataStoreFactory.create` 是惰性的，
     * 这里查文件时它还没被读写过，所以判断落在第一次读之前。
     */
    private suspend fun seeded(slot: Int): DataStore<UserConfiguration> {
        val target = store(slot)
        if (slot != PRIMARY_SLOT && !fileOf(slot).exists()) {
            val seed = store(PRIMARY_SLOT).data.first()
            target.updateData { reseedForSlot(seed) }
        }
        return target
    }

    /**
     * 播种到子虚拟屏：配置组与任务全部换新身份，名称与选项原样保留
     *
     * 直接拷会让子屏与 0 号共用同一批 id——界面分不清哪一路是哪一路，
     * 也容易被误当成「0 号的任务被复制过来」。
     */
    private fun reseedForSlot(seed: UserConfiguration): UserConfiguration {
        val configs = seed.configurations.map {
            it.duplicate(RunConfigurationId(UUID.randomUUID().toString()), it.name)
        }
        val activeIdx = seed.configurations.indexOfFirst { it.id == seed.activeConfigurationId }
        return seed.copy(
            configurations = configs,
            activeConfigurationId = if (activeIdx >= 0) configs[activeIdx].id else seed.activeConfigurationId,
        )
    }

    override val data: Flow<UserConfiguration> = activeSlotFlow
        .flatMapLatest { slot -> dataFor(slot) }
        .distinctUntilChanged()

    fun dataForSlot(slot: Int): Flow<UserConfiguration> = dataFor(slot)

    private fun dataFor(slot: Int): Flow<UserConfiguration> = flow {
        val target = seeded(slot)
        if (slot == PRIMARY_SLOT) {
            emitAll(target.data)
        } else {
            emitAll(
                combine(store(PRIMARY_SLOT).data, target.data) { global, mine ->
                    mine.copy(
                        themeMode = global.themeMode,
                        welcomeFingerprint = global.welcomeFingerprint,
                        initialized = global.initialized,
                    )
                },
            )
        }
    }

    override suspend fun update(transform: (UserConfiguration) -> UserConfiguration): UserConfiguration =
        updateSlot(activeSlot(), transform)

    /** 指定某块屏写配置；并行跑任务时不依赖「当前活动屏」 */
    suspend fun updateSlot(
        slot: Int,
        transform: (UserConfiguration) -> UserConfiguration,
    ): UserConfiguration {
        if (slot == PRIMARY_SLOT) return store(slot).updateData(transform)

        val target = seeded(slot)
        val global = store(PRIMARY_SLOT).data.first()
        val current = target.data.first().copy(
            themeMode = global.themeMode,
            welcomeFingerprint = global.welcomeFingerprint,
            initialized = global.initialized,
        )
        val next = transform(current)
        // 外观项只在 0 号上改；子屏存自己的运行配置，这几个字段跟随 0 号
        if (next.themeMode != global.themeMode) {
            store(PRIMARY_SLOT).updateData { it.copy(themeMode = next.themeMode) }
        }
        return target.updateData {
            next.copy(
                themeMode = it.themeMode,
                welcomeFingerprint = it.welcomeFingerprint,
                initialized = it.initialized,
            )
        }
    }

    /**
     * 把某一路恢复成「刚建出来」的样子（虚拟屏被删除时调用）
     *
     * 重播种而不是删文件：DataStore 可能还被别的协程握着，动文件容易撞上
     * 「文件没了但句柄还在」的怪状态；写一次与 0 号当前内容相同的值，效果一样干净。
     */
    suspend fun forgetSlot(slot: Int) {
        if (slot == PRIMARY_SLOT) return
        val target = stores[slot]
        if (target == null) {
            // 这份从没被打开过：没有句柄握着文件，直接删才是「清干净」。
            // 留着的话同号屏再建出来会读回上一块屏的配置（播种只看文件在不在）
            runCatching { fileOf(slot).delete() }
            return
        }
        val seed = store(PRIMARY_SLOT).data.first()
        target.updateData { reseedForSlot(seed) }
    }
}
