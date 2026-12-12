package com.smsclassifier.app.upcoming

import java.time.DateTimeException
import java.time.LocalDate

/**
 * Accepts an explicit INR pre-debit or bill-due notice only when the merchant,
 * amount, and calendar date are all unambiguous. Two-digit years and numeric
 * dates that could be either day-month or month-day are rejected.
 */
internal object UpcomingNoticeParser {
    fun parse(body: String): UpcomingNotice? {
        val text = normalize(body)
        if (text.isBlank() || ALREADY.containsMatchIn(text)) return null
        val kind = kindOf(text) ?: return null
        val merchant = merchant(text) ?: return null
        if (INSTEAD.containsMatchIn(text)) {
            return parseInstead(text, kind, merchant)
        }
        parseFromTo(text, kind, merchant)?.let { return it }
        return parseCore(text, kind, merchant)
    }

    fun parseCancellation(body: String): UpcomingCancellation? {
        val text = normalize(body)
        val kind = cancellationKind(text) ?: return null
        val merchant = merchant(text) ?: return null
        val amount = singleAmount(text) ?: return null
        val date = singleDate(text) ?: return null
        return UpcomingCancellation(
            kind = kind,
            merchantKey = merchantKey(merchant),
            amountPaise = amount,
            dueDate = date
        )
    }

    fun parseEditableAmount(text: String): Long? {
        val compact = text.trim().replace("\u00A0", "").replace(" ", "")
        if (compact.isEmpty()) return null
        val withCurrency = if (compact.startsWith("₹") || compact.contains(Regex("(?i)^(?:rs\\.?|inr)"))) {
            compact
        } else {
            "INR$compact"
        }
        val match = AMOUNT_REGEX.matchEntire(withCurrency) ?: return null
        return paise(match)
    }

    fun parseEditableDate(text: String): LocalDate? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val hits = dateHits(trimmed) ?: return null
        if (hits.isEmpty()) return null
        val unique = hits.mapNotNull { it.date }.distinct()
        if (unique.size != 1 || hits.any { it.date == null }) return null
        val leftover = StringBuilder(trimmed)
        hits.sortedByDescending { it.start }.forEach { hit ->
            if (hit.start in 0 until leftover.length && hit.end <= leftover.length) {
                leftover.delete(hit.start, hit.end)
            }
        }
        if (leftover.any { it.isLetter() }) return null
        return unique.single()
    }

    private fun parseInstead(text: String, kind: UpcomingKind, merchant: String): UpcomingNotice? {
        val marker = INSTEAD.find(text) ?: return null
        val left = text.substring(0, marker.range.first)
        val right = text.substring(marker.range.last + 1)
        val notice = parseCore(left, kind, merchant) ?: return null
        val oldAmount = singleAmount(right) ?: return null
        val oldDate = singleDate(right) ?: return null
        return build(kind, merchant, notice.amountPaise, notice.dueDate, oldAmount, oldDate)
    }

    private fun parseFromTo(text: String, kind: UpcomingKind, merchant: String): UpcomingNotice? {
        if (!REVISION_WORD.containsMatchIn(text)) return null
        for (from in FROM_WORD.findAll(text)) {
            val to = TO_WORD.find(text, from.range.last + 1) ?: continue
            val oldSlice = text.substring(from.range.last + 1, to.range.first)
            val newSlice = text.substring(to.range.last + 1)
            val oldAmount = singleAmount(oldSlice) ?: continue
            val oldDate = singleDate(oldSlice) ?: continue
            val newAmount = singleAmount(newSlice) ?: continue
            val newDate = singleDate(newSlice) ?: continue
            return build(kind, merchant, newAmount, newDate, oldAmount, oldDate)
        }
        return null
    }

    private fun parseCore(text: String, kind: UpcomingKind, merchant: String): UpcomingNotice? {
        val amount = singleAmount(text) ?: return null
        val date = singleDate(text) ?: return null
        return build(kind, merchant, amount, date, null, null)
    }

    private fun build(
        kind: UpcomingKind,
        merchant: String,
        amountPaise: Long,
        dueDate: LocalDate,
        revisionAmount: Long?,
        revisionDate: LocalDate?
    ): UpcomingNotice {
        val revise = revisionAmount != null && revisionDate != null &&
            (revisionAmount != amountPaise || revisionDate != dueDate)
        return UpcomingNotice(
            kind = kind,
            merchant = merchant,
            merchantKey = merchantKey(merchant),
            amountPaise = amountPaise,
            dueDate = dueDate,
            revisionOfAmountPaise = if (revise) revisionAmount else null,
            revisionOfDate = if (revise) revisionDate else null
        )
    }

    private fun kindOf(text: String): UpcomingKind? {
        return when {
            PRE_DEBIT.containsMatchIn(text) -> UpcomingKind.PRE_DEBIT
            BILL_DUE.containsMatchIn(text) -> UpcomingKind.BILL_DUE
            else -> null
        }
    }

    private fun cancellationKind(text: String): UpcomingKind? {
        val debit = DEBIT_CANCEL.containsMatchIn(text)
        val bill = BILL_CANCEL.containsMatchIn(text)
        return when {
            debit && !bill -> UpcomingKind.PRE_DEBIT
            bill && !debit -> UpcomingKind.BILL_DUE
            else -> null
        }
    }

    private fun merchant(text: String): String? {
        val patterns = listOf(BILLER, TOWARDS, YOUR_NAMED, NAMED_BILL, FOR_MERCHANT)
        for (pattern in patterns) {
            for (match in pattern.findAll(text)) {
                cleanMerchant(match.groupValues[1])?.let { return it }
            }
        }
        return null
    }

    private fun cleanMerchant(raw: String): String? {
        var value = MERCHANT_CUT.replace(raw, "")
        value = value.substringBefore('.').substringBefore(',').substringBefore(';')
        value = value.trim().trimEnd('.', ',', ';', ':', '-', ' ')
        value = value.replace(Regex("\\s+"), " ")
        if (value.length !in 2..40) return null
        if (value.contains("http", ignoreCase = true) || value.contains("www.", ignoreCase = true)) {
            return null
        }
        if (!value.any { it.isLetter() }) return null
        val words = value.lowercase(java.util.Locale.US).split(" ")
        if (words.all { it in GENERIC_MERCHANTS }) return null
        if (words.first() in setOf("your", "the", "a", "an", "this", "that")) return null
        return value
    }

    private fun singleAmount(text: String): Long? {
        val amounts = chargeAmounts(text).distinct()
        return amounts.singleOrNull()
    }

    private fun chargeAmounts(text: String): List<Long> {
        return AMOUNT_REGEX.findAll(text).mapNotNull { match ->
            val start = (match.range.first - 40).coerceAtLeast(0)
            val prefix = text.substring(start, match.range.first)
            if (BALANCE_BEFORE.containsMatchIn(prefix)) null else paise(match)
        }.toList()
    }

    private fun paise(match: MatchResult): Long? {
        val whole = match.groupValues[1].replace(",", "")
        if (whole.isEmpty() || whole.length > 9 || whole.any { !it.isDigit() }) return null
        val frac = match.groupValues[2]
        val fracPaise = when (frac.length) {
            0 -> 0
            1 -> frac.toInt() * 10
            2 -> frac.toInt()
            else -> return null
        }
        val value = whole.toLong() * 100L + fracPaise
        return value.takeIf { it > 0L }
    }

    private fun singleDate(text: String): LocalDate? {
        val dates = collectDates(text) ?: return null
        return dates.distinct().singleOrNull()
    }

    private fun collectDates(text: String): List<LocalDate>? {
        val hits = dateHits(text) ?: return null
        return hits.map { it.date!! }
    }

    private fun dateHits(text: String): List<DateHit>? {
        val primary = mutableListOf<DateHit>()
        val numeric = mutableListOf<DateHit>()
        for (match in ISO.findAll(text)) {
            primary.add(
                DateHit(
                    validDate(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt()),
                    match.range.first,
                    match.range.last + 1
                )
            )
        }
        for (match in DMY_NAME.findAll(text)) {
            val month = monthNumber(match.groupValues[2]) ?: continue
            primary.add(
                DateHit(
                    validDate(match.groupValues[3].toInt(), month, match.groupValues[1].toInt()),
                    match.range.first,
                    match.range.last + 1
                )
            )
        }
        for (match in MDY_NAME.findAll(text)) {
            val month = monthNumber(match.groupValues[1]) ?: continue
            primary.add(
                DateHit(
                    validDate(match.groupValues[3].toInt(), month, match.groupValues[2].toInt()),
                    match.range.first,
                    match.range.last + 1
                )
            )
        }
        for (match in NUMERIC.findAll(text)) {
            numeric.add(
                DateHit(
                    resolveNumeric(
                        match.groupValues[1].toInt(),
                        match.groupValues[2].toInt(),
                        match.groupValues[3].toInt()
                    ),
                    match.range.first,
                    match.range.last + 1
                )
            )
        }
        val primaryKept = dropOverlaps(primary)
        if (primaryKept.any { it.date == null }) return null
        val numericKept = dropOverlaps(numeric).filter { hit -> primaryKept.none { overlaps(it, hit) } }
        if (numericKept.any { it.date == null }) return null
        return (primaryKept + numericKept).sortedBy { it.start }
    }

    private fun resolveNumeric(first: Int, second: Int, year: Int): LocalDate? {
        val dayMonth = first > 12 && first <= 31 && second in 1..12
        val monthDay = second > 12 && second <= 31 && first in 1..12
        if (dayMonth == monthDay) return null
        return if (dayMonth) validDate(year, second, first) else validDate(year, first, second)
    }

    private fun validDate(year: Int, month: Int, day: Int): LocalDate? {
        return try {
            LocalDate.of(year, month, day)
        } catch (_: DateTimeException) {
            null
        }
    }

    private fun monthNumber(token: String): Int? = MONTHS[token.lowercase(java.util.Locale.US)]

    private fun dropOverlaps(hits: List<DateHit>): List<DateHit> {
        val sorted = hits.sortedWith(compareBy<DateHit> { it.start }.thenByDescending { it.end })
        val kept = mutableListOf<DateHit>()
        for (hit in sorted) {
            if (kept.any { overlaps(it, hit) }) continue
            kept.add(hit)
        }
        return kept
    }

    private fun overlaps(left: DateHit, right: DateHit): Boolean {
        return left.start < right.end && right.start < left.end
    }

    private fun normalize(body: String): String {
        return body.replace('\u00A0', ' ')
            .replace("\r\n", " ")
            .replace('\n', ' ')
            .trim()
    }

    private data class DateHit(val date: LocalDate?, val start: Int, val end: Int)

    private val MONTHS = mapOf(
        "jan" to 1, "january" to 1,
        "feb" to 2, "february" to 2,
        "mar" to 3, "march" to 3,
        "apr" to 4, "april" to 4,
        "may" to 5,
        "jun" to 6, "june" to 6,
        "jul" to 7, "july" to 7,
        "aug" to 8, "august" to 8,
        "sep" to 9, "sept" to 9, "september" to 9,
        "oct" to 10, "october" to 10,
        "nov" to 11, "november" to 11,
        "dec" to 12, "december" to 12
    )

    private const val MONTH = "jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"

    private val ISO = Regex("""\b(20\d{2})-(\d{2})-(\d{2})\b""")
    private val DMY_NAME = Regex(
        """\b(\d{1,2})(?:st|nd|rd|th)?(?:\s+of)?[\s-]+($MONTH)[\s,.-]+(20\d{2})\b""",
        RegexOption.IGNORE_CASE
    )
    private val MDY_NAME = Regex(
        """\b($MONTH)\s+(\d{1,2})(?:st|nd|rd|th)?(?:,)?\s+(20\d{2})\b""",
        RegexOption.IGNORE_CASE
    )
    private val NUMERIC = Regex("""\b(\d{1,2})[./-](\d{1,2})[./-](20\d{2})\b""")
    private val AMOUNT_REGEX = Regex(
        """(?:₹|\b(?:rs\.?|inr)(?![A-Za-z]))\s*([0-9]{1,3}(?:,[0-9]{2,3})+|[0-9]+)(?:\.([0-9]{1,2}))?""",
        RegexOption.IGNORE_CASE
    )
    private val BALANCE_BEFORE = Regex(
        """(?:avl\.?\s*bal(?:ance)?|available\s+bal(?:ance)?|a/c\s+bal(?:ance)?|acct\.?\s+bal(?:ance)?|account\s+bal(?:ance)?|bal(?:ance)?)\s*(?:is\s*)?[:\-]*\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val PRE_DEBIT = Regex(
        """\b(?:will|shall)\s+be\s+(?:auto[\s-]?)?debited\b|\bto\s+be\s+(?:auto[\s-]?)?debited\b|\bscheduled\s+to\s+be\s+(?:auto[\s-]?)?debited\b|\bpre[\s-]?debit\b|\bupcoming\s+debit\b""",
        RegexOption.IGNORE_CASE
    )
    private val ALREADY = Regex(
        """\b(?:has|have)\s+been\s+(?:auto[\s-]?)?debited\b|\b(?:was|were)\s+(?:auto[\s-]?)?debited\b|\bdebited\s+successfully\b|\bsuccessfully\s+debited\b""",
        RegexOption.IGNORE_CASE
    )
    private val BILL_DUE = Regex(
        """\b(?:bill|payment)\b[\s\S]{0,48}\bdue\b|\bdue\b[\s\S]{0,48}\b(?:bill|payment)\b""",
        RegexOption.IGNORE_CASE
    )
    private val DEBIT_CANCEL = Regex(
        """\bwill\s+not\s+be\s+(?:auto[\s-]?)?debited\b|\b(?:debit|mandate|e-mandate|emandate)\b(?:\s+\w+){0,5}\s+(?:is\s+|has\s+been\s+|stands\s+)?(?:cancelled|canceled)\b|\b(?:cancelled|canceled)\s+(?:the\s+)?(?:debit|mandate|e-mandate|emandate)\b|\bno\s+debit\s+will\s+be\s+made\b""",
        RegexOption.IGNORE_CASE
    )
    private val BILL_CANCEL = Regex(
        """\b(?:bill|payment)\b(?:\s+\w+){0,5}\s+(?:is\s+|has\s+been\s+|stands\s+)?(?:cancelled|canceled)\b|\b(?:cancelled|canceled)\s+(?:the\s+)?(?:bill|payment)\b""",
        RegexOption.IGNORE_CASE
    )
    private val INSTEAD = Regex("""\binstead\s+of\b""", RegexOption.IGNORE_CASE)
    private val REVISION_WORD = Regex(
        """\b(?:revised|updated|changed|rescheduled|corrected)\b""",
        RegexOption.IGNORE_CASE
    )
    private val FROM_WORD = Regex("""\bfrom\b""", RegexOption.IGNORE_CASE)
    private val TO_WORD = Regex("""\bto\b""", RegexOption.IGNORE_CASE)
    private val BILLER = Regex(
        """\b(?:biller|merchant|payee)\s*[:\-]\s*([A-Za-z0-9][A-Za-z0-9&.'’ -]{1,40})""",
        RegexOption.IGNORE_CASE
    )
    private val TOWARDS = Regex(
        """\b(?:towards|in favour of|in favor of)\s+([A-Za-z][A-Za-z0-9&.'’-]{1,32}(?:\s+[A-Za-z0-9&.'’-]{1,24}){0,3})""",
        RegexOption.IGNORE_CASE
    )
    private val YOUR_NAMED = Regex(
        """\byour\s+([A-Za-z][A-Za-z0-9&.'’-]{1,32})\s+(?:bill|payment)\b""",
        RegexOption.IGNORE_CASE
    )
    private val NAMED_BILL = Regex(
        """\b([A-Za-z][A-Za-z0-9&.'’-]{1,32})\s+bill\b""",
        RegexOption.IGNORE_CASE
    )
    private val FOR_MERCHANT = Regex(
        """\bfor\s+([A-Za-z][A-Za-z0-9&.'’-]{1,32}(?:\s+[A-Za-z][A-Za-z0-9&.'’-]{1,24}){0,3})""",
        RegexOption.IGNORE_CASE
    )
    private val MERCHANT_CUT = Regex(
        """\s+(?:on|ref|reference|mandate|umn|from|dated|due|via|using|vide|txn|transaction|a/c|account|if|and|with|by|at|of|revised|updated|changed|rescheduled|corrected|instead)\b.*$""",
        RegexOption.IGNORE_CASE
    )
    private val GENERIC_MERCHANTS = setOf(
        "your", "the", "account", "accounts", "savings", "saving", "bank", "card",
        "bill", "bills", "payment", "payments", "debit", "auto", "pre", "rs", "inr",
        "a", "an", "this", "that", "amount", "rupees", "rupee", "today", "tomorrow",
        "electricity", "mobile", "postpaid", "prepaid", "phone", "broadband", "dth",
        "gas", "water", "fastag", "credit", "upi", "emi", "loan", "statement"
    )
}
