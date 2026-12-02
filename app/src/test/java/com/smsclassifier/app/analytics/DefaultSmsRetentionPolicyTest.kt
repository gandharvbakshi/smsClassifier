package com.smsclassifier.app.analytics

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DefaultSmsRetentionPolicyTest {
    private val firstHeldAt = epoch("2026-12-02T23:58:00Z")

    @Test
    fun firstPositiveObservationStartsTheCohort() {
        assertEquals(
            "default_sms_first_observed",
            DefaultSmsRetentionPolicy.eventName(null, firstHeldAt, false)
        )
    }

    @Test
    fun weekTwoIncludesUtcDaysSevenThroughThirteen() {
        assertNull(eventAt("2026-12-08T23:59:59Z"))
        assertEquals("default_sms_held_w2", eventAt("2026-12-09T00:00:00Z"))
        assertEquals("default_sms_held_w2", eventAt("2026-12-15T23:59:59Z"))
        assertNull(eventAt("2026-12-16T00:00:00Z"))
    }

    @Test
    fun repeatedObservationsAndClockRollbackDoNotLog() {
        assertNull(eventAt("2026-12-10T00:00:00Z", alreadyLogged = true))
        assertNull(eventAt("2026-12-02T23:57:00Z"))
    }

    private fun eventAt(now: String, alreadyLogged: Boolean = false): String? =
        DefaultSmsRetentionPolicy.eventName(firstHeldAt, epoch(now), alreadyLogged)

    private fun epoch(iso: String) = Instant.parse(iso).toEpochMilli()
}
