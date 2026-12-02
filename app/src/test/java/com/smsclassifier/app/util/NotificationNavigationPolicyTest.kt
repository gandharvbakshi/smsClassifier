package com.smsclassifier.app.util

import com.smsclassifier.app.data.MessageEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationNavigationPolicyTest {
    private val personal = MessageEntity(sender = "+14155550123", body = "On my way", ts = 1L)

    @Test fun personalMessageCanOpenBeforeClassification() {
        assertTrue(NotificationNavigationPolicy.opensConversation(personal))
        assertTrue(NotificationNavigationPolicy.opensConversation(personal.copy(isOtp = false, phishScore = 0.1f)))
    }

    @Test fun riskTakesPrecedenceOverReplyableSender() {
        assertFalse(NotificationNavigationPolicy.opensConversation(personal.copy(isPhishing = true)))
        assertFalse(NotificationNavigationPolicy.opensConversation(personal.copy(phishScore = 0.3f)))
        assertFalse(NotificationNavigationPolicy.opensConversation(personal.copy(phishScore = 0.8f)))
    }

    @Test fun otpTakesPrecedenceBeforeAndAfterClassification() {
        val otp = personal.copy(body = "Your OTP is 482917. Do not share it with anyone.")
        assertFalse(NotificationNavigationPolicy.opensConversation(otp))
        assertFalse(NotificationNavigationPolicy.opensConversation(otp.copy(isOtp = true, phishScore = 0f)))
        assertFalse(NotificationNavigationPolicy.opensConversation(personal.copy(isOtp = true)))
    }

    @Test fun unsupportedSendersStayOnDetail() {
        listOf("VM-SBIOTP", "12345", "UNKNOWN").forEach { sender ->
            assertFalse(sender, NotificationNavigationPolicy.opensConversation(personal.copy(sender = sender)))
        }
    }

    @Test fun uncheckedLinksStayOnDetailIncludingOfflineFallback() {
        val linked = personal.copy(body = "See https://example.com/hello")
        assertFalse(NotificationNavigationPolicy.opensConversation(linked))
        assertFalse(NotificationNavigationPolicy.opensConversation(linked.copy(reviewed = true, isOtp = false)))
        assertFalse(NotificationNavigationPolicy.opensConversation(linked.copy(reviewed = true, isOtp = false, phishScore = 0f)))
        assertFalse(NotificationNavigationPolicy.opensConversation(linked.copy(reviewed = true, isOtp = false, phishScore = 0.1f)))
        assertTrue(NotificationNavigationPolicy.opensConversation(linked.copy(isPhishing = false, phishScore = 0.1f)))
        assertFalse(NotificationNavigationPolicy.opensConversation(linked.copy(isPhishing = false, phishScore = 0.3f)))
    }
}
