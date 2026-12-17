package com.aliothmoon.maafw.runner

import com.aliothmoon.maafw.domain.ConfiguredTask
import com.aliothmoon.maafw.domain.ControllerDefinition
import com.aliothmoon.maafw.domain.ProjectDefinition
import com.aliothmoon.maafw.domain.ResourceDefinition
import com.aliothmoon.maafw.domain.RunConfiguration
import com.aliothmoon.maafw.domain.RunConfigurationId
import com.aliothmoon.maafw.domain.SPECIAL_TASK_NAME
import com.aliothmoon.maafw.domain.TaskDefinition
import com.aliothmoon.maafw.domain.TaskGroupDefinition
import com.aliothmoon.maafw.domain.TaskSpecialStep
import com.aliothmoon.maafw.domain.UserConfiguration
import com.aliothmoon.maafw.domain.plainLabel
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 等待步骤（倒计时 / 定时等待）在计划与线格式上的行为
 *
 * 这类条目不进 PI，只占队位；一旦编译错位或序列化丢字段，真机上表现就是「等待被当任务投递」
 */
class SpecialTaskPlanTest {

    private fun task(name: String) = TaskDefinition(
        name = name,
        entry = "E_$name",
        label = name,
        description = null,
        groups = emptyList(),
        optionNames = emptyList(),
        pipelineOverride = JsonObject(emptyMap()),
        controllers = emptyList(),
        resources = emptyList(),
        defaultCheck = true,
    )

    private val definition = ProjectDefinition(
        name = "demo",
        version = "1",
        controllers = listOf(ControllerDefinition()),
        resources = listOf(ResourceDefinition("官服", listOf("./base"))),
        tasks = listOf(task("T1"), task("T2")),
        groups = listOf(TaskGroupDefinition(name = "ungrouped", isUngrouped = true)),
        options = emptyMap(),
        templates = emptyList(),
    )

    private fun config(tasks: List<ConfiguredTask>) = UserConfiguration(
        initialized = true,
        activeResourceName = "官服",
        activeConfigurationId = RunConfigurationId("c1"),
        configurations = listOf(
            RunConfiguration(id = RunConfigurationId("c1"), name = "cfg", tasks = tasks),
        ),
    )

    private fun build(tasks: List<ConfiguredTask>): RunPlanResult =
        RunPlanBuilder.build(definition, config(tasks))

    @Test
    fun `wait steps keep queue order and never reach PI`() {
        val plan = (build(
            listOf(
                ConfiguredTask(taskName = "T1"),
                ConfiguredTask(taskName = SPECIAL_TASK_NAME, special = TaskSpecialStep.Countdown(2400)),
                ConfiguredTask(taskName = "T2"),
                ConfiguredTask(taskName = SPECIAL_TASK_NAME, special = TaskSpecialStep.WaitUntil(9 * 60)),
            ),
        ) as RunPlanResult.Success).plan

        assertEquals(4, plan.tasks.size)
        assertEquals("E_T1", plan.tasks[0].entry)
        assertNull(plan.tasks[0].wait)

        val countdown = plan.tasks[1]
        assertEquals(TaskSpecialStep.Countdown(2400), countdown.wait)
        // 空 entry 是「不要投递」的标记，MaaRunner 见 wait 就跳过 PostTask
        assertEquals("", countdown.entry)
        assertTrue(countdown.pipelineOverrides.isEmpty())

        assertEquals("E_T2", plan.tasks[2].entry)

        val until = plan.tasks[3]
        assertEquals(TaskSpecialStep.WaitUntil(540), until.wait)
        assertEquals("", until.entry)

        // 两段等待同名会撞回调 key，taskName 必须各自唯一
        assertNotEquals(countdown.taskName, until.taskName)
    }

    @Test
    fun `label map resolves each wait step to its own time`() {
        val plan = (build(
            listOf(
                ConfiguredTask(taskName = SPECIAL_TASK_NAME, special = TaskSpecialStep.Countdown(90)),
                ConfiguredTask(taskName = SPECIAL_TASK_NAME, special = TaskSpecialStep.WaitUntil(9 * 60)),
            ),
        ) as RunPlanResult.Success).plan

        val labels = plan.taskLabelMap()
        assertEquals(TaskSpecialStep.Countdown(90).plainLabel(), labels[plan.tasks[0].taskName])
        assertEquals(TaskSpecialStep.WaitUntil(540).plainLabel(), labels[plan.tasks[1].taskName])
    }

    @Test
    fun `unchecked wait step is skipped`() {
        val plan = (build(
            listOf(
                ConfiguredTask(taskName = "T1"),
                ConfiguredTask(taskName = SPECIAL_TASK_NAME, enabled = false, special = TaskSpecialStep.Countdown(60)),
            ),
        ) as RunPlanResult.Success).plan

        assertEquals(1, plan.tasks.size)
        assertEquals("E_T1", plan.tasks[0].entry)
    }

    @Test
    fun `wait-only configuration is still runnable`() {
        val result = build(listOf(ConfiguredTask(taskName = SPECIAL_TASK_NAME, special = TaskSpecialStep.Countdown(5))))
        assertTrue(result is RunPlanResult.Success)
        assertEquals(1, (result as RunPlanResult.Success).plan.tasks.size)
    }

    @Test
    fun `wire payload keeps wait fields across binder`() {
        val countdown = RuntimeTaskPayload(
            taskName = "s1",
            entry = "",
            pipelineOverrides = emptyList(),
            waitSeconds = 2400,
        )
        val until = RuntimeTaskPayload(
            taskName = "s2",
            entry = "",
            pipelineOverrides = emptyList(),
            waitUntilEpochMs = 1_800_000_000_000L,
        )
        val normal = RuntimeTaskPayload(taskName = "t", entry = "E_T1", pipelineOverrides = emptyList())

        listOf(countdown, until, normal).forEach { payload ->
            val json = runPlanWireJson.encodeToString(RuntimeTaskPayload.serializer(), payload)
            val back = runPlanWireJson.decodeFromString(RuntimeTaskPayload.serializer(), json)
            assertEquals(payload, back)
        }
        assertNull(countdown.waitUntilEpochMs)
        assertEquals(2400, countdown.waitSeconds)
        assertNull(normal.waitSeconds)
    }
}
