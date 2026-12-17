package com.aliothmoon.maafw.external

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/** kotlinx JSON keeps the last duplicate key. Reject ambiguity (including escaped keys) beforehand. */
internal class UniqueJsonKeys(private val source: String) {
    private var pos = 0

    fun check() {
        value(0)
        whitespace()
        require(pos == source.length) { "invalid_json" }
    }

    private fun whitespace() {
        while (pos < source.length && source[pos] in " \r\n\t") pos++
    }

    private fun take(): Char {
        require(pos < source.length) { "invalid_json" }
        return source[pos++]
    }

    private fun string(): String {
        val start = pos
        require(take() == '"') { "invalid_json" }
        while (true) {
            when (take()) {
                '\\' -> take()
                '"' -> return (Json.parseToJsonElement(source.substring(start, pos)) as JsonPrimitive).content
            }
        }
    }

    private fun value(depth: Int) {
        require(depth <= 32) { "json_too_deep" }
        whitespace()
        require(pos < source.length) { "invalid_json" }
        when (source[pos]) {
            '{' -> {
                pos++
                val keys = HashSet<String>()
                whitespace()
                if (pos < source.length && source[pos] == '}') { pos++; return }
                while (true) {
                    whitespace()
                    require(keys.add(string())) { "duplicate_json_key" }
                    whitespace()
                    require(take() == ':') { "invalid_json" }
                    value(depth + 1)
                    whitespace()
                    when (take()) {
                        '}' -> return
                        ',' -> Unit
                        else -> error("invalid_json")
                    }
                }
            }
            '[' -> {
                pos++
                whitespace()
                if (pos < source.length && source[pos] == ']') { pos++; return }
                while (true) {
                    value(depth + 1)
                    whitespace()
                    when (take()) {
                        ']' -> return
                        ',' -> Unit
                        else -> error("invalid_json")
                    }
                }
            }
            '"' -> string()
            else -> {
                val start = pos
                while (pos < source.length && source[pos] !in " \r\n\t,]}") pos++
                require(pos > start) { "invalid_json" }
                // Number/boolean/null grammar is validated by the actual JSON parser afterwards.
            }
        }
    }
}
