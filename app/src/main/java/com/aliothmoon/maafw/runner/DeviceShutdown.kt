package com.aliothmoon.maafw.runner

import com.aliothmoon.maafw.domain.RunMode
import com.aliothmoon.maafw.domain.ShutdownOnTaskEnd
import com.aliothmoon.maafw.notification.ShutdownNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * 后台模式任务自动结束后倒计时关机
 *
 * 倒计时内点了取消、开了新一轮或有排队的定时任务即作罢；手动停止不关机但仍消耗 ONCE。
 * 发起关机前等待外发推送冲刷并占用 [RunLauncher] 投递闸门，失败或宽限期满仍未关机时发通知并放锁
 */
class DeviceShutdown(
    private val acquireWakeLock: (Long) -> (() -> Unit),
    private val runnerState: StateFlow<RunnerState>,
    private val hasWaitersFlow: StateFlow<Boolean>,
    private val withShutdownGuard: suspend (suspend () -> Boolean) -> Boolean?,
    private val awaitPendingNotifications: suspend (Long) -> Unit,
    private val requestRemoteShutdown: suspend () -> Boolean,
    private val notice: ShutdownNotice,
    /** 已折算实验室开关，未开启时恒为 OFF */
    private val mode: () -> ShutdownOnTaskEnd,
    private val setMode: suspend (ShutdownOnTaskEnd) -> Unit,
    private val scope: CoroutineScope,
    private val countdownMs: Long = COUNTDOWN_MS,
    private val notifyFlushTimeoutMs: Long = NOTIFY_FLUSH_TIMEOUT_MS,
    private val ipcTimeoutMs: Long = IPC_TIMEOUT_MS,
    private val shutdownGraceMs: Long = SHUTDOWN_GRACE_MS,
) {
    @Volatile
    private var job: Job? = null

    fun armedFor(reason: RunEndReason, stoppedAtLimit: Boolean, runMode: RunMode): Boolean {
        if (runMode != RunMode.BACKGROUND || reason !is RunEndReason.Ran) return false
        if (isManualStop(reason, stoppedAtLimit)) return false
        if (hasWaitersFlow.value) return false
        return mode() != ShutdownOnTaskEnd.OFF
    }

    fun onRunEnded(reason: RunEndReason, stoppedAtLimit: Boolean, runMode: RunMode) {
        if (runMode != RunMode.BACKGROUND || reason !is RunEndReason.Ran) return
        if (isManualStop(reason, stoppedAtLimit)) {
            if (mode() == ShutdownOnTaskEnd.ONCE) {
                scope.launch { setMode(ShutdownOnTaskEnd.OFF) }
            }
            return
        }
        if (!armedFor(reason, stoppedAtLimit, runMode) || job?.isActive == true) return
        job = scope.launch { run() }
    }

    private fun isManualStop(reason: RunEndReason.Ran, stoppedAtLimit: Boolean): Boolean =
        reason.result is ExecutionResult.Cancelled && !stoppedAtLimit

    private suspend fun run() {
        if (mode() == ShutdownOnTaskEnd.ONCE) setMode(ShutdownOnTaskEnd.OFF)
        Timber.i("DeviceShutdown: countdown started")
        val releaseWakeLock = runCatching { acquireWakeLock(WAKE_TIMEOUT_MS) }.getOrDefault {}
        val cancelled = MutableStateFlow(false)
        var failed = false
        notice.showCountdown(countdownMs) { cancelled.value = true }
        try {
            val aborted = withTimeoutOrNull(countdownMs) {
                combine(cancelled, runnerState, hasWaitersFlow) { c, s, w ->
                    c || s.phase.isBusy || w
                }.first { it }
            } != null
            if (!aborted) awaitPendingNotifications(notifyFlushTimeoutMs)
            if (aborted || cancelled.value || runnerState.value.phase.isBusy || hasWaitersFlow.value) {
                Timber.i(
                    "DeviceShutdown: aborted, cancelled=%s busy=%s waiters=%s",
                    cancelled.value,
                    runnerState.value.phase.isBusy,
                    hasWaitersFlow.value,
                )
                return
            }
            val outcome = withShutdownGuard {
                Timber.i("DeviceShutdown: requesting shutdown")
                val accepted = invokeShutdown()
                if (accepted) {
                    // 关机成功时进程会先被杀，等不到这里
                    delay(shutdownGraceMs)
                    Timber.w("DeviceShutdown: accepted but device still running")
                }
                false
            }
            if (outcome == null) {
                Timber.i("DeviceShutdown: launch gate busy, aborted")
                return
            }
            failed = !outcome
        } finally {
            if (failed) notice.showFailed() else notice.dismiss()
            runCatching { releaseWakeLock() }
        }
    }

    private suspend fun invokeShutdown(): Boolean = try {
        withTimeout(ipcTimeoutMs) { requestRemoteShutdown() }
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        Timber.w(e, "DeviceShutdown: IPC failed")
        false
    }

    companion object {
        const val COUNTDOWN_MS = 60_000L
        const val NOTIFY_FLUSH_TIMEOUT_MS = 30_000L
        const val IPC_TIMEOUT_MS = 10_000L
        const val SHUTDOWN_GRACE_MS = 60_000L
        const val WAKE_TIMEOUT_MS = 180_000L
    }
}

/** 排在所有收尾挂载物（含 CollapseAfterRunHook）之后，一轮跑完按需启动关机倒计时 */
class DeviceShutdownHook(private val deviceShutdown: () -> DeviceShutdown) : RunEnvHook {

    override val id: String = "device-shutdown"
    override val anchor: Anchor = Anchor.BeforeDispatch
    override val order: Int = HookOrder.DEVICE_SHUTDOWN
    override val gating: Boolean = false

    override suspend fun engage(ctx: RunContext): EngageResult {
        if (ctx.runMode != RunMode.BACKGROUND) return EngageResult.Skipped()
        return EngageResult.Engaged(Release { reason ->
            deviceShutdown().onRunEnded(
                reason = reason,
                stoppedAtLimit = ctx.stoppedAtLimit.get(),
                runMode = ctx.runMode,
            )
        })
    }
}
