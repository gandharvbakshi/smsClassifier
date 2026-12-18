package com.smsclassifier.app.classification

import android.system.Os
import android.system.OsConstants
import androidx.datastore.core.MultiProcessDataStoreFactory
import androidx.datastore.core.Serializer
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePageSizeTest {
    @Test
    fun packagedAssetsAndActiveClassificationWorkOnExpectedPages() {
        val pageSize = Os.sysconf(OsConstants._SC_PAGESIZE)
        InstrumentationRegistry.getArguments().getString("expectedPageSize")?.let {
            assertEquals("Wrong emulator page size", it.toLong(), pageSize)
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val assets = context.assets.list("").orEmpty().toSet()
        assertTrue(assets.containsAll(listOf("feature_map.json", "model_metadata.json")))
        assertTrue(assets.none { it.endsWith(".onnx") })
        val extractor = FeatureExtractor(context)
        val local = HeuristicOnlyClassifier()
        runBlocking {
            val login = extractor.extractFeatures("Your OTP for bank account login is 731542. Do not share it.", "DEMO")
            assertEquals(true, local.predict(login).isOtp)
            val chat = extractor.extractFeatures("See you at the bookshop after lunch.", "Anika")
            assertEquals(false, local.predict(chat).isOtp)
        }
    }

    @Test
    fun nativeDataStoreCounterSupportsReadAndWrite() {
        // Exercise the remaining native library in a temporary store, never user settings.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.cacheDir, "pages-${java.util.UUID.randomUUID()}")
        check(folder.mkdir())
        val byteSerializer = object : Serializer<Int> {
            override val defaultValue = 0
            override suspend fun readFrom(input: InputStream): Int = input.read()
            override suspend fun writeTo(t: Int, output: OutputStream) = output.write(t)
        }
        runBlocking {
            val job = SupervisorJob()
            try {
                withTimeout(15_000L) {
                    val store = MultiProcessDataStoreFactory.create(
                        serializer = byteSerializer,
                        scope = CoroutineScope(Dispatchers.IO + job),
                        produceFile = { File(folder, "counter.bin") }
                    )
                    assertEquals(1, store.updateData { it + 1 })
                    assertEquals(1, store.data.first())
                }
            } finally {
                job.cancelAndJoin()
                folder.deleteRecursively()
            }
        }
    }
}
