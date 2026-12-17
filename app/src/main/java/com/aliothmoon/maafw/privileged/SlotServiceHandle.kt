package com.aliothmoon.maafw.privileged

import com.aliothmoon.maafw.MaaDispatchers
import com.aliothmoon.maafw.RemoteService
import com.aliothmoon.maafw.domain.RemoteBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn

/**
 * 一块虚拟屏的**稳定**端口
 *
 * [SlotServiceConnection] 是「这一次连接」：收掉之后它自己就废了（解绑、判卡协程停、
 * 连接态流冻在最后一个值）。但手里攥着它的东西活得比它久——运行件、预览、看门狗轮询
 * 都是建一次用很久。跑完一轮自动收屏、关闭目标应用、设置页删屏都会收掉连接，
 * 下一次再开始同一个屏号时，那些持有者拿到的仍是那个死掉的连接，于是再也连不上。
 *
 * 所以外面只碰这个句柄：它自己不会废，内部连接被收就置空，下一次调用现造一个。
 * 连接态与帧率这类订阅也随之换源，不会停在旧连接的最后一次读数。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SlotServiceHandle(
    val slot: Int,
    private val createConnection: () -> SlotServiceConnection,
) : PrivilegedServicePort {

    private val current = MutableStateFlow<SlotServiceConnection?>(null)

    private val scope = CoroutineScope(MaaDispatchers.Default + SupervisorJob())

    /** 本类只服务一块屏，自己就是「当前路」 */
    override val activeSlot: StateFlow<Int> = MutableStateFlow(slot).asStateFlow()

    /** 内部连接一换就重新订阅：旧连接的流是死的，跟着它等于把界面钉在上一轮的读数上 */
    override val serviceState: StateFlow<PrivilegedServiceState> = current
        .flatMapLatest { it?.serviceState ?: flowOf(PrivilegedServiceState.Disconnected) }
        .stateIn(scope, SharingStarted.Eagerly, PrivilegedServiceState.Disconnected)

    /** 现用的连接；没有就按需造一个（造的是连接器，不拉起进程） */
    fun connection(): SlotServiceConnection {
        current.value?.let { return it }
        return synchronized(this) {
            current.value ?: createConnection().also {
                warmed = true
                current.value = it
            }
        }
    }

    /** 这次预热过没有；收掉之后不再自动重建，见 [warmUp] */
    private var warmed = false

    /**
     * 只为让连接器先就位（界面马上要渲染这块屏）
     *
     * 只认「从没建过」这一次：收屏之后持有者再经门面读一眼服务态，不能又偷偷把连接造回来
     * ——要真用（开跑、贴面）就得走 [connection]，那里才现造
     */
    fun warmUp(): SlotServiceHandle {
        if (!warmed) {
            synchronized(this) {
                if (!warmed) {
                    warmed = true
                    current.value = createConnection()
                }
            }
        }
        return this
    }

    /** 这条连接还在不在；收掉之后为 false */
    fun hasConnection(): Boolean = current.value != null

    /** 收掉这一次连接；句柄本身留着，持有它的调用方下次调用会拿到新造的那一个 */
    fun releaseConnection() {
        val released = synchronized(this) {
            current.value.also { current.value = null }
        }
        released?.release()
    }

    override fun bind() = connection().bind()

    override fun unbind() {
        current.value?.unbind()
    }

    override val currentBackend: RemoteBackend? get() = current.value?.currentBackend

    override fun serviceOrNull(): RemoteService? = current.value?.serviceOrNull()

    override suspend fun <R> useService(action: suspend (RemoteService) -> R): R = connection().useService(action)

    override suspend fun connect(): ServiceConnectResult = connection().connect()

    override suspend fun <R> callOrRestart(
        service: RemoteService,
        call: String,
        timeoutMs: Long,
        block: (RemoteService) -> R,
    ): R = connection().callOrRestart(service, call, timeoutMs, block)

    suspend fun getInstance(timeoutMs: Long? = null): RemoteService = connection().getInstance(timeoutMs)

    fun connectedBackendOrNull(): RemoteBackend? = connection().connectedBackendOrNull()
}
