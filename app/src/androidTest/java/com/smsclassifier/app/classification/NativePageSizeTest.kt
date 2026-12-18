package com.smsclassifier.app.classification

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.TensorInfo
import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePageSizeTest {
    @Test
    fun loadAndRunAllPackagedModels() {
        val pageSize = Os.sysconf(OsConstants._SC_PAGESIZE)
        InstrumentationRegistry.getArguments().getString("expectedPageSize")?.let {
            assertEquals("Wrong emulator page size", it.toLong(), pageSize)
        }
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        val env = OrtEnvironment.getEnvironment()
        for (model in listOf("model_intent.onnx", "model_isotp.onnx", "model_phishing.onnx")) {
            val bytes = assets.open(model).use { it.readBytes() }
            env.createSession(bytes).use { session ->
                val input = session.inputInfo.entries.single()
                val shape = (input.value.info as TensorInfo).shape
                assertEquals(2, shape.size)
                val width = shape[1].toInt()
                assertTrue("Invalid input for $model", width > 0)
                OnnxTensor.createTensor(env, arrayOf(FloatArray(width))).use { tensor ->
                    session.run(mapOf(input.key to tensor)).use { result ->
                        assertTrue("Missing result for $model on $pageSize", result.size() > 0)
                    }
                }
            }
        }
    }
}
