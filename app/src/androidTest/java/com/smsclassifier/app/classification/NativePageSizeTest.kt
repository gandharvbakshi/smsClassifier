package com.smsclassifier.app.classification

import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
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
            assertTrue(local.predict(chat).isOtp != true)
        }
    }
}
