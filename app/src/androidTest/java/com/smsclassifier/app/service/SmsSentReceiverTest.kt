package com.smsclassifier.app.service

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.telephony.SmsManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmsSentReceiverTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs = context.getSharedPreferences(SmsSendCallbackStore.PREFS, Context.MODE_PRIVATE)

    @Test
    fun multipartResultCompletesAfterEverySuccessfulCallback() = withAttempt { sendId ->
        deliverResult(sendId, part = 1, result = Activity.RESULT_OK)
        assertTrue(prefs.contains(sendId))
        deliverResult(sendId, part = 0, result = Activity.RESULT_OK)
        assertFalse(prefs.contains(sendId))
    }

    @Test
    fun failedPartStopsTheAttempt() = withAttempt { sendId ->
        deliverResult(sendId, part = 0, result = Activity.RESULT_OK)
        assertTrue(prefs.contains(sendId))
        deliverResult(sendId, part = 1, result = SmsManager.RESULT_ERROR_GENERIC_FAILURE)
        assertFalse(prefs.contains(sendId))
    }

    private fun withAttempt(test: (String) -> Unit) {
        val sendId = UUID.randomUUID().toString()
        SmsSendCallbackStore.start(context, sendId, System.currentTimeMillis())
        try {
            test(sendId)
        } finally {
            SmsSendCallbackStore.cancel(context, sendId)
        }
    }

    private fun deliverResult(sendId: String, part: Int, result: Int) {
        val changed = CountDownLatch(1)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == sendId) changed.countDown()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        try {
            // This fabricated token cannot match an enabled consent session.
            SmsSentReceiver.callback(context, sendId, -1L, part, 2, "test-only").send(result)
            assertTrue("SMS callback did not update attempt state", changed.await(5, TimeUnit.SECONDS))
        } finally {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
}
