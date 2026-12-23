package com.aliothmoon.maafw.runner

import com.aliothmoon.maafw.domain.RunMode
import com.aliothmoon.maafw.domain.ShutdownOnTaskEnd
import com.aliothmoon.maafw.i18n.uiTextFromFramework
import com.aliothmoon.maafw.notification.ShutdownNotice
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DeviceShutdownTest {

    private val dispatcher = StandardTestDispatcher()
    private lateinit var scope: CoroutineScope
    private lateinit var notice: ShutdownNotice
    private lateinit var shutdown: DeviceShutdown

    private val runnerState = MutableStateFlow(RunnerState(phase = RunnerPhase.Idle))
    private val hasWaiters = MutableStateFlow(false)

    @Volatile
    private var mode = ShutdownOnTaskEnd.ALWAYS

    @Volatile
    private var accepted = true

    @Volatile
    private var guardHeld = false

    @Volatile
    private var guardAllow = true

    @Volatile
    private var shutdownCalls = 0

    @Volatile
    private var flushedNotifications = 0

    @Volatile
    private var wakeLockAcquired = 0

    @Volatile
    private var wakeLockReleased = 0

    @Volatile
    private var onCancel: (() -> Unit)? = null

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + dispatcher)
        notice = mockk(relaxed = true) {
            every { showCountdown(any(), any()) } answers { onCancel = secondArg() }
        }
        shutdown = DeviceShutdown(
            acquireWakeLock = {
                wakeLockAcquired++
                ({ wakeLockReleased++ })
            },
            runnerState = runnerState,
            hasWaitersFlow = hasWaiters,
            withShutdownGuard = { block ->
                if (!guardAllow || guardHeld) {
                    null
                } else {
                    guardHeld = true
                    try {
                        block()
                    } finally {
                        guardHeld = false
                    }
                }
            },
            awaitPendingNotifications = { flushedNotifications++ },
            requestRemoteShutdown = {
                shutdownCalls++
                accepted
            },
            notice = notice,
            mode = { mode },
            setMode = { mode = it },
            scope = scope,
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private suspend fun end(
        result: ExecutionResult = ExecutionResult.Completed(emptyList()),
        stoppedAtLimit: Boolean = false,
        runMode: RunMode = RunMode.BACKGROUND,
    ) {
        delay(100)
        shutdown.onRunEnded(RunEndReason.Ran(result), stoppedAtLimit = stoppedAtLimit, runMode = runMode)
        delay(100)
    }

    @Test
    fun `natural end shuts down after countdown and holds guard during grace`() = runTest(dispatcher) {
        end()
        verify { notice.showCountdown(60_000L, any()) }
        delay(55_000)
        assertEquals(0, shutdownCalls)
        delay(10_000)
        assertEquals(1, shutdownCalls)
        assertEquals(1, flushedNotifications)
        assertTrue(guardHeld)
        assertEquals(ShutdownOnTaskEnd.ALWAYS, mode)
    }

    @Test
    fun `once is consumed when countdown starts`() = runTest(dispatcher) {
        mode = ShutdownOnTaskEnd.ONCE
        end()
        assertEquals(ShutdownOnTaskEnd.OFF, mode)
        delay(65_000)
        assertEquals(1, shutdownCalls)
    }

    @Test
    fun `manual stop consumes once without shutdown`() = runTest(dispatcher) {
        mode = ShutdownOnTaskEnd.ONCE
        end(result = ExecutionResult.Cancelled(emptyList()), stoppedAtLimit = false)
        delay(65_000)
        verify(exactly = 0) { notice.showCountdown(any(), any()) }
        assertEquals(0, shutdownCalls)
        assertEquals(ShutdownOnTaskEnd.OFF, mode)
    }

    @Test
    fun `manual stop keeps always without shutdown`() = runTest(dispatcher) {
        end(result = ExecutionResult.Cancelled(emptyList()), stoppedAtLimit = false)
        delay(65_000)
        assertEquals(0, shutdownCalls)
        assertEquals(ShutdownOnTaskEnd.ALWAYS, mode)
    }

    @Test
    fun `duration limit stop still triggers shutdown`() = runTest(dispatcher) {
        end(result = ExecutionResult.Cancelled(emptyList()), stoppedAtLimit = true)
        delay(65_000)
        assertEquals(1, shutdownCalls)
    }

    @Test
    fun `off mode and foreground mode do nothing`() = runTest(dispatcher) {
        mode = ShutdownOnTaskEnd.OFF
        end(result = ExecutionResult.Completed(emptyList()))
        delay(65_000)
        assertEquals(0, shutdownCalls)

        mode = ShutdownOnTaskEnd.ALWAYS
        end(result = ExecutionResult.Completed(emptyList()), runMode = RunMode.FOREGROUND)
        delay(65_000)
        assertEquals(0, shutdownCalls)
    }

    @Test
    fun `cancel from notification aborts countdown and releases resources`() = runTest(dispatcher) {
        end()
        delay(10_000)
        onCancel!!.invoke()
        delay(60_000)
        assertEquals(0, shutdownCalls)
        verify { notice.dismiss() }
        assertFalse(guardHeld)
        assertEquals(wakeLockAcquired, wakeLockReleased)
    }

    @Test
    fun `new run or waiter during countdown aborts shutdown`() = runTest(dispatcher) {
        end(result = ExecutionResult.Failed(uiTextFromFramework("err")))
        delay(10_000)
        runnerState.value = RunnerState(phase = RunnerPhase.Preparing)
        delay(60_000)
        assertEquals(0, shutdownCalls)
        verify { notice.dismiss() }
    }

    @Test
    fun `queued waiter aborts countdown immediately`() = runTest(dispatcher) {
        end()
        delay(10_000)
        hasWaiters.value = true
        delay(60_000)
        assertEquals(0, shutdownCalls)
        verify { notice.dismiss() }
    }

    @Test
    fun `rejected shutdown releases guard and notifies failure`() = runTest(dispatcher) {
        accepted = false
        end()
        delay(65_000)
        assertEquals(1, shutdownCalls)
        verify { notice.showFailed() }
        assertFalse(guardHeld)
        assertEquals(wakeLockAcquired, wakeLockReleased)
    }

    @Test
    fun `accepted but still running notifies failure after grace`() = runTest(dispatcher) {
        end()
        delay(65_000)
        verify(exactly = 0) { notice.showFailed() }
        assertTrue(guardHeld)
        delay(60_000)
        verify { notice.showFailed() }
        assertFalse(guardHeld)
        assertEquals(wakeLockAcquired, wakeLockReleased)
    }
}
