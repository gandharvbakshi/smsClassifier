package com.smsclassifier.app.upcoming

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpcomingNoticeParserTest {
    @Test
    fun parsesExplicitInrPreDebitWithUnambiguousNumericDate() {
        val notice = UpcomingNoticeParser.parse(
            "INR 499.00 will be debited from your A/c XX4321 on 15-12-2026 towards Netflix. Mandate UMN123."
        )

        assertEquals(UpcomingKind.PRE_DEBIT, notice?.kind)
        assertEquals("Netflix", notice?.merchant)
        assertEquals(49900L, notice?.amountPaise)
        assertEquals("₹499.00", notice?.amountLabel())
        assertEquals(LocalDate.of(2026, 12, 15), notice?.dueDate)
    }

    @Test
    fun parsesMonthNamePaiseAndPreDebitWording() {
        val notice = UpcomingNoticeParser.parse(
            "Pre-debit alert: Rs 1,299.50 will be auto-debited on 05 Jan 2027 for Jio Fiber."
        )

        assertEquals("Jio Fiber", notice?.merchant)
        assertEquals(129950L, notice?.amountPaise)
        assertEquals("₹1,299.50", notice?.amountLabel())
        assertEquals(LocalDate.of(2027, 1, 5), notice?.dueDate)
    }

    @Test
    fun parsesBillDueNoticesAndIgnoresAPayLink() {
        val airtel = UpcomingNoticeParser.parse(
            "Your Airtel bill of INR 599.00 is due on 18 December 2026. Pay at http://pay.example/now"
        )
        val bescom = UpcomingNoticeParser.parse(
            "BESCOM bill of Rs. 840 is due on 20-Dec-2026."
        )
        val labeled = UpcomingNoticeParser.parse(
            "Bill of INR 840 is due on 20 December 2026. Biller: BESCOM"
        )

        assertEquals("Airtel", airtel?.merchant)
        assertEquals(59900L, airtel?.amountPaise)
        assertEquals(LocalDate.of(2026, 12, 18), airtel?.dueDate)
        assertFalse(airtel?.merchant?.contains("http") == true)
        assertEquals("BESCOM", bescom?.merchant)
        assertEquals(84000L, bescom?.amountPaise)
        assertEquals("BESCOM", labeled?.merchant)
        assertEquals(UpcomingKind.BILL_DUE, labeled?.kind)
    }

    @Test
    fun acceptsOnlyUnambiguousAndValidCalendarDatesIncludingCrossYear() {
        assertEquals(
            LocalDate.of(2026, 12, 15),
            UpcomingNoticeParser.parse("INR 10.00 will be debited on 2026-12-15 towards Netflix.")?.dueDate
        )
        assertEquals(
            LocalDate.of(2026, 12, 15),
            UpcomingNoticeParser.parse("INR 10.00 will be debited on December 15, 2026 towards Netflix.")?.dueDate
        )
        assertEquals(
            LocalDate.of(2027, 1, 15),
            UpcomingNoticeParser.parse("INR 10.00 will be debited on 15/01/2027 towards Netflix.")?.dueDate
        )
        assertEquals(
            LocalDate.of(2027, 1, 15),
            UpcomingNoticeParser.parse("INR 10.00 will be debited on 01/15/2027 towards Netflix.")?.dueDate
        )
        assertEquals(
            LocalDate.of(2028, 2, 29),
            UpcomingNoticeParser.parse("INR 10.00 will be debited on 29 February 2028 towards Netflix.")?.dueDate
        )
        assertNull(UpcomingNoticeParser.parse("INR 10.00 will be debited on 02/03/2026 towards Netflix."))
        assertNull(UpcomingNoticeParser.parse("INR 10.00 will be debited on 15-12-26 towards Netflix."))
        assertNull(UpcomingNoticeParser.parse("INR 10.00 will be debited on 31 February 2026 towards Netflix."))
        assertNull(UpcomingNoticeParser.parse("INR 10.00 will be debited on 29 February 2026 towards Netflix."))
        assertNull(UpcomingNoticeParser.parse("INR 10.00 will be debited on 31 April 2026 towards Netflix."))
        assertNull(UpcomingNoticeParser.parse("INR 10.00 will be debited on 31 November 2026 towards Netflix."))
        assertNull(
            UpcomingNoticeParser.parse(
                "INR 100.00 will be debited on 31 December 2026 or 2 January 2027 towards Netflix."
            )
        )
    }

    @Test
    fun rejectsReceiptsForeignCurrencyMissingMerchantAndAmbiguousAmounts() {
        assertNull(UpcomingNoticeParser.parse("INR 499.00 has been debited on 15-12-2026 towards Netflix."))
        assertNull(UpcomingNoticeParser.parse("USD 10 will be debited on 15-12-2026 for Foo."))
        assertNull(UpcomingNoticeParser.parse("INR 100.00 will be debited on 15-12-2026."))
        assertNull(
            UpcomingNoticeParser.parse(
                "INR 100.00 and INR 50.00 will be debited on 15-12-2026 towards Netflix."
            )
        )
    }

    @Test
    fun ignoresABalanceAmount() {
        val notice = UpcomingNoticeParser.parse(
            "INR 499.00 will be debited from A/c XX12 on 15-12-2026 towards Netflix. Avl bal INR 12,345.67."
        )

        assertEquals(49900L, notice?.amountPaise)
        assertEquals("Netflix", notice?.merchant)
    }

    @Test
    fun parsesRevisionAcrossTheYearAndAFullCancellation() {
        val revision = UpcomingNoticeParser.parse(
            "Pre-debit towards Netflix revised from INR 499.00 on 31 December 2026 to INR 599.00 on 2 January 2027."
        )
        val instead = UpcomingNoticeParser.parse(
            "INR 599.00 will be debited on 16-12-2026 towards Netflix instead of INR 499.00 on 15-12-2026."
        )
        val cancellation = UpcomingNoticeParser.parseCancellation(
            "INR 499.00 will not be debited on 15-12-2026 towards Netflix."
        )

        assertEquals(59900L, revision?.amountPaise)
        assertEquals(LocalDate.of(2027, 1, 2), revision?.dueDate)
        assertEquals(49900L, revision?.revisionOfAmountPaise)
        assertEquals(LocalDate.of(2026, 12, 31), revision?.revisionOfDate)
        assertEquals(49900L, instead?.revisionOfAmountPaise)
        assertEquals(LocalDate.of(2026, 12, 15), instead?.revisionOfDate)
        assertEquals(UpcomingKind.PRE_DEBIT, cancellation?.kind)
        assertEquals("netflix", cancellation?.merchantKey)
        assertEquals(49900L, cancellation?.amountPaise)
        assertEquals(LocalDate.of(2026, 12, 15), cancellation?.dueDate)
        assertNull(UpcomingNoticeParser.parseCancellation("INR 499.00 will not be debited towards Netflix."))
    }

    @Test
    fun formatsInrAndParsesEditableCorrections() {
        assertEquals("₹499.00", formatInrPaise(49900))
        assertEquals("₹1,299.50", formatInrPaise(129950))
        assertEquals("₹1,23,456.78", formatInrPaise(12345678))
        assertEquals(129950L, UpcomingNoticeParser.parseEditableAmount("1,299.50"))
        assertEquals(49900L, UpcomingNoticeParser.parseEditableAmount("₹499"))
        assertEquals(LocalDate.of(2026, 12, 15), UpcomingNoticeParser.parseEditableDate("15 Dec 2026"))
        assertNull(UpcomingNoticeParser.parseEditableDate("02/03/2026"))
        assertNull(UpcomingNoticeParser.parseEditableDate("15 Dec 2026 please"))
        val name = upcomingWorkName(UpcomingKind.PRE_DEBIT, "netflix", 49900, 20000)
        assertEquals(name, upcomingWorkName(UpcomingKind.PRE_DEBIT, "netflix", 49900, 20000))
        assertFalse(name == upcomingWorkName(UpcomingKind.PRE_DEBIT, "netflix", 50000, 20000))
    }

    private fun UpcomingNotice.amountLabel(): String = formatInrPaise(amountPaise)
}
