package com.smsclassifier.app.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TrialNudgeCopyTest {
    @Test
    fun `five day copy explains the paid benefit without using lifetime counts`() {
        val copy = trialNudgeCopy(5, 5, "₹499/year")

        assertEquals("Trial ends in 5 days", copy.title)
        assertEquals("Keep cloud scam warnings and link checks with Pro.", copy.body)
        assertEquals("Keep Pro — ₹499/year", copy.primaryText)
    }

    @Test
    fun `five day copy never reports zero scams`() {
        val copy = trialNudgeCopy(5, 5, null)

        assertEquals("Keep cloud scam warnings and link checks with Pro.", copy.body)
        assertFalse(copy.body.contains("0 scams"))
        assertEquals("Keep Pro", copy.primaryText)
    }

    @Test
    fun `three day copy distinguishes free OTPs from paid checks`() {
        val copy = trialNudgeCopy(3, 3, "₹499/year")

        assertEquals("OTP sorting and purpose labels stay free. Pro adds cloud scam warnings.", copy.body)
    }

    @Test
    fun `one day copy says today and keeps scam benefit`() {
        val copy = trialNudgeCopy(1, 1, "₹499/year")

        assertEquals("Trial ends today", copy.title)
        assertEquals("Last day of Pro. Keep scam alerts working after today.", copy.body)
    }

    @Test
    fun `late five day milestone uses actual four days remaining`() {
        val copy = trialNudgeCopy(5, 4, null)

        assertEquals("Trial ends in 4 days", copy.title)
        assertEquals("Keep cloud scam warnings and link checks with Pro.", copy.body)
    }

    @Test
    fun `late three day milestone uses actual two days remaining`() {
        val copy = trialNudgeCopy(3, 2, null)

        assertEquals("Trial ends in 2 days", copy.title)
        assertEquals("OTP sorting and purpose labels stay free. Pro adds cloud scam warnings.", copy.body)
    }
}
