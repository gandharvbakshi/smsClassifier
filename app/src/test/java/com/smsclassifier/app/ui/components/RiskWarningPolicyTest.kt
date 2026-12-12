package com.smsclassifier.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RiskWarningPolicyTest {
    @Test
    fun warningUsesArrivalReasonBeforeClassifierFallback() {
        val text = RiskWarningPolicy.warningText(
            arrivalReason = "  This asks you to tap a link you do not know. ",
            classifierCaution = true,
            fallback = "Hidden link",
            riskDismissed = false
        )
        assertEquals("This asks you to tap a link you do not know.", text)
    }

    @Test
    fun warningUsesFallbackOnlyWhenArrivalReasonIsMissing() {
        assertEquals(
            "Hidden link",
            RiskWarningPolicy.warningText(
                arrivalReason = "  ",
                classifierCaution = true,
                fallback = "Hidden link",
                riskDismissed = false
            )
        )
        assertEquals(
            RiskWarningPolicy.DEFAULT_CAUTION,
            RiskWarningPolicy.warningText(
                arrivalReason = null,
                classifierCaution = true,
                fallback = null,
                riskDismissed = false
            )
        )
    }

    @Test
    fun legitimateChoiceHidesTheWarningAndQuietMessagesStayQuiet() {
        assertNull(
            RiskWarningPolicy.warningText(
                arrivalReason = "Still looks pushy",
                classifierCaution = true,
                fallback = "Hidden link",
                riskDismissed = true
            )
        )
        assertNull(
            RiskWarningPolicy.warningText(
                arrivalReason = null,
                classifierCaution = false,
                fallback = "No links asking you to act",
                riskDismissed = false
            )
        )
    }

    @Test
    fun riskGuardsCopyReplyAndLinks() {
        assertFalse(RiskWarningPolicy.allowMessageLinks(riskVisible = true, policyAllowed = true))
        assertTrue(RiskWarningPolicy.allowMessageLinks(riskVisible = false, policyAllowed = true))
        assertFalse(RiskWarningPolicy.allowMessageLinks(riskVisible = false, policyAllowed = false))
        assertTrue(RiskWarningPolicy.copyIsGuarded(true))
        assertFalse(RiskWarningPolicy.copyIsGuarded(false))
        assertTrue(RiskWarningPolicy.replyNeedsConfirmation(riskVisible = true, policyRequires = false))
        assertFalse(RiskWarningPolicy.replyNeedsConfirmation(riskVisible = false, policyRequires = false))
    }

    @Test
    fun reportScamAndLegitimateWriteOnlyTheRiskFields() {
        val before = sampleSnapshot()
        val report = RiskWarningPolicy.reportScam(currentScore = 0.95f)
        val reported = RiskWarningPolicy.applyLocally(before, report)
        assertEquals(RiskWarningPolicy.REPORT_SCAM_KIND, report.correctionKind)
        assertFalse(report.correctionText.contains("847291"))
        assertEquals(true, reported.isPhishing)
        assertEquals(0.95f, reported.phishScore!!, 0.001f)
        assertEquals(true, reported.riskCorrected)
        assertEquals(false, reported.otpCorrected)
        assertEquals(true, reported.isOtp)
        assertEquals("APP_LOGIN_OTP", reported.otpIntent)
        assertFalse(report.otpChanged)
        assertTrue(report.riskChanged)

        val clear = RiskWarningPolicy.looksLegitimate()
        val cleared = RiskWarningPolicy.applyLocally(reported, clear)
        assertEquals(false, cleared.isPhishing)
        assertEquals(0f, cleared.phishScore!!, 0.001f)
        assertEquals(true, cleared.isOtp)
        assertEquals(before, RiskWarningPolicy.undo(before))
    }

    @Test
    fun unmarkedOtpValuesAreKeptWhenTheRiskFlagIsTheOnlyChange() {
        val decision = RiskWarningPolicy.reportScam(0.1f)
        val write = RiskWarningPolicy.writeFor(
            currentOtp = true,
            currentIntent = "APP_LOGIN_OTP",
            currentPhishing = false,
            currentScore = 0.1f,
            decision = decision
        )
        assertEquals(true, write.otp)
        assertEquals("APP_LOGIN_OTP", write.intent)
        assertEquals(true, write.phishing)
        assertEquals(0.8f, write.score!!, 0.001f)
        assertFalse(write.otpChanged)
        assertTrue(write.riskChanged)
    }

    @Test
    fun redactedUploadRequiresAnExplicitChoiceAndExistingConsent() {
        assertFalse(
            RiskWarningPolicy.mayQueueRedactedUpload(
                optedIn = false,
                uploadEnabled = true,
                consentAcknowledged = true
            )
        )
        assertFalse(
            RiskWarningPolicy.mayQueueRedactedUpload(
                optedIn = true,
                uploadEnabled = false,
                consentAcknowledged = true
            )
        )
        assertFalse(
            RiskWarningPolicy.mayQueueRedactedUpload(
                optedIn = true,
                uploadEnabled = true,
                consentAcknowledged = false
            )
        )
        assertTrue(
            RiskWarningPolicy.mayQueueRedactedUpload(
                optedIn = true,
                uploadEnabled = true,
                consentAcknowledged = true
            )
        )
    }

    @Test
    fun actedHelpUsesOfficialIndiaDestinationsOnly() {
        val loss = RiskWarningPolicy.actedPlan(
            "Your a/c is debited for Rs 150. Share the OTP 847291 at https://evil.example/pay"
        )
        assertEquals(
            listOf(RiskWarningPolicy.OfficialAction.DIAL_1930, RiskWarningPolicy.OfficialAction.CYBERCRIME),
            loss.primary
        )
        assertEquals(RiskWarningPolicy.LOSS_DIAL_URI, RiskWarningPolicy.destination(loss.primary[0]))
        assertEquals(RiskWarningPolicy.CYBERCRIME_URL, RiskWarningPolicy.destination(loss.primary[1]))

        val communication = RiskWarningPolicy.actedPlan(
            "Your number will be disconnected today. Call our officer about a parcel."
        )
        assertEquals(listOf(RiskWarningPolicy.OfficialAction.CHAKSHU), communication.primary)
        assertEquals(RiskWarningPolicy.CHAKSHU_URL, RiskWarningPolicy.destination(communication.primary[0]))

        val destinations = (loss.primary + loss.secondary + communication.primary + communication.secondary)
            .map { RiskWarningPolicy.destination(it) }
        assertTrue(destinations.none { it.contains("evil.example") || it.contains("847291") })
        assertEquals(setOf("tel:1930", "https://cybercrime.gov.in", "https://sancharsaathi.gov.in/"), destinations.toSet())
        assertTrue(RiskWarningPolicy.isOfficialHttp(RiskWarningPolicy.CYBERCRIME_URL))
        assertFalse(RiskWarningPolicy.isOfficialHttp("https://evil.example/pay"))
        assertFalse(RiskWarningPolicy.isOfficialHttp("tel:9876543210"))
    }

    private fun sampleSnapshot() = RiskWarningPolicy.ClassificationSnapshot(
        isOtp = true,
        otpIntent = "APP_LOGIN_OTP",
        isPhishing = false,
        phishScore = 0.2f,
        reasonsJson = "[\"otp\"]",
        linkVerdictsJson = null,
        reviewed = false,
        userCorrected = false,
        riskCorrected = false,
        otpCorrected = false
    )
}
