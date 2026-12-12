package com.smsclassifier.app.feedback

import com.smsclassifier.app.work.FeedbackUploadRules
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackUploaderTest {

    private val uploadJson = Json {
        explicitNulls = false
        encodeDefaults = true
    }

    @Test
    fun feedbackRequest_serializesCorrectedOtpIntent() {
        val json = Json.encodeToString(
            FeedbackRequest(
                installId = "install-123",
                appVersionCode = 45,
                appVersionName = "1.2.20",
                sender = "VM-TEST",
                body = "Your OTP is 847291.",
                userCorrection = "Wrong OTP purpose",
                correctedOtpIntent = "UPI_TXN_OR_PIN_OTP",
                clientCreatedAt = 1_700_000_000_000L
            )
        )

        assertTrue(json.contains("\"correctedOtpIntent\":\"UPI_TXN_OR_PIN_OTP\""))
    }

    @Test
    fun sanitize_stripsNotesAndUsesStableEventId() {
        val first = FeedbackPayloadPolicy.buildMisclassificationRequest(
            installId = "install-12345678",
            appVersionCode = 58,
            appVersionName = "1.2.33",
            reportId = 9L,
            messageId = 4L,
            sender = "VM-TEST",
            body = "OTP is 847 291. Password hunter2.",
            createdAt = 1_700_000_000_000L,
            feedbackKind = "wrong_date",
            predictedIsOtp = false,
            predictedOtpIntent = "NOT_OTP",
            correctedOtpIntent = null,
            predictedIsPhishing = false,
            predictedPhishScore = 0.2f,
            linkVerdictsJson = """[{"url":"https://evil.example/a","host":"evil.example","status":"MALICIOUS","threatTypes":["SOCIAL_ENGINEERING"]}]""",
            reasonsJson = """["Cloud check skipped because the phone was offline. OTP 847291"]"""
        )
        val second = first.copy(userNote = "call me", userCorrection = "freeform note")
        val sanitized = FeedbackPayloadPolicy.sanitizeForUpload(second)
        val again = FeedbackPayloadPolicy.sanitizeForUpload(second)
        val json = uploadJson.encodeToString(sanitized)

        assertEquals(first.clientEventId, sanitized.clientEventId)
        assertEquals(sanitized.clientEventId, again.clientEventId)
        assertTrue(sanitized.clientEventId!!.startsWith("fb_"))
        assertEquals("wrong_date", sanitized.feedbackKind)
        assertEquals(FeedbackPayloadPolicy.CLIENT_DECISION_POLICY_VERSION, sanitized.clientDecisionPolicyVersion)
        assertNull(sanitized.userNote)
        assertNull(sanitized.userCorrection)
        assertEquals(listOf("MALICIOUS"), sanitized.verdictMetadata?.linkVerdictStatuses)
        assertEquals("on_device_fallback", sanitized.verdictMetadata?.decisionSource)
        assertFalse(sanitized.body.contains("hunter2"))
        assertFalse(sanitized.body.contains("847"))
        assertFalse(json.contains("evil.example"))
        assertFalse(json.contains("call me"))
        assertFalse(json.contains("freeform"))
    }

    @Test
    fun interpretAck_requiresDurableIdAndKeepsAmbiguousResponsesQueued() {
        val durable = FeedbackPayloadPolicy.interpretAck(
            200,
            """{"ok":true,"id":"fb_0123456789abcdef0123456789abcdef"}"""
        )
        val legacy = FeedbackPayloadPolicy.interpretAck(
            200,
            """{"ok":true,"id":"6f1c2b4e-aaaa-4bbb-8ccc-1234567890ab"}"""
        )

        assertTrue(durable.isSuccess)
        assertTrue(legacy.isSuccess)
        assertTrue(FeedbackPayloadPolicy.interpretAck(200, "").isFailure)
        assertTrue(FeedbackPayloadPolicy.interpretAck(200, """{"ok":true}""").isFailure)
        assertTrue(FeedbackPayloadPolicy.interpretAck(200, """{"ok":false,"id":"fb_0123456789abcdef0123456789abcdef"}""").isFailure)
        assertTrue(FeedbackPayloadPolicy.interpretAck(503, """{"ok":false}""").isFailure)
    }

    @Test
    fun drain_continuesWhenABatchIsFull() {
        assertTrue(FeedbackUploadRules.needsAnotherDrainPass(50))
        assertTrue(FeedbackUploadRules.needsAnotherDrainPass(51))
        assertFalse(FeedbackUploadRules.needsAnotherDrainPass(49))
        assertEquals("missed_reminder", FeedbackPayloadPolicy.acceptedKind("missed reminder"))
        assertNull(FeedbackPayloadPolicy.acceptedKind("please call me about 847291"))
    }
}
