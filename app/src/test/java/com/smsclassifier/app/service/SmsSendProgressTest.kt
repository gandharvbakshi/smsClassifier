package com.smsclassifier.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmsSendProgressTest {
    @Test
    fun singlePartSucceedsOnlyOnItsPositiveCallback() {
        val progress = SmsSendProgress()
        assertEquals(SmsSendOutcome.SENT, progress.outcome(0, 1, successful = true))
        assertEquals(SmsSendOutcome.FAILED, progress.outcome(0, 1, successful = false))
    }

    @Test
    fun multipartCanArriveOutOfOrderAndOnlyTheLastSuccessCompletes() {
        assertEquals(SmsSendOutcome.WAITING, SmsSendProgress().outcome(2, 3, successful = true))
        assertEquals(SmsSendOutcome.WAITING, SmsSendProgress(setOf(2)).outcome(0, 3, successful = true))
        assertEquals(SmsSendOutcome.SENT, SmsSendProgress(setOf(2, 0)).outcome(1, 3, successful = true))
    }

    @Test
    fun duplicateAndOutOfRangeCallbacksDoNotAdvanceProgress() {
        val progress = SmsSendProgress(setOf(1))
        assertNull(progress.outcome(1, 2, successful = true))
        assertNull(progress.outcome(2, 2, successful = true))
        assertEquals(SmsSendOutcome.FAILED, progress.outcome(0, 2, successful = false))
    }
}
