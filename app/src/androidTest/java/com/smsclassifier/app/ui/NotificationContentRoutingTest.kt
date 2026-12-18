package com.smsclassifier.app.ui

import android.content.Intent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.MainActivity
import com.smsclassifier.app.data.AppDatabase
import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.util.NotificationHelper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Run on a disposable test install: onboarding is marked seen for navigation. */
@RunWith(AndroidJUnit4::class)
class NotificationContentRoutingTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun explicitReplyAlsoWaitsForColdStartGraphAndFocusesComposer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dao = AppDatabase.getDatabase(context).messageDao()
        val message = MessageEntity(id = 940_211L, sender = "+14155550942", body = "Synthetic explicit reply notification", ts = 1L, threadId = 940_211L)
        runBlocking {
            AppContainer.consentManager.markOnboardingConsentSeen()
            dao.insert(message)
        }
        val launch = NotificationHelper.messageContentIntent(context, message.id).apply {
            action = NotificationHelper.ACTION_REPLY
            removeExtra(NotificationHelper.EXTRA_OPEN_MESSAGE_ID)
            putExtra(NotificationHelper.EXTRA_REPLY_MESSAGE_ID, message.id)
        }
        try {
            ActivityScenario.launch<MainActivity>(launch).use {
                waitForText(message.body)
                rule.onNodeWithContentDescription("Message").assertIsDisplayed().assertIsFocused()
            }
        } finally {
            runBlocking { dao.delete(message.id) }
        }
    }

    @Test fun coldWarmRepeatedAndRecreatedContentTapsResolveCurrentMessage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dao = AppDatabase.getDatabase(context).messageDao()
        val base = 940_201L
        val phone = MessageEntity(id = base, sender = "+14155550941", body = "Synthetic personal notification", ts = 1L, threadId = base)
        val otp = phone.copy(id = base + 1, threadId = base + 1, body = "Your OTP is 482917. Do not share it with anyone.")
        val flagged = phone.copy(id = base + 2, threadId = base + 2, body = "Synthetic flagged notification", isPhishing = true, phishScore = 0.8f)
        runBlocking {
            AppContainer.consentManager.markOnboardingConsentSeen()
            listOf(phone, otp, flagged).forEach { dao.insert(it) }
        }
        val launch = NotificationHelper.messageContentIntent(context, phone.id)
        assertFalse(launch.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0)
        assertTrue(launch.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        try {
            val scenario = ActivityScenario.launch<MainActivity>(launch)
            try {
                waitForText(phone.body)
                rule.onNodeWithContentDescription("Message").assertIsDisplayed().assertIsNotFocused()
                    .performTextInput("Preserved draft")

                // A repeat tap must retain the same activity and its draft.
                var original: MainActivity? = null
                scenario.onActivity { original = it; it.startActivity(NotificationHelper.messageContentIntent(context, phone.id)) }
                rule.waitForIdle()
                scenario.onActivity { assertTrue("Warm tap replaced the activity", original === it) }
                rule.onNodeWithContentDescription("Message").assertTextEquals("Preserved draft")

                rule.onNodeWithTag("bulk-select").performClick()
                rule.onNodeWithContentDescription("Message").assertDoesNotExist()
                scenario.onActivity { it.startActivity(NotificationHelper.messageContentIntent(context, phone.id)) }
                rule.waitUntil(5_000) {
                    rule.onAllNodesWithText("Preserved draft").fetchSemanticsNodes().isNotEmpty()
                }
                rule.onNodeWithContentDescription("Message").assertIsDisplayed().assertTextEquals("Preserved draft")

                scenario.onActivity { it.startActivity(NotificationHelper.messageContentIntent(context, otp.id)) }
                waitForText(otp.body)
                rule.onNodeWithTag("detail-scroll").assertExists()

                // Risk may change after the notification was posted; read it at tap time.
                val staleIntent = NotificationHelper.messageContentIntent(context, phone.id)
                runBlocking { dao.update(phone.copy(phishScore = 0.4f)) }
                scenario.onActivity { it.startActivity(staleIntent) }
                waitForText(phone.body)
                rule.onNodeWithTag("detail-scroll").assertExists()
                rule.onNodeWithTag("detail-reply").assertExists()
                android.util.Log.i("NotifRouteTest", "Recreating after the risk update")
                scenario.recreate()
                android.util.Log.i("NotifRouteTest", "Recreation returned")
                waitForText(phone.body)
                rule.onNodeWithTag("detail-scroll").assertExists()

                android.util.Log.i("NotifRouteTest", "Restored detail verified")
                scenario.onActivity { it.startActivity(NotificationHelper.messageContentIntent(context, flagged.id)) }
                waitForText(flagged.body)
                rule.onNodeWithTag("detail-scroll").assertExists()
                rule.onNodeWithTag("detail-reply").assertExists()
                android.util.Log.i("NotifRouteTest", "Final detail verified")
            } finally {
                // AndroidX tracks lifecycle callbacks against the launch Intent's
                // filter identity. Warm notifications replace Activity.intent with
                // a different data URI; restore it before close tracks DESTROYED.
                try {
                    scenario.onActivity { it.intent = Intent(launch) }
                } finally {
                    android.util.Log.i("NotifRouteTest", "Closing activity")
                    scenario.close()
                    android.util.Log.i("NotifRouteTest", "Activity closed")
                }
            }
        } finally {
            runBlocking { listOf(phone, otp, flagged).forEach { dao.delete(it.id) } }
        }
    }

    @Test fun pausedTapRechecksRiskOnResumeAndSurvivesRecreation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dao = AppDatabase.getDatabase(context).messageDao()
        val original = MessageEntity(
            id = 940_221L, threadId = 940_221L, sender = "+14155550943",
            body = "Synthetic conversation before pause", ts = 1L
        )
        val incoming = original.copy(
            id = 940_222L, threadId = 940_222L, sender = "+14155550944",
            body = "Synthetic message classified while paused"
        )
        runBlocking {
            AppContainer.consentManager.markOnboardingConsentSeen()
            dao.insert(original)
            dao.insert(incoming)
        }
        val launch = NotificationHelper.messageContentIntent(context, original.id)
        try {
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                waitForText(original.body)
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.onActivity { activity ->
                    instrumentation.callActivityOnNewIntent(
                        activity,
                        NotificationHelper.messageContentIntent(context, incoming.id)
                    )
                    // Preserve ActivityScenario's launch identity for lifecycle tracking.
                    activity.intent = Intent(launch)
                }
                // Compose only exposes resumed roots. Update risk while the host is paused,
                // then verify that navigation uses the new verdict after resumption.
                rule.waitForIdle()
                assertTrue(scenario.state == Lifecycle.State.STARTED)
                runBlocking { dao.update(incoming.copy(isPhishing = true, phishScore = 0.9f)) }
                scenario.moveToState(Lifecycle.State.RESUMED)
                waitForText(incoming.body)
                rule.onNodeWithTag("detail-scroll").assertExists()
                rule.onNodeWithTag("detail-reply").assertExists()
                scenario.recreate()
                waitForText(incoming.body)
                rule.onNodeWithTag("detail-scroll").assertExists()
            }
        } finally {
            runBlocking {
                dao.delete(original.id)
                dao.delete(incoming.id)
            }
        }
    }

    private fun waitForText(text: String) {
        rule.waitUntil(20_000) {
            try {
                rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
            } catch (error: IllegalStateException) {
                // ActivityScenario may return before the initial Compose tree is attached.
                if (error.message?.contains("No compose hierarchies found") == true) false
                else throw error
            }
        }
        rule.waitForIdle()
    }
}
