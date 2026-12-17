package com.aliothmoon.maafw.external

import kotlinx.serialization.json.*

/** A capability-bearing request. Deliberately not a data class: never stringify nonce/options. */
class ExternalRunRequest private constructor(
    val route: ResultRoute,
    val profile: String,
    val tasks: List<String>?,
    val options: JsonObject,
    val timeoutSeconds: Long,
) {
    class ResultRoute(val runId: String, val nonce: String, val resultPackage: String)

    companion object {
        const val EXTRA_REQUEST = "phone_maa_request"
        const val RESULT_ACTION = "org.maafw.phone_maa.RESULT"
        const val MAX_REQUEST_BYTES = 65_536
        private val fields = setOf("version", "run_id", "nonce", "result_package", "result_action", "profile", "tasks", "options", "timeout_s")
        private val identifier = Regex("[A-Za-z0-9_.:-]{1,128}")
        private val noncePattern = Regex("[A-Za-z0-9_-]{32,128}")
        private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

        fun readObject(raw: String): JsonObject {
            require(raw.toByteArray(Charsets.UTF_8).size <= MAX_REQUEST_BYTES) { "request_too_large" }
            UniqueJsonKeys(raw).check()
            return Json.parseToJsonElement(raw) as? JsonObject ?: error("invalid_request")
        }

        /** Recover only validated routing fields so even a schema rejection can be correlated. */
        fun readRoute(json: JsonObject): ResultRoute {
            val runId = string(json["run_id"])
            val nonce = string(json["nonce"])
            val target = string(json["result_package"])
            require(identifier.matches(runId) && noncePattern.matches(nonce)) { "invalid_correlation" }
            require(target.length <= 255 && packagePattern.matches(target)) { "invalid_result_package" }
            require(string(json["result_action"]) == RESULT_ACTION) { "invalid_result_action" }
            return ResultRoute(runId, nonce, target)
        }

        fun parse(json: JsonObject): ExternalRunRequest {
            val route = readRoute(json)
            require(json.keys.all { it in fields }) { "unknown_request_field" }
            require(integer(json["version"]) == 1L) { "unsupported_version" }
            val timeout = integer(json["timeout_s"])
            require(timeout in 1L..86_400L) { "invalid_timeout" }
            val profile = string(json["profile"])
            require(profile.length <= 256) { "invalid_profile" }
            val tasks = json["tasks"]?.let { value ->
                val list = (value as? JsonArray)?.map(::string) ?: error("invalid_tasks")
                require(list.isNotEmpty() && list.size <= 128 && list.all { it.isNotBlank() && it.length <= 256 }) { "invalid_tasks" }
                require(list.distinct().size == list.size) { "duplicate_task" }
                list
            }
            val options = json["options"]?.let { it as? JsonObject ?: error("invalid_options") } ?: JsonObject(emptyMap())
            require(options.size <= 128) { "too_many_options" }
            return ExternalRunRequest(route, profile, tasks, options, timeout)
        }

        internal fun string(value: JsonElement?): String =
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("expected_string")

        private fun integer(value: JsonElement?): Long =
            (value as? JsonPrimitive)?.takeIf { !it.isString && it.content.matches(Regex("[1-9][0-9]*")) }
                ?.longOrNull ?: error("expected_integer")
    }
}
