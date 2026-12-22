package com.aliothmoon.maafw.remote

import com.aliothmoon.maafw.maa.MaaInferenceDevice
import com.aliothmoon.maafw.maa.MaaInferenceExecutionProvider
import com.aliothmoon.maafw.maa.MaaResOption
import com.aliothmoon.maafw.runner.InferenceBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MaaRunnerInferenceTest {

    @Test
    fun `onnx backend leaves MaaResource options at framework default`() {
        val calls = mutableListOf<Pair<Int, Int>>()

        val error = configureResourceInference(InferenceBackend.ONNX) { key, value ->
            calls += key to value
            true
        }

        assertNull(error)
        assertEquals(emptyList<Pair<Int, Int>>(), calls)
    }

    @Test
    fun `ncnn backend configures execution provider NCNN and device CPU`() {
        val calls = mutableListOf<Pair<Int, Int>>()

        val error = configureResourceInference(InferenceBackend.NCNN) { key, value ->
            calls += key to value
            true
        }

        assertNull(error)
        assertEquals(
            listOf(
                MaaResOption.INFERENCE_EXECUTION_PROVIDER to MaaInferenceExecutionProvider.NCNN,
                MaaResOption.INFERENCE_DEVICE to MaaInferenceDevice.CPU,
            ),
            calls,
        )
    }

    @Test
    fun `ncnn backend returns error if setting execution provider fails`() {
        val calls = mutableListOf<Pair<Int, Int>>()

        val error = configureResourceInference(InferenceBackend.NCNN) { key, value ->
            calls += key to value
            false
        }

        assertNotNull(error)
        assertTrue(error!!.contains("InferenceExecutionProvider=NCNN"))
        assertEquals(
            listOf(MaaResOption.INFERENCE_EXECUTION_PROVIDER to MaaInferenceExecutionProvider.NCNN),
            calls,
        )
    }

    @Test
    fun `ncnn backend returns error if setting inference device fails`() {
        val calls = mutableListOf<Pair<Int, Int>>()

        val error = configureResourceInference(InferenceBackend.NCNN) { key, value ->
            calls += key to value
            key != MaaResOption.INFERENCE_DEVICE
        }

        assertNotNull(error)
        assertTrue(error!!.contains("InferenceDevice=CPU"))
        assertEquals(
            listOf(
                MaaResOption.INFERENCE_EXECUTION_PROVIDER to MaaInferenceExecutionProvider.NCNN,
                MaaResOption.INFERENCE_DEVICE to MaaInferenceDevice.CPU,
            ),
            calls,
        )
    }

    @Test
    fun `unsupported inference backend fails without touching native options`() {
        val calls = mutableListOf<Pair<Int, Int>>()

        val error = configureResourceInference("vulkan") { key, value ->
            calls += key to value
            true
        }

        assertNotNull(error)
        assertTrue(error!!.contains("unsupported inference backend"))
        assertEquals(emptyList<Pair<Int, Int>>(), calls)
    }
}
