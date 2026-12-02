package com.smsclassifier.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.state.ToggleableState
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.smsclassifier.app.ui.screens.ConsentOnboardingScreen
import com.smsclassifier.app.ui.theme.SMSClassifierTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConsentOnboardingScreenTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun firstRunDemoCopiesSyntheticOtpAndExplainsConcreteScamCues() {
        var clipboard: ClipboardManager? = null
        rule.setContent {
            SMSClassifierTheme {
                clipboard = LocalClipboardManager.current
                ConsentOnboardingScreen(
                    isDefaultSmsApp = false,
                    onContinueBasic = {},
                    onSetDefaultSms = {}
                )
            }
        }

        rule.onNodeWithText("OTP example").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Copy code").performScrollTo().performClick()
        rule.onNodeWithText("Copied 482731").assertIsDisplayed()
        rule.runOnIdle { assertEquals("482731", clipboard?.getText()?.text) }

        rule.onNodeWithText("Scam warning example").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Why this looks risky").performScrollTo().performClick()
        rule.onNodeWithText("Why this message looks risky").assertIsDisplayed()
        rule.onNodeWithText(
            "It creates urgency, mentions an unexpected parcel fee, and asks for payment. Check delivery updates in the carrier’s official app or website instead of following a message’s instructions."
        ).assertIsDisplayed()
    }

    @Test
    fun holdingSmsRoleOpensInboxWithoutAProDecision() {
        val roleHeld = mutableStateOf(false)
        var roleRequestCount = 0
        var openedInboxCount = 0
        var chosenDiagnostics: Pair<Boolean, Boolean>? = null
        rule.setContent {
            SMSClassifierTheme {
                ConsentOnboardingScreen(
                    isDefaultSmsApp = roleHeld.value,
                    onSetDefaultSms = { roleRequestCount++ },
                    onContinueBasic = { openedInboxCount++ },
                    onCompleteOnboarding = { analytics, crash -> chosenDiagnostics = analytics to crash }
                )
            }
        }

        rule.onNodeWithText("Continue").performClick()
        setSwitch("consent-analytics", desiredOn = false)
        setSwitch("consent-crash", desiredOn = true)
        rule.onNodeWithText("Continue").performClick()
        rule.onNodeWithText("Open inbox").assertIsDisplayed().assertIsNotEnabled()
        rule.onNode(hasText("Set as default SMS app") and hasClickAction()).performScrollTo().performClick()
        rule.runOnIdle { assertEquals(1, roleRequestCount) }
        rule.runOnIdle { roleHeld.value = true }
        rule.waitForIdle()
        rule.runOnIdle {
            assertEquals(1, openedInboxCount)
            assertEquals(false to true, chosenDiagnostics)
        }
        rule.onNodeWithText("Open inbox").assertIsEnabled()
        rule.onNodeWithText("Start 14-day free trial").assertDoesNotExist()
        rule.onNodeWithText("Use app without Pro").assertDoesNotExist()
    }

    @Test
    fun alreadyDefaultUserHasExplicitInboxOptionWithoutTrialPrompt() {
        var openedInboxCount = 0
        rule.setContent {
            SMSClassifierTheme {
                ConsentOnboardingScreen(
                    isDefaultSmsApp = true,
                    onSetDefaultSms = {},
                    onContinueBasic = { openedInboxCount++ },
                    onCompleteOnboarding = { _, _ -> }
                )
            }
        }
        rule.onNodeWithText("Continue").performClick()
        rule.onNodeWithText("Continue").performClick()
        rule.onNodeWithText("Open inbox").assertIsEnabled().performClick()
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(1, openedInboxCount) }
        rule.onNodeWithText("Start 14-day free trial").assertDoesNotExist()
        rule.onNodeWithText("Use app without Pro").assertDoesNotExist()
    }

    private fun setSwitch(tag: String, desiredOn: Boolean) {
        val node = rule.onNodeWithTag(tag).performScrollTo()
        val currentlyOn = node.fetchSemanticsNode().config[SemanticsProperties.ToggleableState] == ToggleableState.On
        if (currentlyOn != desiredOn) node.performClick()
        val actualState = node.fetchSemanticsNode().config[SemanticsProperties.ToggleableState]
        assertEquals(if (desiredOn) ToggleableState.On else ToggleableState.Off, actualState)
    }
}
