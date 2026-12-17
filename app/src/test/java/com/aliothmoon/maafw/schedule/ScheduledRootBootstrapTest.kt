package com.aliothmoon.maafw.schedule

import com.aliothmoon.maafw.MaaDispatchers
import com.aliothmoon.maafw.R
import com.aliothmoon.maafw.config.InMemoryUserConfigurationStore
import com.aliothmoon.maafw.domain.*
import com.aliothmoon.maafw.external.ExternalRunRequest
import com.aliothmoon.maafw.i18n.isResource
import com.aliothmoon.maafw.notification.ScheduleNotice
import com.aliothmoon.maafw.privileged.*
import com.aliothmoon.maafw.project.FakeProjectRepository
import com.aliothmoon.maafw.project.ProjectState
import com.aliothmoon.maafw.runner.*
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch

@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledRootBootstrapTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @Before fun setUp() {
        mockkObject(MaaDispatchers)
        every { MaaDispatchers.IO } returns dispatcher
    }

    @After fun tearDown() = unmockkObject(MaaDispatchers)

    private val coldRoot = RemoteAccessState(rootAvailable = true, configuredBackend = RemoteBackend.ROOT)
    private val definition = ProjectDefinition(
        name = "PI", version = "2",
        resources = listOf(ResourceDefinition("CN", listOf("base"))),
        tasks = listOf(TaskDefinition("task", "Task", "Task", null, emptyList(), emptyList(),
            JsonObject(emptyMap()), emptyList(), emptyList(), true)),
        groups = emptyList(), templates = emptyList(), options = emptyMap(),
    )
    private val saved = UserConfiguration(
        initialized = true, activeResourceName = "CN",
        configurations = listOf(RunConfiguration(RunConfigurationId("id"), "Daily", listOf(ConfiguredTask("task")))),
        activeConfigurationId = RunConfigurationId("id"),
    )
    private fun externalRequest() = ExternalRunRequest.parse(ExternalRunRequest.readObject(
        """{"version":1,"run_id":"cold-root","nonce":"01234567890123456789012345678901","result_package":"org.maafw.phone","result_action":"org.maafw.phone_maa.RESULT","profile":"","timeout_s":60}""",
    ))

    /** Unlike a time-driven upcoming snapshot, this fake stays ungranted until request actually runs. */
    private class Access(initial: RemoteAccessState, private val events: MutableList<String>) : RemoteAccessPort {
        override val state = MutableStateFlow(initial)
        val requested = mutableListOf<RemoteBackend>()
        var grantOnRequest = true
        var claimGrantWithoutUpdating = false
        var requestWork: suspend () -> Unit = {}
        var refreshed: RemoteAccessState? = null
        override fun refresh(): RemoteAccessState {
            refreshed?.let { state.value = it }
            return state.value
        }
        override suspend fun request(backend: RemoteBackend): Boolean {
            requested += backend
            events += "request:$backend"
            requestWork()
            if (grantOnRequest) state.value = state.value.copy(rootGranted = true)
            return grantOnRequest || claimGrantWithoutUpdating
        }
    }

    private class Service(
        private val events: MutableList<String>,
        private val delegate: FakePrivilegedServicePort = FakePrivilegedServicePort(null),
    ) : PrivilegedServicePort by delegate {
        override var currentBackend: RemoteBackend? = RemoteBackend.ROOT
        var connected: Boolean
            get() = delegate.service != null
            set(value) { delegate.service = if (value) FakePrivilegedService() else null }
        var connects = 0
        var binds = 0
        override fun bind() { binds++ }
        override suspend fun connect(): ServiceConnectResult {
            connects++
            events += "connect"
            connected = true
            return ServiceConnectResult.Connected
        }
    }

    private class Runner(private val eventsLog: MutableList<String>) : RunnerPort {
        override val state = MutableStateFlow(RunnerState())
        override val events = emptyFlow<RunnerEventEnvelope>()
        var starts = 0
        var externalStarts = 0
        var stops = 0
        override suspend fun start(plan: RunPlan, executionId: String): RunnerCommandResult {
            starts++
            eventsLog += "start"
            complete()
            return RunnerCommandResult.Accepted
        }
        override suspend fun stop(): RunnerCommandResult { stops++; return RunnerCommandResult.Accepted }
        override suspend fun isExternallyDrained() = true
        override suspend fun startExternal(plan: RunPlan, executionId: String, deadlineElapsedMs: Long): RunnerCommandResult {
            externalStarts++
            state.value = RunnerState(phase = RunnerPhase.Running)
            return RunnerCommandResult.Accepted
        }
        fun complete() { state.value = RunnerState(latestResult = ExecutionResult.Completed(emptyList())) }
        override suspend fun drainExternal(executionId: String) = true
    }

    private inner class Fixture(val scope: TestScope, initial: RemoteAccessState = coldRoot) {
        // Match CoreModule's AppCoroutineScope. TestScope.backgroundScope uses a reporting job
        // that also reports already-awaited async failures; a real SupervisorJob does not.
        // Parent it to backgroundScope only so runTest cleans up pending workers automatically.
        private val requestScope = CoroutineScope(scope.backgroundScope.coroutineContext +
            SupervisorJob(scope.backgroundScope.coroutineContext[Job]))
        val events = mutableListOf<String>()
        val access = Access(initial, events)
        val service = Service(events)
        val runner = Runner(events)
        var settingsBackend = initial.configuredBackend
        var launchCount = 0
        var submittedBudget = -1L
        val precheck = PrivilegedAccessPrecheck(access, service)
        val launcher = RunLauncher(
            FakeProjectRepository(ProjectState.Ready(definition, emptyList())),
            InMemoryUserConfigurationStore(saved), runner,
            listOf(object : RunPrecheck {
                override val id = precheck.id
                override suspend fun evaluate(ctx: RunContext): Verdict = precheck.evaluate(ctx).also {
                    events += if (it == Verdict.Pass) "precheck:pass" else "precheck:block"
                }
            }),
            listOf(PrivilegedConnectHook(service)), { RunMode.BACKGROUND },
            scope.backgroundScope, DiscardingRunJournal, { "text" }, { scope.currentTime },
        )
        suspend fun schedule(
            deadline: Long = 60_000L,
            signals: RunSignals = RunSignals(),
            whenBusy: WhenBusy? = null,
        ): RunLaunchResult = launchScheduledWithRootBootstrap(
            settingsBackend, access, service, requestScope, { deadline - scope.currentTime }, signals,
        ) { remainingMs ->
            launchCount++
            submittedBudget = remainingMs
            launcher.launch(RunTrigger.Schedule("rule"), signals = signals,
                whenBusy = whenBusy ?: WhenBusy.Queue(remainingMs))
        }
    }

    @Test fun `cold ROOT requests once then real precheck passes before real connect hook`() = runTest(dispatcher) {
        val f = Fixture(this)
        assertFalse(f.access.state.value.rootGranted)
        assertEquals(RunLaunchResult.Started, f.schedule())
        assertEquals(listOf("request:ROOT", "precheck:pass", "connect", "start"), f.events)
        assertEquals(listOf(RemoteBackend.ROOT), f.access.requested)
        assertEquals(0, f.service.binds) // Interactive autobind is never needed.
    }

    @Test fun `without schedule bootstrap cold ROOT still fails original precheck before connect`() = runTest(dispatcher) {
        val f = Fixture(this)
        assertTrue(f.launcher.launch(RunTrigger.Schedule("rule")) is RunLaunchResult.Blocked)
        assertEquals(5_000L, currentTime)
        assertTrue(f.access.requested.isEmpty())
        assertEquals(0, f.service.connects)
        assertEquals(listOf("precheck:block"), f.events)
    }

    @Test fun `same cold ROOT external request fails immediately with zero request connect or start`() = runTest(dispatcher) {
        val f = Fixture(this)
        val result = f.launcher.launchExternal(externalRequest())!!
        assertEquals("precheck_failed", result.error)
        assertFalse(result.success)
        assertFalse(result.drained)
        assertEquals(0L, currentTime)
        assertTrue(f.access.requested.isEmpty())
        assertEquals(0, f.service.connects)
        assertEquals(0, f.runner.externalStarts)
    }

    @Test fun `denied ROOT records existing backend failure without reaching connect`() = runTest(dispatcher) {
        val f = Fixture(this)
        f.access.grantOnRequest = false
        val result = f.schedule() as RunLaunchResult.Blocked
        assertTrue(result.reason.isResource(R.string.msg_backend_auth_rejected))
        assertEquals(PrivilegedAccessPrecheck.ID, result.toScheduleOutcome().blockedBy)
        assertEquals(ScheduleNotice.BACKEND_DOWN, result.toScheduleOutcome().notice)
        assertEquals(1, f.access.requested.size)
        assertEquals(0, f.launchCount)
        assertEquals(0, f.service.connects)
    }

    @Test fun `unavailable ROOT does not request or connect`() = runTest(dispatcher) {
        val f = Fixture(this, coldRoot.copy(rootAvailable = false))
        val result = f.schedule() as RunLaunchResult.Blocked
        assertTrue(result.reason.isResource(R.string.msg_backend_unavailable))
        assertTrue(f.access.requested.isEmpty())
        assertEquals(0, f.service.connects)
    }

    @Test fun `hot grant skips bootstrap and retains ordinary connect`() = runTest(dispatcher) {
        val f = Fixture(this, coldRoot.copy(rootGranted = true))
        assertEquals(RunLaunchResult.Started, f.schedule())
        assertTrue(f.access.requested.isEmpty())
        assertEquals(1, f.service.connects)
    }

    @Test fun `matching connected ROOT needs no cache initialization`() = runTest(dispatcher) {
        val f = Fixture(this)
        f.service.connected = true
        assertEquals(RunLaunchResult.Started, f.schedule())
        assertTrue(f.access.requested.isEmpty())
        assertEquals(0L, currentTime)
        assertEquals(1, f.service.connects)
    }

    @Test fun `wrong backend connection cannot suppress required ROOT bootstrap`() = runTest(dispatcher) {
        val f = Fixture(this)
        f.service.currentBackend = RemoteBackend.SHIZUKU
        f.service.connected = true
        assertEquals(RunLaunchResult.Started, f.schedule())
        assertEquals(listOf(RemoteBackend.ROOT), f.access.requested)
    }

    @Test fun `freshly observed grant avoids redundant ROOT request`() = runTest(dispatcher) {
        val f = Fixture(this)
        f.access.refreshed = coldRoot.copy(rootGranted = true)
        assertEquals(RunLaunchResult.Started, f.schedule())
        assertTrue(f.access.requested.isEmpty())
    }

    @Test fun `loaded ROOT setting can bootstrap before coordinator backend provider catches up`() = runTest(dispatcher) {
        val f = Fixture(this, coldRoot.copy(configuredBackend = RemoteBackend.SHIZUKU))
        f.settingsBackend = RemoteBackend.ROOT
        f.access.requestWork = { f.access.state.value = coldRoot }
        assertEquals(RunLaunchResult.Started, f.schedule())
        assertEquals(listOf(RemoteBackend.ROOT), f.access.requested)
    }

    @Test fun `Shizuku grant keeps existing precheck connect path with no ROOT request`() = runTest(dispatcher) {
        val f = Fixture(this, RemoteAccessState(shizukuAvailable = true, shizukuGranted = true))
        f.service.currentBackend = RemoteBackend.SHIZUKU
        assertEquals(RunLaunchResult.Started, f.schedule())
        assertTrue(f.access.requested.isEmpty())
        assertEquals(listOf("precheck:pass", "connect", "start"), f.events)
    }

    @Test fun `ungranted Shizuku keeps its five second settle and rejection`() = runTest(dispatcher) {
        val f = Fixture(this, RemoteAccessState(shizukuAvailable = true))
        f.service.currentBackend = RemoteBackend.SHIZUKU
        assertTrue(f.schedule() is RunLaunchResult.Blocked)
        assertEquals(5_000L, currentTime)
        assertTrue(f.access.requested.isEmpty())
        assertEquals(0, f.service.connects)
    }

    @Test fun `successful request cannot bypass unchanged precheck when grant is still absent`() = runTest(dispatcher) {
        val f = Fixture(this)
        f.access.grantOnRequest = false
        f.access.claimGrantWithoutUpdating = true
        assertTrue(f.schedule() is RunLaunchResult.Blocked)
        assertEquals(listOf("request:ROOT", "precheck:block"), f.events)
        assertEquals(0, f.service.connects)
    }

    @Test fun `request exception becomes logged backend failure rather than service coroutine crash`() = runTest(dispatcher) {
        val f = Fixture(this)
        val failure = IllegalStateException("su failed")
        f.access.requestWork = { throw failure }
        val result = f.schedule() as RunLaunchResult.Blocked
        // Coroutine stack-trace recovery may copy the exception across Deferred.await().
        assertTrue(result.error is IllegalStateException)
        assertEquals(failure.message, result.error?.message)
        assertTrue(result.reason.isResource(R.string.msg_hook_failed))
        assertEquals(ScheduleNotice.BACKEND_DOWN, result.toScheduleOutcome().notice)
        assertEquals(0, f.launchCount)
    }

    @Test fun `timeout abandons noncancellable request and late grant never launches or connects`() = runTest(dispatcher) {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.access.requestWork = {
            withContext(NonCancellable) {
                release.await()
                f.access.state.value = coldRoot.copy(rootGranted = true)
            }
        }
        try {
            val caller = async { f.schedule() }
            advanceTimeBy(SCHEDULE_ROOT_BOOTSTRAP_TIMEOUT_MS)
            runCurrent()
            val result = caller.await() as RunLaunchResult.Blocked
            assertTrue(result.reason.isResource(R.string.msg_hook_timeout))
            assertEquals(SCHEDULE_ROOT_BOOTSTRAP_TIMEOUT_MS, currentTime)
            assertFalse(f.access.state.value.rootGranted)
            release.complete(Unit)
            runCurrent()
            assertTrue(f.access.state.value.rootGranted)
            assertEquals(0, f.launchCount)
            assertEquals(0, f.service.connects)
        } finally { release.complete(Unit) }
    }

    @Test fun `remaining trigger budget caps bootstrap and expires without launch`() = runTest(dispatcher) {
        val f = Fixture(this)
        f.access.requestWork = { awaitCancellation() }
        assertEquals(RunLaunchResult.QueueTimedOut, f.schedule(deadline = 125L))
        assertEquals(125L, currentTime)
        assertEquals(0, f.launchCount)
    }

    @Test fun `already expired trigger requests nothing`() = runTest(dispatcher) {
        val f = Fixture(this)
        assertEquals(RunLaunchResult.QueueTimedOut, f.schedule(deadline = 0L))
        assertTrue(f.access.requested.isEmpty())
        assertEquals(0, f.launchCount)
    }

    @Test fun `bootstrap elapsed time is subtracted before queue budget is passed to launcher`() = runTest(dispatcher) {
        val f = Fixture(this)
        f.access.requestWork = { delay(1_250L) }
        assertEquals(RunLaunchResult.Started, f.schedule(deadline = 10_000L))
        assertEquals(1_250L, currentTime)
        assertEquals(8_750L, f.submittedBudget)
    }

    @Test fun `preexisting notification cancel avoids request and failure notification`() = runTest(dispatcher) {
        val f = Fixture(this)
        val result = f.schedule(signals = RunSignals().apply { requestCancel() }) as RunLaunchResult.Blocked
        assertEquals(NotRunCause.Cancelled, (result.source as BlockSource.Hook).cause)
        assertNull(result.toScheduleOutcome().notice)
        assertTrue(f.access.requested.isEmpty())
        assertEquals(0, f.launchCount)
    }

    @Test fun `notification cancel abandons waiting request within polling bound`() = runTest(dispatcher) {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        val signals = RunSignals()
        f.access.requestWork = { withContext(NonCancellable) { release.await() } }
        try {
            val caller = async { f.schedule(signals = signals) }
            advanceTimeBy(100L)
            signals.requestCancel()
            advanceTimeBy(50L)
            runCurrent()
            val result = caller.await() as RunLaunchResult.Blocked
            assertEquals(NotRunCause.Cancelled, (result.source as BlockSource.Hook).cause)
            assertNull(result.toScheduleOutcome().notice)
            assertEquals(0, f.launchCount)
            assertEquals(0, f.service.connects)
        } finally { release.complete(Unit) }
    }

    @Test fun `parent coroutine cancellation propagates without joining blocked request`() = runTest(dispatcher) {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.access.requestWork = { withContext(NonCancellable) { release.await() } }
        try {
            val caller = async { f.schedule() }
            advanceTimeBy(100L)
            withTimeout(1_000L) { caller.cancelAndJoin() }
            assertTrue(caller.isCancelled)
            assertEquals(100L, currentTime)
            assertEquals(0, f.launchCount)
            assertEquals(0, f.service.connects)
        } finally { release.complete(Unit) }
    }

    @Test fun `start now retains precedence over notification cancel`() = runTest(dispatcher) {
        val f = Fixture(this)
        assertEquals(RunLaunchResult.Started, f.schedule(signals = RunSignals().apply {
            requestCancel()
            requestStartNow()
        }))
        assertEquals(1, f.access.requested.size)
    }

    @Test fun `busy external with matching service never causes schedule ROOT request or preemption`() = runTest(dispatcher) {
        val f = Fixture(this, coldRoot.copy(rootGranted = true))
        f.service.connected = true
        val active = async { f.launcher.launchExternal(externalRequest()) }
        runCurrent()
        assertEquals(1, f.runner.externalStarts)
        // Cached grant can disappear while the already-authorized matching Binder is still alive.
        f.access.state.value = coldRoot
        assertTrue(f.schedule(whenBusy = WhenBusy.Preempt) is RunLaunchResult.Blocked)
        assertTrue(f.access.requested.isEmpty())
        assertEquals(0, f.service.connects)
        assertEquals(0, f.service.binds)
        assertEquals(0, f.runner.stops)
        f.runner.complete()
        runCurrent()
        assertTrue(active.await()!!.drained)
    }

    @Test fun `actual blocking worker cannot make bounded wait join the shell call`() = runBlocking {
        val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val release = CountDownLatch(1)
        val started = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val access = Access(coldRoot, events).apply {
            requestWork = { started.complete(Unit); release.await() }
        }
        try {
            val caller = async(start = CoroutineStart.UNDISPATCHED) {
                launchScheduledWithRootBootstrap(RemoteBackend.ROOT, access, Service(events),
                    workerScope, { 500L }, RunSignals()) { error("must not launch") }
            }
            withTimeout(3_000L) { started.await() }
            val result = withTimeout(3_000L) { caller.await() } as RunLaunchResult.Blocked
            assertTrue(result.reason.isResource(R.string.msg_hook_timeout))
            assertEquals(1L, release.count) // Still blocked when the caller returns.
        } finally {
            release.countDown()
            workerScope.cancel()
        }
    }
}
