package com.smsclassifier.app.analytics

import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

internal object DefaultSmsRetentionPolicy {
    const val FIRST_OBSERVED = "default_sms_first_observed"
    const val HELD_WEEK_TWO = "default_sms_held_w2"

    fun eventName(firstHeldAtMs: Long?, observedAtMs: Long, alreadyLoggedWeekTwo: Boolean): String? {
        if (firstHeldAtMs == null) return FIRST_OBSERVED
        return HELD_WEEK_TWO.takeIf { !alreadyLoggedWeekTwo && isWeekTwo(firstHeldAtMs, observedAtMs) }
    }

    fun isWeekTwo(firstHeldAtMs: Long?, observedAtMs: Long): Boolean {
        if (firstHeldAtMs == null || observedAtMs < firstHeldAtMs) return false
        return ChronoUnit.DAYS.between(utcDay(firstHeldAtMs), utcDay(observedAtMs)) in 7L..13L
    }

    private fun utcDay(epochMs: Long) = Instant.ofEpochMilli(epochMs).atZone(ZoneOffset.UTC).toLocalDate()
}
