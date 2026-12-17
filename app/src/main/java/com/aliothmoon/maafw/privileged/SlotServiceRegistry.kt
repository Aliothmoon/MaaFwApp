package com.aliothmoon.maafw.privileged

import android.content.Context
import com.aliothmoon.maafw.config.ActiveSlotProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * 虚拟屏 → 特权服务端口的登记处
 *
 * 每块屏一个 [SlotServiceConnection]，各自一个独立进程。这里只管建、取、切、收，
 * 不碰连接细节——连接状态机仍由 [SlotServiceConnection] 自己维护。
 *
 * 对外发出去的是 [SlotServiceHandle] 而不是连接本身：连接收掉之后它自己就废了，
 * 而持有它的运行件、预览、看门狗都还要用它继续跑下一轮。句柄留着，只把里面的连接换掉。
 *
 * 0 号是上游本来就有的那一路（沿用旧进程名与旧配置路径），新增的屏从 1 开始。
 * 不做预置：没有 [port] 调用就没有连接器，也就不会拉起任何进程。
 */
class SlotServiceRegistry(private val context: Context) {

    private val slots = ConcurrentHashMap<Int, SlotServiceHandle>()
    /** 界面「当前在看哪块屏」；与配置层共用同一份真相，只影响 UI 与门面，不影响已连着的其它路 */
    val activeSlot: StateFlow<Int> = ActiveSlotProvider.flow

    /** 懒建：第一次取某块屏的端口时才实例化它（此时只建连接器，不拉起进程） */
    fun port(slot: Int): SlotServiceHandle =
        slots.computeSlot(slot) { SlotServiceHandle(slot) { SlotServiceConnection(slot, context) } }.warmUp()

    fun portOrNull(slot: Int): SlotServiceHandle? = slots[slot]

    fun activePort(): SlotServiceHandle = port(ActiveSlotProvider.current)

    /** 切到某块屏；不在这里连接，连接由「开始任务」触发 */
    fun switchActive(slot: Int) {
        port(slot)
        ActiveSlotProvider.set(slot)
    }

    /**
     * 收掉某块屏：解绑并让连接器清残留进程
     *
     * 句柄不从这里移除：手里攥着它的运行件、预览、看门狗要跨轮次活着，
     * 下一次开始同一个屏号时它们凭句柄再拿一条新连接，不用谁去替换引用
     */
    fun release(slot: Int) {
        val handle = slots[slot] ?: return
        Timber.i("Releasing virtual screen slot=%d", slot)
        handle.releaseConnection()
        if (ActiveSlotProvider.current == slot) {
            ActiveSlotProvider.set(PRIMARY_SLOT)
        }
    }

    /** 还连着的那几块屏；顺序即编号顺序（收掉的、没真正连上的不算） */
    fun knownSlots(): List<Int> = slots.entries.filter { it.value.hasConnection() }.map { it.key }.sorted()

    /** 已连接的屏；界面用来标「运行中」 */
    fun connectedSlots(): List<Int> =
        slots.entries.filter { it.value.serviceOrNull() != null }.map { it.key }.sorted()

    /** Application 退出时统一收尾 */
    fun releaseAll() {
        slots.values.forEach { runCatching { it.releaseConnection() } }
        slots.clear()
    }

    private fun ConcurrentHashMap<Int, SlotServiceHandle>.computeSlot(
        key: Int,
        create: () -> SlotServiceHandle,
    ): SlotServiceHandle {
        this[key]?.let { return it }
        val created = create()
        val existing = putIfAbsent(key, created)
        if (existing != null) {
            runCatching { created.releaseConnection() }
            return existing
        }
        return created
    }
}

/**
 * 全局唯一的登记处持有者
 *
 * [RemoteServiceManager] 需要它做门面委托，连接器初始化又发生在 Koin 启动之前，
 * 所以放在这里给两边共用，避免加载顺序打架
 */
internal object SlotRegistryHolder {
    private val ref = AtomicReference<SlotServiceRegistry>()

    fun ensure(context: Context): SlotServiceRegistry =
        ref.get() ?: synchronized(this) {
            ref.get() ?: SlotServiceRegistry(context.applicationContext).also { ref.set(it) }
        }

    fun getOrNull(): SlotServiceRegistry? = ref.get()

    fun get(): SlotServiceRegistry =
        ref.get() ?: error("SlotServiceRegistry not initialized, call RemoteServiceManager.initializeConnectors first")
}
