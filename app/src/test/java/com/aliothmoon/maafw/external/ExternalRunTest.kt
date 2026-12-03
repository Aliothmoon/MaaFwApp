package com.aliothmoon.maafw.external

import com.aliothmoon.maafw.config.InMemoryUserConfigurationStore
import com.aliothmoon.maafw.domain.*
import com.aliothmoon.maafw.project.FakeProjectRepository
import com.aliothmoon.maafw.project.ProjectState
import com.aliothmoon.maafw.runner.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExternalRunTest {
    private val empty = JsonObject(emptyMap())
    private fun task(name: String, options: List<String> = emptyList()) = TaskDefinition(
        name, name, name, null, emptyList(), options, empty, emptyList(), emptyList(), true,
    )
    private fun case(name: String, children: List<String> = emptyList()) = OptionCaseDefinition(name, name, null, empty, children)
    private val definition = ProjectDefinition(
        name = "PI", version = "2", resources = listOf(ResourceDefinition("CN", listOf("base"))),
        tasks = listOf(task("enter", listOf("auto", "checks", "input")), task("daily")),
        groups = emptyList(), templates = emptyList(), options = mapOf(
            "auto" to OptionDefinition.Select("auto", "Auto", null, listOf(case("No"), case("Yes", listOf("server"))), "No"),
            "server" to OptionDefinition.Select("server", "Server", null, listOf(case("CN"), case("JP")), "CN"),
            "checks" to OptionDefinition.Checkbox("checks", "Checks", null, listOf(case("A"), case("B")), emptyList()),
            "input" to OptionDefinition.Input("input", "Input", null,
                listOf(InputFieldDefinition("count", PipelineType.IntType, "1", null, null, null)), empty),
        ),
    )
    private val saved = UserConfiguration(
        initialized = true, activeResourceName = "CN",
        configurations = listOf(RunConfiguration(RunConfigurationId("id"), "Daily", listOf(ConfiguredTask("enter"), ConfiguredTask("daily", false)))),
        activeConfigurationId = RunConfigurationId("id"),
    )

    private fun request(extra: String = "", profile: String = "", id: String = "run1", timeout: String = "3"): ExternalRunRequest =
        ExternalRunRequest.parse(ExternalRunRequest.readObject("""{"version":1,"run_id":"$id","nonce":"01234567890123456789012345678901","result_package":"org.maafw.phone","result_action":"org.maafw.phone_maa.RESULT","profile":"$profile","timeout_s":$timeout$extra}"""))

    private fun rejects(block: () -> Unit) {
        assertTrue("must fail closed", runCatching(block).isFailure)
    }

    @Test fun `timeout schema is strict integer and mandatory envelope stays recoverable`() {
        for (value in listOf("0", "86401", "1.5", "\"3\"", "true", "null", "+1", "01", "1e0")) rejects { request(timeout = value) }
        assertEquals(86400L, request(timeout = "86400").timeoutSeconds)
        rejects { request(",\"pipeline\":{}") }
        rejects { request(",\"tasks\":[\"enter\",\"enter\"]") }
        rejects { request(",\"tasks\":[]") }
        rejects { request(",\"options\":null") }
        val json = ExternalRunRequest.readObject("""{"version":99,"run_id":"valid","nonce":"01234567890123456789012345678901","result_package":"org.maafw.phone","result_action":"org.maafw.phone_maa.RESULT"}""")
        assertEquals("valid", ExternalRunRequest.readRoute(json).runId)
        rejects { ExternalRunRequest.parse(json) }
    }

    @Test fun `duplicate escaped keys and excessive nesting cannot change request meaning`() {
        rejects { ExternalRunRequest.readObject("""{"a":1,"\u0061":2}""") }
        rejects { ExternalRunRequest.readObject("""{"options":{"t":{"x":"a","x":"b"}}}""") }
        rejects { ExternalRunRequest.readObject("[".repeat(35) + "0" + "]".repeat(35)) }
        assertEquals("comma, quote\" bracket]", ExternalRunRequest.readObject("""{"text":"comma, quote\" bracket]"}""")["text"]!!.jsonPrimitive.content)
    }

    @Test fun `ordered overrides are memory only and activate nested choices`() {
        val before = saved.copy()
        val result = ExternalConfiguration.snapshot(definition, saved, request(",\"tasks\":[\"daily\",\"enter\"],\"options\":{\"enter\":{\"auto\":\"Yes\",\"server\":\"JP\",\"checks\":[\"B\"],\"input\":{\"count\":\"2\"}}}"))
        val tasks = result.configurations.single().tasks
        assertEquals(listOf("daily", "enter"), tasks.map { it.taskName })
        assertTrue(tasks.all { it.enabled })
        assertEquals(OptionValue.SingleCase("JP"), tasks[1].optionValues["server"])
        assertEquals(before, saved)
        assertEquals("id", saved.activeConfigurationId!!.value)
        assertTrue(saved.configurations.single().tasks.first().optionValues.isEmpty())
    }

    @Test fun `profile resolution is exact id then unique name without fallback`() {
        assertEquals(listOf("enter"), ExternalConfiguration.snapshot(definition, saved, request(profile = "Daily")).configurations.single().tasks.map { it.taskName })
        rejects { ExternalConfiguration.snapshot(definition, saved, request(profile = "unknown")) }
        val ambiguous = saved.copy(configurations = saved.configurations + saved.configurations.first().copy(id = RunConfigurationId("id2")))
        rejects { ExternalConfiguration.snapshot(definition, ambiguous, request(profile = "Daily")) }
        assertNotNull(ExternalConfiguration.snapshot(definition, ambiguous, request(profile = "id")))
    }

    @Test fun `unknown types cases fields inactive children and unrelated options fail closed`() {
        val bad = listOf(
            ",\"tasks\":[\"missing\"]",
            ",\"options\":{\"other\":{}}",
            ",\"options\":{\"enter\":{\"missing\":\"x\"}}",
            ",\"options\":{\"enter\":{\"auto\":true}}",
            ",\"options\":{\"enter\":{\"auto\":\"unknown\"}}",
            ",\"options\":{\"enter\":{\"server\":\"JP\"}}",
            ",\"options\":{\"enter\":{\"checks\":\"A\"}}",
            ",\"options\":{\"enter\":{\"checks\":[\"A\",\"A\"]}}",
            ",\"options\":{\"enter\":{\"input\":{\"other\":\"1\"}}}",
            ",\"options\":{\"enter\":{\"input\":{\"count\":1}}}",
        )
        bad.forEach { extra -> rejects { ExternalConfiguration.snapshot(definition, saved, request(extra)) } }
    }

    @Test fun `applicability cycles and stale active saved selections cannot silently fall back`() {
        val restricted = (definition.options.getValue("auto") as OptionDefinition.Select).copy(applicability = OptionApplicability(resources = listOf("JP")))
        val foreign = definition.copy(options = definition.options + ("auto" to restricted))
        rejects { ExternalConfiguration.snapshot(foreign, saved, request(",\"options\":{\"enter\":{\"auto\":\"Yes\"}}")) }
        val cycle = (definition.options.getValue("auto") as OptionDefinition.Select).copy(cases = listOf(case("No", listOf("auto"))))
        rejects { ExternalConfiguration.snapshot(definition.copy(options = definition.options + ("auto" to cycle)), saved, request()) }
        val stale = saved.copy(globalOptionValues = mapOf("auto" to OptionValue.SingleCase("removed")))
        rejects { ExternalConfiguration.snapshot(definition.copy(globalOptionNames = listOf("auto")), stale, request()) }
    }

    private class Port : RunnerPort {
        override val state = MutableStateFlow(RunnerState())
        override val events = emptyFlow<RunnerEventEnvelope>()
        var startCount = 0
        var drainCount = 0
        var normalCount = 0
        var proof = true
        var drain = true
        var hold = false
        var holdStart = false
        var throwDrain = false
        var failTasks = false
        var deadline = 0L
        var startOwner: String? = null
        var drainOwner: String? = null
        override suspend fun start(plan: RunPlan, executionId: String): RunnerCommandResult { normalCount++; return RunnerCommandResult.Accepted }
        override suspend fun stop(): RunnerCommandResult = error("external must not issue unowned stop")
        override suspend fun isExternallyDrained() = proof
        override suspend fun startExternal(plan: RunPlan, executionId: String, deadlineElapsedMs: Long): RunnerCommandResult {
            startCount++; deadline = deadlineElapsedMs; startOwner = executionId
            state.value = RunnerState(phase = RunnerPhase.Running)
            if (holdStart) awaitCancellation()
            if (!hold) complete()
            return RunnerCommandResult.Accepted
        }
        fun complete() {
            state.value = RunnerState(latestResult = if (failTasks) ExecutionResult.CompletedWithFailures(emptyList()) else ExecutionResult.Completed(emptyList()))
        }
        override suspend fun drainExternal(executionId: String): Boolean {
            drainCount++; drainOwner = executionId
            if (throwDrain) error("cleanup failed")
            return drain
        }
    }

    private fun TestScope.launcher(port: Port, hooks: List<RunEnvHook> = emptyList(), prechecks: List<RunPrecheck> = emptyList()) = RunLauncher(
        FakeProjectRepository(ProjectState.Ready(definition, emptyList())), InMemoryUserConfigurationStore(saved), port,
        prechecks, hooks, { RunMode.BACKGROUND }, backgroundScope, DiscardingRunJournal, { "text" }, { testScheduler.currentTime },
    )

    @Test fun `task success and failed drain stay independent and block later ordinary launch`() = runTest {
        val port = Port().apply { drain = false }
        val launcher = launcher(port)
        val result = launcher.launchExternal(request())!!
        assertTrue(result.success)
        assertFalse(result.drained)
        assertEquals("drain_unconfirmed", result.error)
        assertEquals(port.startOwner, port.drainOwner)
        assertEquals(1, port.drainCount)
        assertEquals(3000L, port.deadline)
        assertTrue(launcher.launch(RunTrigger.Manual) is RunLaunchResult.Blocked)
        assertEquals(0, port.normalCount)
    }

    @Test fun `task failure can still prove drain and replay does not execute again`() = runTest {
        val port = Port().apply { failTasks = true }
        val launcher = launcher(port)
        val result = launcher.launchExternal(request())!!
        assertFalse(result.success)
        assertTrue(result.drained)
        assertNull(launcher.launchExternal(request()))
        assertEquals(1, port.startCount)
    }

    @Test fun `busy never proves drain or stops another owner and busy replay is suppressed`() = runTest {
        val port = Port().apply { hold = true }
        val launcher = launcher(port)
        val active = async { launcher.launchExternal(request(id = "active")) }
        runCurrent()
        assertNull(launcher.launchExternal(request(id = "active")))
        val busy = launcher.launchExternal(request(id = "busy"))!!
        assertEquals("busy", busy.error)
        assertFalse(busy.drained)
        assertEquals(0, port.drainCount)
        port.complete()
        runCurrent()
        assertTrue(active.await()!!.drained)
        assertNull(launcher.launchExternal(request(id = "busy")))
        assertEquals(1, port.startCount)
    }

    @Test fun `deadline includes unknown start acceptance and drains exact owner`() = runTest {
        val port = Port().apply { holdStart = true }
        val launcher = launcher(port)
        val result = launcher.launchExternal(request(timeout = "1"))!!
        assertEquals("timeout", result.error)
        assertFalse(result.success)
        assertTrue(result.drained)
        assertEquals(1, port.drainCount)
        assertEquals(port.startOwner, port.drainOwner)
    }

    @Test fun `unknown profile and blocked precheck produce one conservative failure`() = runTest {
        val port = Port()
        val launcher = launcher(port)
        val bad = launcher.launchExternal(request(profile = "missing"))!!
        assertFalse(bad.success)
        assertFalse(bad.drained)
        assertEquals(0, port.startCount)
        val block = object : RunPrecheck {
            override val id = "unauthorized"
            override suspend fun evaluate(ctx: RunContext) = Verdict.Block(com.aliothmoon.maafw.i18n.UiText.Verbatim("unready"))
        }
        val denied = launcher(port, prechecks = listOf(block)).launchExternal(request())!!
        assertFalse(denied.drained)
        assertEquals(0, port.drainCount)
    }

    @Test fun `unaudited hooks are skipped and thrown cleanup cannot rewrite task success`() = runTest {
        val port = Port().apply { throwDrain = true }
        var calls = 0
        val unsafe = object : RunEnvHook {
            override val id = "unsafe"
            override val anchor = Anchor.BeforeDispatch
            override val order = 0
            override val gating = true
            override suspend fun engage(ctx: RunContext): EngageResult { calls++; error("must not call") }
        }
        val result = launcher(port, hooks = listOf(unsafe)).launchExternal(request())!!
        assertEquals(0, calls)
        assertTrue(result.success)
        assertFalse(result.drained)
    }
}
