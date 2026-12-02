package com.smsclassifier.app.util

import android.Manifest
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith

/**
 * Manual device-inspection harness: posts a representative OTP notification so
 * QA can inspect the expanded layout, copy button, and warning visibility.
 */
@RunWith(AndroidJUnit4::class)
class NotificationHelperSmokeTest {

    @Test
    fun postRepresentativeOtpNotification_forInspection() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS
            )
        }

        NotificationHelper.showNewMessageNotification(
            context = context,
            messageId = 910_001L,
            sender = "VM-SBIOTP",
            body = "Your OTP is 482917 for SBI UPI login. Do not share it with anyone.",
            threadId = 91_000L
        )

        val manager = context.getSystemService(NotificationManager::class.java)
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        var posted = manager.activeNotifications.firstOrNull { it.id == 910_001 }
        while (posted == null && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(50L)
            posted = manager.activeNotifications.firstOrNull { it.id == 910_001 }
        }
        assertNotNull(posted)
        assertNull(posted?.notification?.extras?.getCharSequence("android.subText"))
        assertTrue(
            posted?.notification?.extras
                ?.getCharSequence("android.text")
                ?.contains("UPI payment OTP") == true
        )
        assertTrue(
            posted?.notification?.extras
                ?.getCharSequence("android.title")
                ?.contains("UPI payment OTP") == true
        )
        val actionTitles = posted?.notification?.actions.orEmpty().map { it.title.toString() }
        assertEquals(1, actionTitles.count { it == "Copy OTP" })
        assertFalse(actionTitles.any { it == "Open" })
        assertFalse(manager.activeNotifications.any { it.id == 0 })
    }
}

@RunWith(AndroidJUnit4::class)
class NotificationOtpCopyActionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun realCopyOtpActionCopiesCodeAndDismissesNotification() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        rule.setContent { Text("Synthetic OTP clipboard test") }
        rule.waitForIdle()
        val manager = context.getSystemService(NotificationManager::class.java)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        var previousClip: ClipData? = null
        rule.runOnIdle {
            previousClip = clipboard.primaryClip
            clipboard.setPrimaryClip(ClipData.newPlainText("Test", "Before synthetic OTP copy"))
        }
        val id = 910_002
        val expectedOtp = "753194"
        try {
            NotificationHelper.showNewMessageNotification(
                context = context,
                messageId = id.toLong(),
                sender = "VM-SBIOTP",
                body = "Your OTP is $expectedOtp for SBI UPI login. Do not share it with anyone.",
                threadId = 91_002L
            )
            rule.waitUntil(5_000) { manager.activeNotifications.any { it.id == id } }
            val notification = manager.activeNotifications.single { it.id == id }.notification
            val action = notification.actions.orEmpty().single { it.title.toString() == "Copy OTP" }
            // Exercise the real posted PendingIntent rather than calling the receiver directly.
            action.actionIntent.send()
            rule.waitUntil(5_000) {
                var copied: String? = null
                instrumentation.runOnMainSync {
                    copied = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                }
                copied == expectedOtp && manager.activeNotifications.none { it.id == id }
            }
            rule.runOnIdle {
                assertEquals(expectedOtp, clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString())
            }
            assertFalse(manager.activeNotifications.any { it.id == id })
        } finally {
            manager.cancel(id)
            // The summary is only relevant while at least two SMS children remain.
            if (manager.activeNotifications.count { it.id != 0 && it.notification.group == "sms_group" } < 2) {
                manager.cancel(0)
            }
            rule.runOnIdle {
                val clip = previousClip
                if (clip != null) clipboard.setPrimaryClip(clip)
                else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) clipboard.clearPrimaryClip()
                else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }
}
