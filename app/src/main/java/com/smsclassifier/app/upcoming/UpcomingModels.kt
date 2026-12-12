package com.smsclassifier.app.upcoming

import com.smsclassifier.app.data.MessageEntity
import java.security.MessageDigest
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class UpcomingKind {
    PRE_DEBIT,
    BILL_DUE
}

internal data class UpcomingNotice(
    val kind: UpcomingKind,
    val merchant: String,
    val merchantKey: String,
    val amountPaise: Long,
    val dueDate: LocalDate,
    val revisionOfAmountPaise: Long? = null,
    val revisionOfDate: LocalDate? = null
)

internal data class UpcomingCancellation(
    val kind: UpcomingKind,
    val merchantKey: String,
    val amountPaise: Long,
    val dueDate: LocalDate
)

internal data class PreviousNotice(val messageId: Long, val date: LocalDate, val paise: Long)

internal data class UpcomingRow(
    val message: MessageEntity,
    val kind: UpcomingKind,
    val merchant: String,
    val merchantKey: String,
    val amountPaise: Long,
    val dueDate: LocalDate,
    val canRemind: Boolean,
    val remindOn: Boolean,
    val daysEarly: Int = 0,
    val earlier: List<PreviousNotice> = emptyList()
) {
    val amountLabel: String get() = formatInrPaise(amountPaise)

    val watchKey: String
        get() = upcomingWorkName(kind, message.sender + "|" + merchantKey, 0L, 0L)

    val uniqueName: String
        get() = upcomingWorkName(kind, message.sender + "|" + merchantKey, amountPaise, dueDate.toEpochDay())

    val contentToken: String
        get() = "${message.id}|${kind.name}|$merchantKey|$amountPaise|${dueDate.toEpochDay()}|$daysEarly"
}

internal fun merchantKey(merchant: String): String {
    return merchant.lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
        .replace(Regex(" +"), " ")
}

internal fun occurrenceKey(
    kind: UpcomingKind,
    merchantKey: String,
    amountPaise: Long,
    epochDay: Long
): String = "${kind.name}|$merchantKey|$amountPaise|$epochDay"

internal fun formatInrPaise(paise: Long): String {
    val negative = paise < 0
    val abs = kotlin.math.abs(paise)
    val rupees = abs / 100
    val frac = (abs % 100).toInt()
    val digits = rupees.toString()
    val grouped = if (digits.length <= 3) {
        digits
    } else {
        val head = digits.length - 3
        val prefix = digits.substring(0, head)
        val tail = digits.substring(head)
        val groups = prefix.reversed().chunked(2).joinToString(",")
        groups.reversed() + "," + tail
    }
    val sign = if (negative) "-" else ""
    return "$sign₹$grouped.${frac.toString().padStart(2, '0')}"
}

internal fun plainInr(paise: Long): String {
    val rupees = paise / 100
    val frac = (kotlin.math.abs(paise) % 100).toInt()
    return "$rupees.${frac.toString().padStart(2, '0')}"
}

internal fun editableDate(date: LocalDate): String {
    return date.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US))
}

internal fun upcomingWorkName(
    kind: UpcomingKind,
    merchantKey: String,
    amountPaise: Long,
    epochDay: Long
): String {
    val raw = "${kind.name}|$merchantKey|$amountPaise|$epochDay"
    val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
    val hex = digest.take(8).joinToString(separator = "") { byte ->
        "%02x".format(byte.toInt() and 0xFF)
    }
    return "upcoming_$hex"
}

internal const val UPCOMING_LOOKBACK_DAYS = 400L
internal const val REMIND_HOUR = 9
internal const val EARLY_SLACK_MS = 15L * 60L * 1000L
internal const val MAX_INITIAL_DELAY_MS = 350L * 24L * 60L * 60L * 1000L

internal const val ACTION_REMIND_ON = "remind_on"
internal const val ACTION_REMIND_OFF = "remind_off"
internal const val ACTION_PAID = "paid"
internal const val ACTION_IGNORE = "ignore"
internal const val ACTION_EDIT = "edit"
