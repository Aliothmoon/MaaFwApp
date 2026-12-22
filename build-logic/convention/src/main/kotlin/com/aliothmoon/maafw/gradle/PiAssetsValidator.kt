package com.aliothmoon.maafw.gradle

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File

/**
 * Lenient JSONC reader matching PiParser on the app side: upstream PIs routinely use comments and
 * trailing commas in interface.json
 */
@OptIn(ExperimentalSerializationApi::class)
private val piInterfaceJson = Json {
    ignoreUnknownKeys = true
    allowComments = true
    allowTrailingComma = true
}

private val ALWAYS_EXCLUDED_PATTERNS = listOf(".git/**", "node_modules/**", ".venv/**", "__pycache__/**")

private const val NCNN_PARAM_SUFFIX = ".ncnn.param"
private const val NCNN_BIN_SUFFIX = ".ncnn.bin"
private const val NCNN_JSON_SUFFIX = ".ncnn.json"
private const val ONNX_SUFFIX = ".onnx"
private val OCR_STEMS = setOf("det", "rec")

/**
 * Model file globs stripped during `syncPiAssets` so each packaged APK carries only the chosen
 * inference backend's weights.
 */
internal fun excludedModelGlobsFor(inferenceBackend: String): List<String> = when (inferenceBackend) {
    INFERENCE_BACKEND_NCNN -> listOf("**/*.onnx")
    INFERENCE_BACKEND_ONNX -> listOf("**/*.ncnn.param", "**/*.ncnn.bin", "**/*.ncnn.json")
    else -> throw IllegalArgumentException("unsupported inference backend: $inferenceBackend")
}

/**
 * Checks that every resource directory Android can pass to `MaaResourcePostBundle` actually made it
 * into the synced PI tree with at least one file, and that model assets match [inferenceBackend].
 *
 * A profile that narrows `include` away from `resource_*&#47;**` (to keep desktop-only overlays out of
 * the APK) otherwise ships a clean build whose missing directory only surfaces on a device when the
 * user selects that resource or Adb controller and `prepare()` aborts. Empty directories count as
 * missing too because `packPiArchive` sets `includeEmptyDirs = false`.
 */
internal fun verifySyncedPiAssets(
    piRoot: File,
    inferenceBackend: String = INFERENCE_BACKEND_ONNX,
    sourcePiRoot: File? = null,
    includePatterns: List<String> = emptyList(),
    excludePatterns: List<String> = emptyList(),
): List<String> {
    val interfaceFile = File(piRoot, "interface.json")
    if (!interfaceFile.isFile) {
        return listOf("interface.json is missing")
    }

    val root = try {
        piInterfaceJson.parseToJsonElement(interfaceFile.readText()).jsonObject
    } catch (e: Exception) {
        return listOf("interface.json is not a valid JSON object: ${e.message}")
    }

    val problems = mutableListOf<String>()
    val validResourceRelDirs = linkedSetOf<String>()

    // Android only drives Adb controllers (see ProjectLoader.resolveControllers); Win32/Linux/MacOS/PlayCover
    // overlays and resources scoped exclusively to non-Adb controllers are expected to be excluded by profiles
    // that trim desktop assets
    val controllers = (root["controller"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    val adbControllers = controllers.filter { it.string("type")?.equals("Adb", ignoreCase = true) == true }
    val adbControllerNames = adbControllers.mapNotNull { it.string("name") }.toSet()

    val resources = (root["resource"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    if (resources.isNotEmpty()) {
        resources.forEachIndexed { index, obj ->
            val supportedControllers = obj.stringList("controller")
            if (supportedControllers.isNotEmpty() && controllers.isNotEmpty() &&
                supportedControllers.none { it in adbControllerNames }
            ) {
                return@forEachIndexed
            }
            val name = obj.string("name") ?: "#$index"
            obj.stringList("path").forEach { rawPath ->
                val resolved = resolveResourceDir(piRoot, rawPath)
                if (resolved.problem != null) {
                    problems += """resource "$name": path "${rawPath.removePrefix("./")}" ${resolved.problem}"""
                } else if (resolved.relativePath != null) {
                    validResourceRelDirs += resolved.relativePath
                }
            }
        }
    } else {
        // ProjectLoader.deriveResources falls back to subdirectories of resource/ when resource[] is omitted
        val resolved = resolveResourceDir(piRoot, "resource")
        if (resolved.problem != null) {
            problems += """resource/ ${resolved.problem} (interface.json declares no resource[])"""
        } else if (resolved.relativePath != null) {
            validResourceRelDirs += resolved.relativePath
        }
    }

    adbControllers.forEachIndexed { index, obj ->
        val name = obj.string("name") ?: "#$index"
        obj.stringList("attach_resource_path").forEach { rawPath ->
            val resolved = resolveResourceDir(piRoot, rawPath)
            if (resolved.problem != null) {
                problems += """controller "$name" (Adb): attach_resource_path "${rawPath.removePrefix("./")}" ${resolved.problem}"""
            } else if (resolved.relativePath != null) {
                validResourceRelDirs += resolved.relativePath
            }
        }
    }

    if (inferenceBackend == INFERENCE_BACKEND_NCNN) {
        validResourceRelDirs.forEach { relDir ->
            problems += verifyNcnnModelsInDir(piRoot, File(piRoot, relDir))
        }
    }

    if (sourcePiRoot != null) {
        val filter = ProfilePathFilter(includePatterns, excludePatterns)
        validResourceRelDirs.forEach { relDir ->
            problems += verifySourceModelParity(
                piRoot = piRoot,
                sourcePiRoot = sourcePiRoot,
                resourceRelDir = relDir,
                inferenceBackend = inferenceBackend,
                filter = filter,
            )
        }
    }

    return problems
}

private data class ResolvedResourceDir(
    val relativePath: String? = null,
    val problem: String? = null,
)

private fun resolveResourceDir(piRoot: File, rawPath: String): ResolvedResourceDir {
    val normalized = rawPath.removePrefix("./")
    if (normalized.isBlank() || File(normalized).isAbsolute) {
        return ResolvedResourceDir(problem = "is not a relative path inside the PI root")
    }
    val rootNorm = piRoot.toPath().toAbsolutePath().normalize()
    val targetNorm = rootNorm.resolve(normalized).normalize()
    if (!targetNorm.startsWith(rootNorm) || targetNorm == rootNorm) {
        return ResolvedResourceDir(problem = "escapes the PI root")
    }
    val dir = targetNorm.toFile()
    if (!dir.isDirectory) {
        return ResolvedResourceDir(problem = "is missing")
    }
    if (dir.walkTopDown().none { it.isFile }) {
        return ResolvedResourceDir(problem = "contains no files")
    }
    return ResolvedResourceDir(relativePath = rootNorm.relativize(targetNorm).toString().replace('\\', '/'))
}

/**
 * Validates every NCNN model file set under [resourceDir]:
 * - OCR directories (containing any `det.ncnn.*` or `rec.ncnn.*`): require `det.ncnn.param`,
 *   `det.ncnn.bin`, `rec.ncnn.param`, `rec.ncnn.bin`, and `keys.txt`; optional `det.ncnn.json` /
 *   `rec.ncnn.json` must be valid JSON objects.
 * - Non-OCR neural network models: require `<stem>.ncnn.param`, `<stem>.ncnn.bin`, and
 *   `<stem>.ncnn.json`, where `<stem>.ncnn.json` specifies a 4-element positive NCHW `input_shape`
 *   with batch size 1.
 */
private fun verifyNcnnModelsInDir(piRoot: File, resourceDir: File): List<String> {
    val problems = mutableListOf<String>()
    val dirs = resourceDir.walkTopDown().filter { it.isDirectory }.sortedBy { it.invariantSeparatorsPath }
    for (dir in dirs) {
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        if (files.isEmpty()) continue
        val fileNames = files.mapTo(mutableSetOf()) { it.name }
        val stems = linkedSetOf<String>()
        for (name in fileNames.sorted()) {
            ncnnStemOf(name)?.let { stems += it }
        }
        if (stems.isEmpty()) continue

        val relDir = dir.relativeTo(piRoot).invariantSeparatorsPath
        val isOcrDir = stems.any { it in OCR_STEMS }
        if (isOcrDir) {
            val requiredOcrFiles = listOf(
                "det$NCNN_PARAM_SUFFIX",
                "det$NCNN_BIN_SUFFIX",
                "rec$NCNN_PARAM_SUFFIX",
                "rec$NCNN_BIN_SUFFIX",
                "keys.txt",
            )
            requiredOcrFiles.filterNot(fileNames::contains).forEach { missing ->
                problems += """NCNN OCR model in "$relDir" is missing "$missing""""
            }
            listOf("det$NCNN_JSON_SUFFIX", "rec$NCNN_JSON_SUFFIX")
                .filter(fileNames::contains)
                .forEach { jsonName ->
                    validateNcnnJson(File(dir, jsonName), "$relDir/$jsonName", requireInputShape = false)?.let {
                        problems += it
                    }
                }
        }

        val nonOcrStems = if (isOcrDir) stems.filterNot { it in OCR_STEMS } else stems.toList()
        for (stem in nonOcrStems) {
            val required = listOf("$stem$NCNN_PARAM_SUFFIX", "$stem$NCNN_BIN_SUFFIX", "$stem$NCNN_JSON_SUFFIX")
            required.filterNot(fileNames::contains).forEach { missing ->
                problems += """NCNN model "$relDir/$stem" is missing "$missing""""
            }
            val jsonName = "$stem$NCNN_JSON_SUFFIX"
            if (jsonName in fileNames) {
                validateNcnnJson(File(dir, jsonName), "$relDir/$jsonName", requireInputShape = true)?.let {
                    problems += it
                }
            }
        }
    }
    return problems
}

private fun validateNcnnJson(file: File, relPath: String, requireInputShape: Boolean): String? {
    val obj = try {
        Json.parseToJsonElement(file.readText()) as? JsonObject
            ?: return """NCNN config "$relPath" must be a JSON object"""
    } catch (e: Exception) {
        return """NCNN config "$relPath" is not valid JSON: ${e.message}"""
    }
    if (!requireInputShape) return null

    val shape = obj["input_shape"] as? JsonArray
        ?: return """NCNN config "$relPath" is missing required "input_shape" array"""
    if (shape.size != 4) {
        return """NCNN config "$relPath" has invalid "input_shape" (expected 4-element NCHW array, got ${shape.size})"""
    }
    val dims = shape.map { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.intOrNull }
    if (dims.any { it == null || it <= 0 }) {
        return """NCNN config "$relPath" has non-positive or non-integer values in "input_shape""""
    }
    if (dims[0] != 1) {
        return """NCNN config "$relPath" must have batch size 1 in "input_shape", got ${dims[0]}"""
    }
    return null
}

/**
 * Ensures models present in the source PI tree (and not excluded by the profile) have matching
 * converted models for the selected [inferenceBackend] in the synced tree.
 */
private fun verifySourceModelParity(
    piRoot: File,
    sourcePiRoot: File,
    resourceRelDir: String,
    inferenceBackend: String,
    filter: ProfilePathFilter,
): List<String> {
    val sourceDir = File(sourcePiRoot, resourceRelDir)
    if (!sourceDir.isDirectory) return emptyList()

    val problems = mutableListOf<String>()
    val sourceFiles = sourceDir.walkTopDown()
        .filter { it.isFile }
        .sortedBy { it.invariantSeparatorsPath }

    for (file in sourceFiles) {
        val relPath = file.relativeTo(sourcePiRoot).invariantSeparatorsPath
        if (!filter.matches(relPath)) continue

        when (inferenceBackend) {
            INFERENCE_BACKEND_NCNN -> {
                if (!relPath.endsWith(ONNX_SUFFIX)) continue
                val expectedParam = relPath.removeSuffix(ONNX_SUFFIX) + NCNN_PARAM_SUFFIX
                if (!File(piRoot, expectedParam).isFile) {
                    problems += """missing NCNN model "$expectedParam" for source ONNX model "$relPath""""
                }
            }

            INFERENCE_BACKEND_ONNX -> {
                if (!relPath.endsWith(NCNN_PARAM_SUFFIX)) continue
                val expectedOnnx = relPath.removeSuffix(NCNN_PARAM_SUFFIX) + ONNX_SUFFIX
                if (!File(piRoot, expectedOnnx).isFile) {
                    problems += """missing ONNX model "$expectedOnnx" for source NCNN model "$relPath""""
                }
            }
        }
    }
    return problems
}

private fun ncnnStemOf(fileName: String): String? = when {
    fileName.endsWith(NCNN_PARAM_SUFFIX) -> fileName.removeSuffix(NCNN_PARAM_SUFFIX).takeIf(String::isNotEmpty)
    fileName.endsWith(NCNN_BIN_SUFFIX) -> fileName.removeSuffix(NCNN_BIN_SUFFIX).takeIf(String::isNotEmpty)
    fileName.endsWith(NCNN_JSON_SUFFIX) -> fileName.removeSuffix(NCNN_JSON_SUFFIX).takeIf(String::isNotEmpty)
    else -> null
}

private class ProfilePathFilter(
    includePatterns: List<String>,
    excludePatterns: List<String>,
) {
    private val includes = includePatterns.map(::antGlobToRegex)
    private val excludes = (excludePatterns + ALWAYS_EXCLUDED_PATTERNS).map(::antGlobToRegex)

    fun matches(relativePath: String): Boolean {
        val normalized = relativePath.replace('\\', '/').trimStart('/')
        if (includes.isNotEmpty() && includes.none { it.matches(normalized) }) return false
        return excludes.none { it.matches(normalized) }
    }
}

/**
 * Ant-style glob matcher matching Gradle CopySpec `include`/`exclude` semantics (`**`, `*`, `?`).
 */
internal fun antGlobToRegex(glob: String): Regex {
    val normalized = glob.replace('\\', '/').trimStart('/')
    val out = StringBuilder("^")
    var i = 0
    while (i < normalized.length) {
        when {
            normalized.startsWith("**/", i) -> {
                out.append("(?:.*/)?")
                i += 3
            }

            normalized.startsWith("/**", i) && i + 3 == normalized.length -> {
                out.append("(?:/.*)?")
                i += 3
            }

            normalized.startsWith("**", i) -> {
                out.append(".*")
                i += 2
            }

            normalized[i] == '*' -> {
                out.append("[^/]*")
                i++
            }

            normalized[i] == '?' -> {
                out.append("[^/]")
                i++
            }

            else -> {
                val ch = normalized[i]
                if (ch in "\\^$.|+()[]{}") out.append('\\')
                out.append(ch)
                i++
            }
        }
    }
    out.append("$")
    return Regex(out.toString())
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.stringList(key: String): List<String> = when (val value = this[key]) {
    is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    is JsonPrimitive -> value.contentOrNull?.let(::listOf).orEmpty()
    else -> emptyList()
}
