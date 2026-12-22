package com.aliothmoon.maafw.gradle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PiAssetsValidatorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeFile(root: File, rel: String, content: String = "{}") {
        val file = File(root, rel)
        file.parentFile.mkdirs()
        file.writeText(content)
    }

    @Test
    fun `a synced PI with all declared resource and Adb attach_resource_path directories passes`() {
        val pi = tmp.newFolder("pi")
        writeFile(
            pi,
            "interface.json",
            """
            {
                // JSONC comments and trailing commas are allowed in PI V2
                "interface_version": 2,
                "resource": [
                    { "name": "Official", "path": ["./resource"] },
                    { "name": "DesktopOnly", "controller": ["CloudWeb"], "path": ["./resource_desktop"] },
                ],
                "controller": [
                    {
                        "name": "ADB",
                        "type": "Adb",
                        "attach_resource_path": ["./resource_adb"],
                    },
                    {
                        "name": "CloudADB",
                        "type": "Adb",
                        "attach_resource_path": ["./resource_adb", "./resource_cloud", "./resource_cloud_adb"],
                    },
                    {
                        "name": "CloudWeb",
                        "type": "Win32",
                        "attach_resource_path": ["./resource_cloud_web"],
                    },
                ],
            }
            """.trimIndent(),
        )
        writeFile(pi, "resource/pipeline/main.json")
        writeFile(pi, "resource_adb/pipeline/adb.json")
        writeFile(pi, "resource_cloud/pipeline/cloud.json")
        writeFile(pi, "resource_cloud_adb/image/btn.png", "png")

        assertEquals(emptyList<String>(), verifySyncedPiAssets(pi))
    }

    @Test
    fun `an Adb controller whose attach_resource_path was omitted by include fails naming the controller and path`() {
        val pi = tmp.newFolder("pi")
        writeFile(
            pi,
            "interface.json",
            """
            {
                "interface_version": 2,
                "resource": [{ "name": "Official", "path": ["./resource"] }],
                "controller": [
                    {
                        "name": "CloudADB",
                        "type": "Adb",
                        "attach_resource_path": ["./resource_adb", "./resource_cloud_adb"]
                    }
                ]
            }
            """.trimIndent(),
        )
        writeFile(pi, "resource/pipeline/main.json")
        writeFile(pi, "resource_adb/pipeline/adb.json")

        val problems = verifySyncedPiAssets(pi)
        assertEquals(
            listOf("""controller "CloudADB" (Adb): attach_resource_path "resource_cloud_adb" is missing"""),
            problems,
        )
    }

    @Test
    fun `an empty directory is rejected because packPiArchive drops empty dirs`() {
        val pi = tmp.newFolder("pi")
        writeFile(
            pi,
            "interface.json",
            """
            {
                "interface_version": 2,
                "resource": [{ "name": "Official", "path": ["./resource"] }]
            }
            """.trimIndent(),
        )
        File(pi, "resource/empty_subdir").mkdirs()

        val problems = verifySyncedPiAssets(pi)
        assertEquals(
            listOf("""resource "Official": path "resource" contains no files"""),
            problems,
        )
    }

    @Test
    fun `a missing interface json or escaping path is rejected`() {
        val emptyPi = tmp.newFolder("empty")
        assertEquals(listOf("interface.json is missing"), verifySyncedPiAssets(emptyPi))

        val escapingPi = tmp.newFolder("escaping")
        writeFile(
            escapingPi,
            "interface.json",
            """
            {
                "interface_version": 2,
                "resource": [{ "name": "Bad", "path": ["../outside"] }]
            }
            """.trimIndent(),
        )
        val problems = verifySyncedPiAssets(escapingPi)
        assertEquals(1, problems.size)
        assertTrue(problems.single().contains("escapes the PI root"))
    }

    @Test
    fun `ncnn mode accepts template-only PI and complete OCR and NN model sets`() {
        val pi = tmp.newFolder("pi-ncnn-ok")
        writeFile(
            pi,
            "interface.json",
            """{ "interface_version": 2, "resource": [{ "name": "Official", "path": ["./resource"] }] }""",
        )
        writeFile(pi, "resource/pipeline/main.json")
        assertEquals(emptyList<String>(), verifySyncedPiAssets(pi, inferenceBackend = INFERENCE_BACKEND_NCNN))

        writeFile(pi, "resource/model/ocr/det.ncnn.param", "param")
        writeFile(pi, "resource/model/ocr/det.ncnn.bin", "bin")
        writeFile(pi, "resource/model/ocr/det.ncnn.json", """{"options":{"use_fp16_storage":true}}""")
        writeFile(pi, "resource/model/ocr/rec.ncnn.param", "param")
        writeFile(pi, "resource/model/ocr/rec.ncnn.bin", "bin")
        writeFile(pi, "resource/model/ocr/keys.txt", "a\nb\n")

        writeFile(pi, "resource/model/detect/yolo.ncnn.param", "param")
        writeFile(pi, "resource/model/detect/yolo.ncnn.bin", "bin")
        writeFile(pi, "resource/model/detect/yolo.ncnn.json", """{"input_shape":[1,3,640,640]}""")

        assertEquals(emptyList<String>(), verifySyncedPiAssets(pi, inferenceBackend = INFERENCE_BACKEND_NCNN))
    }

    @Test
    fun `ncnn mode rejects incomplete OCR set and invalid NN json`() {
        val pi = tmp.newFolder("pi-ncnn-broken")
        writeFile(
            pi,
            "interface.json",
            """{ "interface_version": 2, "resource": [{ "name": "Official", "path": ["./resource"] }] }""",
        )
        writeFile(pi, "resource/model/ocr/det.ncnn.param", "param")
        writeFile(pi, "resource/model/ocr/det.ncnn.bin", "bin")
        writeFile(pi, "resource/model/ocr/rec.ncnn.param", "param")
        // missing rec.ncnn.bin and keys.txt

        writeFile(pi, "resource/model/detect/cls.ncnn.param", "param")
        writeFile(pi, "resource/model/detect/cls.ncnn.bin", "bin")
        // missing cls.ncnn.json

        writeFile(pi, "resource/model/detect/bad_batch.ncnn.param", "param")
        writeFile(pi, "resource/model/detect/bad_batch.ncnn.bin", "bin")
        writeFile(pi, "resource/model/detect/bad_batch.ncnn.json", """{"input_shape":[2,3,224,224]}""")

        val problems = verifySyncedPiAssets(pi, inferenceBackend = INFERENCE_BACKEND_NCNN)
        assertTrue(problems.any { it.contains("""missing "rec.ncnn.bin"""") })
        assertTrue(problems.any { it.contains("""missing "keys.txt"""") })
        assertTrue(problems.any { it.contains("""missing "cls.ncnn.json"""") })
        assertTrue(problems.any { it.contains("batch size 1") })
    }

    @Test
    fun `source model parity catches missing NCNN or ONNX conversions while respecting profile excludes`() {
        val source = tmp.newFolder("src-pi")
        val synced = tmp.newFolder("synced-pi")
        val interfaceJson = """{ "interface_version": 2, "resource": [{ "name": "Official", "path": ["./resource"] }] }"""
        writeFile(source, "interface.json", interfaceJson)
        writeFile(source, "resource/pipeline/main.json")
        writeFile(source, "resource/model/ocr/det.onnx", "onnx")
        writeFile(source, "resource/model/ocr/rec.onnx", "onnx")
        writeFile(source, "resource/model/unused/legacy.onnx", "onnx")

        writeFile(synced, "interface.json", interfaceJson)
        writeFile(synced, "resource/pipeline/main.json")

        val ncnnProblems = verifySyncedPiAssets(
            piRoot = synced,
            inferenceBackend = INFERENCE_BACKEND_NCNN,
            sourcePiRoot = source,
            includePatterns = listOf("interface.json", "resource/**"),
            excludePatterns = listOf("resource/model/unused/**"),
        )
        assertEquals(2, ncnnProblems.size)
        assertTrue(ncnnProblems.any { it.contains("resource/model/ocr/det.ncnn.param") })
        assertTrue(ncnnProblems.any { it.contains("resource/model/ocr/rec.ncnn.param") })

        // Reverse check: onnx mode catches NCNN-only source models
        val ncnnOnlySource = tmp.newFolder("src-ncnn-only")
        val onnxSynced = tmp.newFolder("synced-onnx")
        writeFile(ncnnOnlySource, "interface.json", interfaceJson)
        writeFile(ncnnOnlySource, "resource/model/ocr/det.ncnn.param", "param")
        writeFile(onnxSynced, "interface.json", interfaceJson)
        writeFile(onnxSynced, "resource/pipeline/main.json")

        val onnxProblems = verifySyncedPiAssets(
            piRoot = onnxSynced,
            inferenceBackend = INFERENCE_BACKEND_ONNX,
            sourcePiRoot = ncnnOnlySource,
            includePatterns = listOf("interface.json", "resource/**"),
        )
        assertEquals(1, onnxProblems.size)
        assertTrue(onnxProblems.single().contains("resource/model/ocr/det.onnx"))
    }
}
