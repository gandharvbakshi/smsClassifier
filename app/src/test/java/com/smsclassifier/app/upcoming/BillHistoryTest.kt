package com.smsclassifier.app.upcoming

import com.smsclassifier.app.data.MessageEntity
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class BillHistoryTest {
    private val today = LocalDate.parse("2026-12-12")
    private val zone = ZoneId.of("Asia/Kolkata")
    private fun sms(id: Long, date: String, amount: Int) = MessageEntity(
        id = id, sender = "AX-RIVBNK-T", body = "Your RiverBank bill of Rs. $amount is due on $date.",
        reviewed = true, isPhishing = false, phishScore = 0.01f, ts = id
    )
    private val bill = sms(7,"2026-12-17",2450)
    private val old = sms(2,"2026-11-17",1950)

    @Test fun comparesOnlyUnambiguousLowRiskHistoryFromThisSender() {
        val notices = listOf(old, bill, old.copy(id=5, sender="Other"),
            sms(3, "2026-11-27", 2400).copy(isPhishing = true),
            sms(4, "2026-11-29", 2300).copy(reviewed=false, isPhishing=null, phishScore=null),
            sms(6, "2026-10-17", 2220), sms(1, "2026-10-17", 2520))
        val row = UpcomingEngine.rows(notices, UpcomingPrefsSnapshot(), today).single()
        assertEquals("RiverBank", row.merchant)
        assertEquals(listOf(old.id), row.earlier.map { it.messageId })
        assertEquals(50000L, row.amountPaise - row.earlier.single().paise)
        assertFalse(row.watchKey.contains("River"))
        assertFalse(row.remindOn)
    }

    @Test fun earlyChoicesSurviveUndoAndRecheckBeforeDelivery() {
        val on = UpcomingPreferencePolicy.setRemind(UpcomingPrefsSnapshot(), bill.id, true, 3)
        val paid = UpcomingPreferencePolicy.markPaid(on, bill.id)
        val restored = UpcomingPreferencePolicy.undo(UpcomingPrefsCodec.decode(UpcomingPrefsCodec.encode(paid)))
        val row = UpcomingEngine.rows(listOf(bill), restored, today).single()
        val plan = UpcomingSchedulePolicy.planFor(row, zone)
        val early = LocalDate.parse("2026-12-14").atTime(9,0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(early, plan.fireAtMillis)
        fun check(p: UpcomingPrefsSnapshot, item: MessageEntity, time: Long) =
            UpcomingDeliveryPolicy.decide(listOf(item),p,bill.id,row.uniqueName,row.contentToken,time,zone)
        assertTrue(check(restored,bill,early) is DeliveryDecision.Notify)
        assertTrue(check(restored,bill,early-3600000) is DeliveryDecision.Wait)
        assertTrue(check(paid,bill,early) is DeliveryDecision.Drop)
        assertTrue(check(restored,bill.copy(phishScore=0.95f),early) is DeliveryDecision.Drop)
        val basic = UpcomingPreferencePolicy.setRemind(UpcomingPrefsSnapshot(),bill.id,true)
        assertTrue(check(basic,bill,early) is DeliveryDecision.Drop)
    }
}
