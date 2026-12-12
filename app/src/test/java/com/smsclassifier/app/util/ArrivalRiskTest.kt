package com.smsclassifier.app.util

import com.smsclassifier.app.data.MessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArrivalRiskTest {

    @Test
    fun syntheticPairsFlagScamsAndLeaveLegitimateMessagesAlone() {
        val pairs = listOf(
            "Please share this OTP 591026 with the executive on the call." to
                "Your OTP is 482917 for SBI UPI login. Do not share it with anyone.",
            "Install AnyDesk and read the code to the caller." to
                "Your package is out for delivery today.",
            "Verify your account now: http://bit.ly/kyc-now" to
                "Your KYC is complete. No action is needed.",
            "Your account will be blocked. Click this link http://sbi-secure-login.com/unlock" to
                "Rs 500 debited from A/c XX1234. Avl bal Rs 9000. If not you, call the number on your card.",
            "You have won a lottery. Pay a processing fee to claim the prize." to
                "Cashback of Rs 50 has been credited to your account.",
            "Customs: your parcel is held. Open this link http://fee-pay.xyz/duty" to
                "Your order has been shipped. Track it in the shopping app.",
            "Enter your UPI PIN at http://pay.example.com/collect" to
                "Appointment confirmed for Monday at 4 PM."
        )

        pairs.forEach { (scam, legitimate) ->
            val signal = ArrivalRisk.reason(scam)
            assertFalse(scam, signal.isNullOrBlank())
            assertFalse(signal!!, signal.any { it.isDigit() })
            assertFalse(signal.contains("http"))
            assertNull(legitimate, ArrivalRisk.reason(legitimate))
            assertEquals(ArrivalRisk.SCORE, ArrivalRisk.score(scam))
            assertNull(ArrivalRisk.score(legitimate))
            assertFalse(ArrivalRisk.notificationPreview(scam).contains("http"))
            assertEquals(legitimate, ArrivalRisk.notificationPreview(legitimate))
        }
    }

    @Test
    fun knownSignalsUsePlainLanguage() {
        assertEquals(
            ArrivalRisk.SHARE_CODE,
            ArrivalRisk.reason("Forward the OTP 110293 to our agent")
        )
        assertEquals(ArrivalRisk.REMOTE_TOOL, ArrivalRisk.reason("Download setup.apk"))
        assertEquals(
            ArrivalRisk.BANK_SECRET,
            ArrivalRisk.reason("Confirm your card PIN here http://192.168.0.8/pin")
        )
        assertEquals(
            ArrivalRisk.VERIFY_ACCOUNT,
            ArrivalRisk.reason("Update your KYC at http://kyc-form.xyz/start")
        )
        assertEquals(
            ArrivalRisk.PRIZE_CLAIM,
            ArrivalRisk.reason("You have won a jackpot. Click this link http://prize.example.com")
        )
        assertEquals(
            ArrivalRisk.PARCEL_FEE,
            ArrivalRisk.reason("Tax refund pending. Open this link https://refund.example.com/claim")
        )
    }

    @Test
    fun bankWillNeverAskWordingIsNotAShareRequest() {
        assertNull(
            ArrivalRisk.reason(
                "Your OTP is 753194. Do not share it. The bank will never ask for your OTP."
            )
        )
    }

    @Test
    fun mutedSendersStillNotifyWhenRisky() {
        val scam = "Share this OTP with the caller"
        val chat = "On my way"
        assertFalse(ArrivalRisk.plan(chat, muted = true).notify)
        assertTrue(ArrivalRisk.plan(chat, muted = false).notify)
        assertTrue(ArrivalRisk.plan(scam, muted = true).notify)
        assertFalse(ArrivalRisk.plan(scam, muted = false).quickActions)
        assertTrue(ArrivalRisk.plan(chat, muted = false).quickActions)
    }

    @Test
    fun quickCopyStaysOffForArrivalSignalsAndStoredCaution() {
        assertTrue(ArrivalRisk.blocksQuickCopy("Share the verification code with the executive", caution = false))
        assertTrue(ArrivalRisk.blocksQuickCopy("Hello", caution = true))
        assertFalse(
            ArrivalRisk.blocksQuickCopy(
                "Your OTP is 482917 for SBI UPI login. Do not share it with anyone.",
                caution = false
            )
        )
    }

    @Test
    fun dismissedAlertsAreNotUpdated() {
        assertFalse(ArrivalRisk.mayUpdatePostedAlert(alertStillPosted = false))
        assertTrue(ArrivalRisk.mayUpdatePostedAlert(alertStillPosted = true))
    }

    @Test
    fun signalInTheTailOfALongMessageIsStillChecked() {
        val filler = "Thanks for your order. ".repeat(400)
        val scam = filler + "Verify your account http://bit.ly/locked"
        assertTrue(scam.length > ArrivalRisk.MAX_CHARS)
        assertEquals(ArrivalRisk.VERIFY_ACCOUNT, ArrivalRisk.reason(scam))
    }

    @Test
    fun storedScoreRequiresCaution() {
        val body = "Please share this OTP with the executive"
        val message = MessageEntity(
            sender = "TEST",
            body = body,
            ts = 1L,
            isPhishing = true,
            phishScore = ArrivalRisk.score(body)
        )
        assertTrue(ClassificationUtils.requiresCaution(message))
        assertTrue(ClassificationUtils.isScamLikely(message))
    }
}
