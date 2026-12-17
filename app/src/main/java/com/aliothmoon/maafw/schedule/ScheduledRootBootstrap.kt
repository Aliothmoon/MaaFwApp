package com.aliothmoon.maafw.schedule

import com.aliothmoon.maafw.R
import com.aliothmoon.maafw.domain.RemoteBackend
import com.aliothmoon.maafw.i18n.UiText
import com.aliothmoon.maafw.i18n.uiTextOf
import com.aliothmoon.maafw.privileged.PrivilegedServicePort
import com.aliothmoon.maafw.privileged.RemoteAccessFailure
import com.aliothmoon.maafw.privileged.RemoteAccessPort
import com.aliothmoon.maafw.privileged.remoteAccessMessage
import com.aliothmoon.maafw.runner.BlockSource
import com.aliothmoon.maafw.runner.NotRunCause
import com.aliothmoon.maafw.runner.PrivilegedAccessPrecheck
import com.aliothmoon.maafw.runner.RunLaunchResult
import com.aliothmoon.maafw.runner.RunSignals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

internal const val SCHEDULE_ROOT_BOOTSTRAP_TIMEOUT_MS = 5_000L
private const val BOOTSTRAP_ID = "scheduled-root-bootstrap"
private const val CANCEL_POLL_MS = 50L

/**
 * 普通定时专属：冷进程的 libsu grant 缓存未知，即使 su 管理器已持久授权也得先建一次 shell。
 * Application 不做此事，External 也不调用这里；不启用 UI autobind，不绑定服务或放宽 precheck。
 *
 * [backend] 来自已经读完的设置，不依赖 Application.postCreate 是否已刷新 configuredBackend。
 * [requestScope] 是既有 AppCoroutineScope：getShell 可能阻塞且取消不掉，不能让调用方超时后
 * 又结构化 join 它。超时/取消仅取消 worker、不等待；晚返回最多更新授权缓存，绝不续投或连接。
 * [launch] 仍走原 RunLauncher，只有它能做 precheck、忙碌策略、connect 和投递。
 */
internal suspend fun launchScheduledWithRootBootstrap(
    backend: RemoteBackend,
    access: RemoteAccessPort,
    service: PrivilegedServicePort,
    requestScope: CoroutineScope,
    timeLeftMs: () -> Long,
    signals: RunSignals,
    launch: suspend (remainingMs: Long) -> RunLaunchResult,
): RunLaunchResult {
    currentCoroutineContext().ensureActive()
    if (signals.isCancelled()) return cancelled()
    if (timeLeftMs() <= 0L) return RunLaunchResult.QueueTimedOut

    // 已连接的忙碌 external / 热授权进程无须探测或请求；Shizuku 保留原有 settle→connect 路径。
    if (backend == RemoteBackend.ROOT && !service.hasRootService() && !access.state.value.rootGranted) {
        val waitMs = timeLeftMs().coerceAtMost(SCHEDULE_ROOT_BOOTSTRAP_TIMEOUT_MS)
        if (waitMs <= 0L) return RunLaunchResult.QueueTimedOut
        val pending = requestScope.async {
            currentCoroutineContext().ensureActive()
            val state = access.refresh()
            // refresh 本身也可能耗时；被放弃后不能再发起一次新的 su 请求。
            currentCoroutineContext().ensureActive()
            when {
                signals.isCancelled() -> Bootstrap.Blocked(cancelled())
                service.hasRootService() || state.rootGranted -> Bootstrap.Ready
                !state.rootAvailable -> Bootstrap.Blocked(accessBlocked(RemoteAccessFailure.UNAVAILABLE))
                access.request(RemoteBackend.ROOT) -> Bootstrap.Ready
                else -> Bootstrap.Blocked(accessBlocked(RemoteAccessFailure.NOT_GRANTED))
            }
        }
        val result = try {
            withTimeoutOrNull(waitMs) {
                // 不 join 可能正在 getShell 的 worker；通知取消与外层协程取消都能有界离开。
                while (!pending.isCompleted) {
                    if (signals.isCancelled()) return@withTimeoutOrNull Bootstrap.Blocked(cancelled())
                    delay(CANCEL_POLL_MS)
                }
                pending.await()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Scheduled ROOT bootstrap failed")
            Bootstrap.Blocked(blocked(uiTextOf(R.string.msg_hook_failed, BOOTSTRAP_ID), e))
        } finally {
            pending.cancel() // Intentionally no join: libsu can still be blocked in su.
        }
        currentCoroutineContext().ensureActive()
        if (signals.isCancelled()) return cancelled()
        if (timeLeftMs() <= 0L) return RunLaunchResult.QueueTimedOut
        when (result) {
            null -> return blocked(uiTextOf(R.string.msg_hook_timeout, BOOTSTRAP_ID))
            is Bootstrap.Blocked -> return result.result
            Bootstrap.Ready -> Unit
        }
    }

    currentCoroutineContext().ensureActive()
    if (signals.isCancelled()) return cancelled()
    // PI 加载和 ROOT 预热都花了触发预算；不能把初始 Queue 预算重新给 launcher。
    val remainingMs = timeLeftMs()
    if (remainingMs <= 0L) return RunLaunchResult.QueueTimedOut
    return launch(remainingMs)
}

private sealed interface Bootstrap {
    data object Ready : Bootstrap
    data class Blocked(val result: RunLaunchResult) : Bootstrap
}

private fun PrivilegedServicePort.hasRootService(): Boolean =
    currentBackend == RemoteBackend.ROOT && serviceOrNull() != null

private fun RunSignals.isCancelled(): Boolean = cancelRequested && !startNowRequested

private fun cancelled() = RunLaunchResult.Blocked(
    uiTextOf(R.string.run_countdown_cancelled),
    BlockSource.Hook(BOOTSTRAP_ID, NotRunCause.Cancelled),
)

private fun accessBlocked(failure: RemoteAccessFailure) =
    blocked(remoteAccessMessage(RemoteBackend.ROOT, failure))

// 与原权限 precheck 相同的修复入口/通知归因；成功后该 precheck 仍会独立重验。
private fun blocked(reason: UiText, error: Throwable? = null) = RunLaunchResult.Blocked(
    reason,
    BlockSource.Precheck(PrivilegedAccessPrecheck.ID),
    error,
)
