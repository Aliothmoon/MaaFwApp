package com.aliothmoon.maafw.privileged

import android.content.Context
import com.aliothmoon.maafw.MaaDispatchers
import com.aliothmoon.maafw.RemoteService
import com.aliothmoon.maafw.domain.RemoteBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds

/**
 * binder 阻塞取消不掉：超时只是不再等，交给 [onStuck] 善后
 * 判卡在 [scope] 里进行，调用方中途取消也照样善后，此时结果交给 [onAbandoned]
 */
internal suspend fun <R, E : Throwable> awaitOrAbandon(
    scope: CoroutineScope,
    timeoutMs: Long,
    block: () -> R,
    onAbandoned: (E) -> Unit,
    onStuck: suspend () -> E,
): R {
    val pending = scope.async { block() }
    val verdict = scope.async {
        if (withTimeoutOrNull(timeoutMs.milliseconds) { pending.join() } == null) onStuck() else null
    }
    val stuck = try {
        verdict.await()
    } catch (e: CancellationException) {
        scope.launch { runCatching { verdict.await()?.let(onAbandoned) } }
        throw e
    }
    if (stuck != null) throw stuck
    return pending.await()
}

/**
 * 特权服务门面
 *
 * 对外 API 与上游单实例版完全一致（[bind] / [useService] / [connect] / [getInstance] …），
 * 只是不再自己握 binder：状态与连接都交给「当前虚拟屏」的 [SlotServiceConnection]。
 *
 * 这么改的好处是上游所有调用点一行不用动——什么都不开时，门面就是 0 号那一路，
 * 行为与改造前逐条相同；要开多路时，调用方用 [portFor] 拿指定屏的端口，
 * 各路互不影响。
 */
object RemoteServiceManager : PrivilegedServicePort {

    sealed class ServiceState {
        data object Disconnected : ServiceState()
        data object Connecting : ServiceState()
        data object Died : ServiceState()
        data class Connected(val service: RemoteService) : ServiceState()
        data class Error(val exception: Throwable) : ServiceState()
    }

    /** 虚拟屏登记处；[initializeConnectors] 之后才可用 */
    val slots: SlotServiceRegistry get() = SlotRegistryHolder.get()

    override val activeSlot: StateFlow<Int> get() = slots.activeSlot

    override val serviceState: StateFlow<PrivilegedServiceState> get() = active().serviceState

    override val currentBackend: RemoteBackend? get() = active().currentBackend

    fun initialize(
        context: Context,
        backendProvider: () -> RemoteBackend,
    ) {
        ServiceBootLogger.init()
        ShizukuManager.initSui(context.packageName)
        RemoteAccessCoordinator.initialize(backendProvider)
        SlotRegistryHolder.ensure(context)
    }

    /** 连接器随每路端口自建，这里只保证登记处先于任何 bind 存在，并初始化共用的 logcat 服务 */
    fun initializeConnectors(context: Context) {
        SlotRegistryHolder.ensure(context)
        LogcatServiceManager.initialize(context)
    }

    private fun active(): PrivilegedServicePort = slots.activePort()

    /**
     * 指定虚拟屏的端口；第一次取会实例化该路的连接器，但不会拉起进程
     *
     * 发出去的是稳定句柄，不是这一次连接：收屏之后持有它的人再调用会拿到新连接
     * （详见 [SlotServiceHandle]）
     */
    fun portFor(slot: Int): SlotServiceHandle = slots.port(slot)

    /** 已经建过的那一路；没有就返回 null，不会顺手造连接器 */
    fun portOrNull(slot: Int): SlotServiceHandle? = slots.portOrNull(slot)

    /** 切换「当前虚拟屏」；只影响门面与界面，已连着的其它路不受影响 */
    fun switchActive(slot: Int) = slots.switchActive(slot)

    fun knownSlots(): List<Int> = slots.knownSlots()

    /** 收掉某块屏（解绑 + 清残留进程） */
    fun releaseSlot(slot: Int) = slots.release(slot)

    override fun bind() {
        active().bind()
    }

    override fun unbind() {
        active().unbind()
    }

    override fun serviceOrNull(): RemoteService? = active().serviceOrNull()

    override suspend fun <R> useService(action: suspend (RemoteService) -> R): R = active().useService(action)

    override suspend fun connect(): ServiceConnectResult = active().connect()

    override suspend fun <R> callOrRestart(
        service: RemoteService,
        call: String,
        timeoutMs: Long,
        block: (RemoteService) -> R,
    ): R = active().callOrRestart(service, call, timeoutMs, block)

    suspend fun getInstance(timeoutMs: Long? = null): RemoteService = slots.activePort().getInstance(timeoutMs)

    /** 当前已连接的后端；未连接返回 null */
    fun connectedBackendOrNull(): RemoteBackend? = slots.activePort().connectedBackendOrNull()
}

/** 只在未授权时有意义：没在跑也就谈不上授权，两者分开报 */
internal fun RemoteAccessState.failureOf(backend: RemoteBackend): RemoteAccessFailure =
    if (isAvailable(backend)) RemoteAccessFailure.NOT_GRANTED else RemoteAccessFailure.UNAVAILABLE

internal fun RemoteServiceManager.ServiceState.toPrivilegedServiceState() = when (this) {
    is RemoteServiceManager.ServiceState.Connected -> PrivilegedServiceState.Connected
    RemoteServiceManager.ServiceState.Connecting -> PrivilegedServiceState.Connecting
    RemoteServiceManager.ServiceState.Died -> PrivilegedServiceState.Died
    RemoteServiceManager.ServiceState.Disconnected -> PrivilegedServiceState.Disconnected
    is RemoteServiceManager.ServiceState.Error -> PrivilegedServiceState.Error
}
