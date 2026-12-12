package com.smsclassifier.app.upcoming

import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.util.ArrivalRisk
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpcomingDuplicateRiskPolicyTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val today = LocalDate.of(2026, 12, 1)

    @Test
    fun keepsNewestDuplicateAndSeparateAmounts() {
        val older = msg(1, debit("499.00", "15-12-2026"), ts = 10)
        val newer = msg(2, debit("499.00", "15-12-2026"), ts = 20)
        val sameTimeLower = msg(3, debit("499.00", "16-12-2026"), ts = 30)
        val sameTimeHigher = msg(4, debit("499.00", "16-12-2026"), ts = 30)
        val otherAmount = msg(5, debit("700.00", "15-12-2026"), ts = 40)

        val kept = UpcomingDuplicatePolicy.resolve(
            listOf(sameTimeHigher, older, otherAmount, newer, sameTimeLower)
        ).kept

        assertEquals(listOf(2L, 5L, 4L), kept.map { it.message.id })
    }

    @Test
    fun updatesOrCancelsOnlyWithNewerUnambiguousEvidence() {
        val original = msg(1, debit("499.00", "15-12-2026"), ts = 100)
        val revision = msg(
            2,
            "Pre-debit towards Netflix revised from INR 499.00 on 15-12-2026 to INR 599.00 on 16-12-2026.",
            ts = 200
        )
        val updated = UpcomingDuplicatePolicy.resolve(listOf(original, revision)).kept.single()
        assertEquals(2L, updated.message.id)
        assertEquals(59900L, updated.notice.amountPaise)
        assertEquals(LocalDate.of(2026, 12, 16), updated.notice.dueDate)

        val olderRevision = msg(
            3,
            "Pre-debit towards Netflix revised from INR 499.00 on 15-12-2026 to INR 599.00 on 16-12-2026.",
            ts = 50
        )
        val reaffirmed = UpcomingDuplicatePolicy.resolve(listOf(olderRevision, original)).kept
        assertTrue(reaffirmed.any { it.message.id == 1L })

        val cancel = msg(4, "INR 499.00 will not be debited on 15-12-2026 towards Netflix.", ts = 300)
        assertTrue(UpcomingDuplicatePolicy.resolve(listOf(original, cancel)).kept.isEmpty())
        val reissue = UpcomingDuplicatePolicy.resolve(listOf(cancel, original.copy(id = 5, ts = 400))).kept
        assertEquals(5L, reissue.single().message.id)
        val vague = msg(6, "INR 499.00 will not be debited towards Netflix.", ts = 500)
        assertEquals(1L, UpcomingDuplicatePolicy.resolve(listOf(original, vague)).kept.single().message.id)
        assertTrue(
            UpcomingDuplicatePolicy.resolve(
                listOf(original.copy(type = 2), cancel.copy(type = 2))
            ).kept.isEmpty()
        )
    }

    @Test
    fun riskGateRequiresEvidenceAndDropsHighRisk() {
        val clean = base().copy(reviewed = true, isPhishing = false, phishScore = 0.1f)
        assertNull(UpcomingRiskPolicy.exclusionReason(clean, arrivalBlocked = false))
        assertTrue(UpcomingRiskPolicy.hasReminderEvidence(clean, arrivalBlocked = false))
        assertEquals(
            "high_score",
            UpcomingRiskPolicy.exclusionReason(clean.copy(phishScore = 0.6f), arrivalBlocked = false)
        )
        assertFalse(
            UpcomingRiskPolicy.hasReminderEvidence(clean.copy(phishScore = 0.6f), arrivalBlocked = false)
        )
        assertNull(
            UpcomingRiskPolicy.exclusionReason(clean.copy(phishScore = 0.59f, reviewed = false), false)
        )
        assertTrue(
            UpcomingRiskPolicy.hasReminderEvidence(clean.copy(phishScore = 0.59f, reviewed = false), false)
        )
        assertEquals("phishing", UpcomingRiskPolicy.exclusionReason(clean.copy(isPhishing = true), false))
        assertEquals("arrival_risk", UpcomingRiskPolicy.exclusionReason(clean, arrivalBlocked = true))
        assertTrue(UpcomingRiskPolicy.hasReminderEvidence(clean.copy(isPhishing = null, phishScore = null), false))
        assertFalse(
            UpcomingRiskPolicy.hasReminderEvidence(
                clean.copy(reviewed = false, isPhishing = null, phishScore = null),
                false
            )
        )

        val body = debit("499.00", "15-12-2026")
        val riskyBody = "$body Install anydesk"
        assertTrue(ArrivalRisk.reason(riskyBody) != null)
        val rows = UpcomingEngine.rows(
            listOf(
                msg(1, body, reviewed = false, isPhishing = null, phishScore = null),
                msg(2, body, reviewed = true, isPhishing = true, phishScore = 0.1f),
                msg(3, riskyBody, reviewed = true, isPhishing = false, phishScore = 0.1f),
                msg(4, body, reviewed = true, isPhishing = false, phishScore = 0.6f)
            ),
            UpcomingPrefsSnapshot(),
            today
        )
        assertEquals(listOf(1L), rows.map { it.message.id })
        assertFalse(rows.single().canRemind)
    }

    @Test
    fun untrustedSmsCannotCancelTrustedEvidence() {
        val trusted = msg(1, debit("499.00", "15-12-2026"), ts = 100)
        val untrustedCancel = msg(
            2,
            "INR 499.00 will not be debited on 15-12-2026 towards Netflix.",
            ts = 200,
            reviewed = false,
            isPhishing = null,
            phishScore = null
        )
        val stillThere = UpcomingEngine.rows(listOf(trusted, untrustedCancel), UpcomingPrefsSnapshot(), today)
        assertEquals(1L, stillThere.single().message.id)

        val untrustedNotice = msg(
            3,
            debit("700.00", "20-12-2026"),
            ts = 100,
            reviewed = false,
            isPhishing = null,
            phishScore = null
        )
        val trustedCancel = msg(
            4,
            "INR 700.00 will not be debited on 20-12-2026 towards Netflix.",
            ts = 200
        )
        assertTrue(
            UpcomingEngine.rows(listOf(untrustedNotice, trustedCancel), UpcomingPrefsSnapshot(), today).isEmpty()
        )
    }

    @Test
    fun localChoicesHideRestoreAndReschedule() {
        val message = msg(1, debit("499.00", "15-12-2026"))
        val paid = UpcomingPreferencePolicy.markPaid(UpcomingPrefsSnapshot(), 1)
        assertTrue(UpcomingEngine.rows(listOf(message), paid, today).isEmpty())
        assertEquals(1, UpcomingEngine.rows(listOf(message), UpcomingPreferencePolicy.undo(paid), today).size)

        val ignored = UpcomingPreferencePolicy.ignoreMerchant(UpcomingPrefsSnapshot(), 1, "netflix")
        assertTrue(UpcomingEngine.rows(listOf(message), ignored, today).isEmpty())
        assertEquals(1, UpcomingEngine.rows(listOf(message), UpcomingPreferencePolicy.undo(ignored), today).size)

        val edited = UpcomingPreferencePolicy.edit(
            UpcomingPrefsSnapshot(),
            1,
            60000,
            LocalDate.of(2026, 12, 16).toEpochDay()
        )
        val row = UpcomingEngine.rows(listOf(message), edited, today).single()
        assertEquals(60000L, row.amountPaise)
        assertEquals(LocalDate.of(2026, 12, 16), row.dueDate)
        assertEquals(edited, UpcomingPrefsCodec.decode(UpcomingPrefsCodec.encode(edited)))
    }

    @Test
    fun schedulesOnlyConfirmedRemindersAndRechecksAtDelivery() {
        val message = msg(8, debit("499.00", "15-12-2026"))
        val prefs = UpcomingPreferencePolicy.setRemind(UpcomingPrefsSnapshot(), 8, true)
        val row = UpcomingEngine.rows(listOf(message), prefs, today).single()
        assertTrue(row.remindOn)
        val due = LocalDate.of(2026, 12, 15)
        val fire = due.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val now = due.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        val commands = UpcomingSchedulePolicy.commands(
            rows = listOf(row),
            knownNames = setOf(row.uniqueName, "upcoming_0123456789abcdef"),
            nowMillis = now,
            zone = zone
        )
        val enqueue = commands.filterIsInstance<ScheduleCommand.Enqueue>().single()
        assertEquals(fire, enqueue.plan.fireAtMillis)
        assertEquals(
            setOf("upcoming_0123456789abcdef"),
            commands.filterIsInstance<ScheduleCommand.Cancel>().map { it.uniqueName }.toSet()
        )
        assertEquals(MAX_INITIAL_DELAY_MS, UpcomingSchedulePolicy.initialDelayMs(now + MAX_INITIAL_DELAY_MS + 5, now))

        val early = UpcomingDeliveryPolicy.decide(
            listOf(message), prefs, row.message.id, row.uniqueName, row.contentToken, fire - 3_600_000, zone, Locale.US
        )
        assertTrue(early is DeliveryDecision.Wait)
        val onTime = UpcomingDeliveryPolicy.decide(
            listOf(message), prefs, row.message.id, row.uniqueName, row.contentToken, fire, zone, Locale.US
        )
        val plan = (onTime as DeliveryDecision.Notify).plan
        assertTrue(plan.text.contains("₹499.00"))
        assertTrue(plan.text.contains("Netflix"))
        assertTrue(plan.text.contains("HDFC Bank"))
        assertTrue(plan.text.contains("does not pay"))
        assertFalse(plan.text.contains("http"))
        val late = due.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        assertTrue(
            UpcomingDeliveryPolicy.decide(
                listOf(message), prefs, row.message.id, row.uniqueName, row.contentToken, late, zone
            ) is DeliveryDecision.Drop
        )
        assertTrue(
            UpcomingDeliveryPolicy.decide(
                listOf(message), prefs, row.message.id, row.uniqueName, "stale", fire, zone
            ) is DeliveryDecision.Drop
        )

        val linked = msg(
            9,
            "Your Airtel bill of INR 599.00 is due on 18 December 2026. Pay at http://pay.example/now",
            sender = "AD-AIRTEL-S"
        )
        val linkedPrefs = UpcomingPreferencePolicy.setRemind(UpcomingPrefsSnapshot(), 9, true)
        val linkedRow = UpcomingEngine.rows(
            listOf(linked),
            linkedPrefs,
            LocalDate.of(2026, 12, 18)
        ).single()
        val linkedFire = UpcomingSchedulePolicy.fireAt(linkedRow.dueDate, zone)
        val linkedDecision = UpcomingDeliveryPolicy.decide(
            listOf(linked),
            linkedPrefs,
            linkedRow.message.id,
            linkedRow.uniqueName,
            linkedRow.contentToken,
            linkedFire,
            zone,
            Locale.US
        ) as DeliveryDecision.Notify
        assertFalse(linkedDecision.plan.text.contains("http"))
        assertFalse(linkedDecision.plan.text.contains("pay.example"))
        assertTrue(linkedDecision.plan.text.contains("does not pay"))
    }

    private fun debit(amount: String, date: String): String {
        return "INR $amount will be debited on $date towards Netflix."
    }

    private fun msg(
        id: Long,
        body: String,
        ts: Long = id * 1_000,
        type: Int = 1,
        reviewed: Boolean = true,
        isPhishing: Boolean? = false,
        phishScore: Float? = 0.1f,
        sender: String = "VM-HDFCBK-S"
    ): MessageEntity {
        return MessageEntity(
            id = id,
            sender = sender,
            body = body,
            ts = ts,
            type = type,
            reviewed = reviewed,
            isPhishing = isPhishing,
            phishScore = phishScore
        )
    }

    private fun base(): MessageEntity = msg(1, debit("499.00", "15-12-2026"))
}
