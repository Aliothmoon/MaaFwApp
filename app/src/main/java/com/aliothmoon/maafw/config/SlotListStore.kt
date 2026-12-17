package com.aliothmoon.maafw.config

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * 用户建过哪些虚拟屏
 *
 * 只记「最大编号」，编号恒为 0..max 连续——删除最大的那块时 max 回落，
 * 序号自然补齐，不留空洞（与上游 0 号主屏是同一条假设：0 永远在）。
 *
 * 不记运行状态：连没连上、跑没跑任务是运行时的事，进程重启就该归零；
 * 但建过几块屏要留下，否则重启后屏全没了、里面的配置还占着文件。
 */
class SlotListStore(context: Context) {

    private val store: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        produceFile = { context.preferencesDataStoreFile("virtual_screens") },
    )

    private val key = intPreferencesKey("max_slot")

    private val _maxSlot = MutableStateFlow<Int?>(null)

    /**
     * 建到第几号屏的内存镜像；还没读过时为 null
     *
     * 前台保活服务要在同步路径上判「有没有屏」——它等不到 DataStore 的首次发射，
     * 所以这里留一份随读写同步更新的值
     */
    val maxSlot: StateFlow<Int?> = _maxSlot.asStateFlow()

    /** 升序，第一项恒为 0 */
    val slots: Flow<List<Int>> = store.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val max = prefs[key] ?: 0
            _maxSlot.value = max
            (0..max).toList()
        }
        .distinctUntilChanged()

    /** 新建一块：max 抬到 [slot]（重复调用不降） */
    suspend fun ensureSlot(slot: Int) {
        if (slot <= 0) return
        store.edit { prefs -> prefs[key] = maxOf(prefs[key] ?: 0, slot) }
        _maxSlot.value = maxOf(_maxSlot.value ?: 0, slot)
    }

    /** 删掉最大那块：max 回落到 [slot] - 1 */
    suspend fun dropSlot(slot: Int) {
        if (slot <= 0) return
        store.edit { prefs ->
            val max = prefs[key] ?: 0
            if (max >= slot) prefs[key] = slot - 1
        }
        val now = _maxSlot.value ?: return
        if (now >= slot) _maxSlot.value = slot - 1
    }
}
