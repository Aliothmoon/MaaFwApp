package com.aliothmoon.maafw.external

import com.aliothmoon.maafw.domain.*
import kotlinx.serialization.json.*

/** Pure PI V2 projection. Nothing here writes UserConfigurationStore or accepts pipeline JSON. */
object ExternalConfiguration {
    fun snapshot(definition: ProjectDefinition, saved: UserConfiguration, request: ExternalRunRequest): UserConfiguration {
        val selected = if (request.profile.isEmpty()) {
            saved.configuration(saved.activeConfigurationId)
        } else {
            saved.configurations.firstOrNull { it.id.value == request.profile }
                ?: saved.configurations.filter { it.name == request.profile }.let {
                    require(it.size == 1) { "profile_missing_or_ambiguous" }
                    it.single()
                }
        }
        require(selected != null || (request.profile.isEmpty() && request.tasks != null)) { "profile_missing" }
        val controller = saved.activeControllerName?.let { name ->
            definition.controllers.firstOrNull { it.name == name } ?: error("unknown_controller")
        } ?: definition.controllers.first()
        val resources = definition.resourcesFor(controller)
        val resource = saved.activeResourceName?.let { name ->
            resources.firstOrNull { it.name == name } ?: error("unknown_resource")
        } ?: resources.firstOrNull() ?: error("no_resource")

        activeOptions(definition, definition.globalOptionNames, saved.globalOptionValues, controller, resource)
        activeOptions(definition, controller.optionNames, saved.controllerOptionValues[controller.name].orEmpty(), controller, resource)
        activeOptions(definition, resource.optionNames, saved.resourceOptionValues[resource.name].orEmpty(), controller, resource)

        val tasks = request.tasks?.map { name ->
            val matches = selected?.tasks.orEmpty().filter { it.taskName == name }
            require(matches.size <= 1) { "ambiguous_saved_task" }
            (matches.singleOrNull() ?: ConfiguredTask(name)).copy(enabled = true)
        } ?: selected!!.tasks.filter { it.enabled }
        require(tasks.isNotEmpty() && tasks.size <= 128) { "no_tasks" }
        // v1 options are keyed by canonical task name, not instanceId; never guess between instances.
        require(tasks.map { it.taskName }.distinct().size == tasks.size) { "duplicate_task" }
        val names = tasks.map { it.taskName }.toSet()
        require(request.options.keys.all { it in names }) { "unknown_task_options" }
        val projected = tasks.map { configured ->
            val task = definition.task(configured.taskName) ?: error("unknown_task")
            require(task.runsOn(controller) && (task.resources.isEmpty() || resource.name in task.resources)) { "inapplicable_task" }
            val incoming = request.options[task.name]?.let { it as? JsonObject ?: error("invalid_task_options") }
                ?: JsonObject(emptyMap())
            require(incoming.size <= 128) { "too_many_options" }
            val values = configured.optionValues.toMutableMap()
            incoming.forEach { (name, value) ->
                val option = definition.options[name] ?: error("unknown_option")
                values[name] = parseValue(option, value)
            }
            val active = activeOptions(definition, task.optionNames, values, controller, resource)
            require(incoming.keys.all { it in active }) { "inactive_or_unrelated_option" }
            configured.copy(optionValues = values.toMap())
        }
        val ephemeral = RunConfiguration(RunConfigurationId("external:${request.route.runId}"), "External", projected)
        return saved.copy(configurations = listOf(ephemeral), activeConfigurationId = ephemeral.id)
    }

    private fun activeOptions(
        definition: ProjectDefinition, roots: List<String>, values: Map<String, OptionValue>,
        controller: ControllerDefinition, resource: ResourceDefinition,
    ): Set<String> {
        val active = linkedSetOf<String>()
        fun visit(name: String, stack: Set<String>) {
            require(stack.size <= 32 && name !in stack) { "cyclic_or_deep_option" }
            val option = definition.options[name] ?: run {
                require(name in definition.skippedOptionNames) { "unknown_option_definition" }
                return
            }
            if (!option.applicability.matches(controller.name, resource.name)) return
            if (!active.add(name)) return
            val value = values[name] ?: when (option) {
                is OptionDefinition.Choice -> OptionValue.SingleCase(option.effectiveDefaultCase ?: error("missing_default_case"))
                is OptionDefinition.Checkbox -> OptionValue.MultipleCases(option.defaultCases)
                is OptionDefinition.Input -> null
            }
            // Never silently fall back after an active saved case disappeared in a PI update.
            value?.let { validateValue(option, it) }
            val children = when (option) {
                is OptionDefinition.Choice -> option.selectedCase(value)?.childOptionNames.orEmpty()
                is OptionDefinition.Checkbox -> option.cases.filter { it.name in option.selectedCases(value) }.flatMap { it.childOptionNames }
                is OptionDefinition.Input -> emptyList()
            }
            children.forEach { visit(it, stack + name) }
        }
        roots.forEach { visit(it, emptySet()) }
        return active
    }

    private fun parseValue(option: OptionDefinition, raw: JsonElement): OptionValue {
        val result = when (option) {
            is OptionDefinition.Choice -> OptionValue.SingleCase(ExternalRunRequest.string(raw))
            is OptionDefinition.Checkbox -> OptionValue.MultipleCases(
                (raw as? JsonArray)?.map(ExternalRunRequest::string) ?: error("invalid_checkbox")
            )
            is OptionDefinition.Input -> {
                val fields = raw as? JsonObject ?: error("invalid_input")
                OptionValue.Inputs(fields.mapValues { ExternalRunRequest.string(it.value) },
                    secretFields = option.fields.filter { it.password }.map { it.name }.toSet())
            }
        }
        validateValue(option, result)
        return result
    }

    private fun validateValue(option: OptionDefinition, value: OptionValue) {
        when (option) {
            is OptionDefinition.Choice -> {
                require(value is OptionValue.SingleCase && option.cases.any { it.name == value.case }) { "unknown_case" }
            }
            is OptionDefinition.Checkbox -> {
                require(value is OptionValue.MultipleCases) { "invalid_checkbox" }
                require(value.cases.distinct().size == value.cases.size && value.cases.all { name -> option.cases.any { it.name == name } }) { "unknown_case" }
                require(option.acceptsCount(value.cases.size)) { "invalid_checkbox_count" }
            }
            is OptionDefinition.Input -> {
                require(value is OptionValue.Inputs && value.values.keys.all { key -> option.fields.any { it.name == key } }) { "unknown_input_field" }
                // Native PI input validation / typed substitution remains in RunPlanBuilder.
            }
        }
    }
}
