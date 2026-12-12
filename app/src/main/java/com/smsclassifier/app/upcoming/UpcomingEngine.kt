package com.smsclassifier.app.upcoming

import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.util.ArrivalRisk
import com.smsclassifier.app.util.SenderNameResolver
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object UpcomingEngine {
    fun sinceMillis(nowMillis: Long, zone: ZoneId): Long {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        return today.minusDays(UPCOMING_LOOKBACK_DAYS).atStartOfDay(zone).toInstant().toEpochMilli()
    }

    fun rows(
        messages: List<MessageEntity>,
        prefs: UpcomingPrefsSnapshot,
        today: LocalDate
    ): List<UpcomingRow> {
        val trusted = mutableListOf<MessageEntity>()
        val untrusted = mutableListOf<MessageEntity>()
        for (message in messages) {
            if (message.type != 1) continue
            val blocked = ArrivalRisk.reason(message.body) != null
            if (UpcomingRiskPolicy.exclusionReason(message, blocked) != null) continue
            if (UpcomingRiskPolicy.hasReminderEvidence(message, blocked)) {
                trusted.add(message)
            } else {
                untrusted.add(message)
            }
        }
        val trustedResolution = UpcomingDuplicatePolicy.resolve(trusted)
        val untrustedResolution = UpcomingDuplicatePolicy.resolve(untrusted)
        val trustedPairs = trustedResolution.kept.map { Triple(it.message.sender, it.notice.merchantKey, it.notice.kind) }.toSet()
        val extras = untrustedResolution.kept.filter { item ->
            val key = item.message.sender + "|" + occurrenceKey(
                item.notice.kind,
                item.notice.merchantKey,
                item.notice.amountPaise,
                item.notice.dueDate.toEpochDay()
            )
            key !in trustedResolution.cancelledKeys &&
                Triple(item.message.sender, item.notice.merchantKey, item.notice.kind) !in trustedPairs
        }
        // Compare dated notices from the same sender only. These are bills, not evidence of payment.
        val history = trustedResolution.kept.groupBy {
            Triple(it.message.sender, it.notice.merchantKey, it.notice.kind)
        }
        return (trustedResolution.kept + extras).mapNotNull { resolved ->
            val row = toRow(resolved, prefs, today) ?: return@mapNotNull null
            if (!row.canRemind) return@mapNotNull row
            val previous = history[Triple(row.message.sender, row.merchantKey, row.kind)].orEmpty()
                .filter { it.message.id != row.message.id }
                .map { earlier ->
                    val correction = prefs.byMessageId[earlier.message.id]
                    PreviousNotice(earlier.message.id,
                        correction?.dueEpochDay?.let { LocalDate.ofEpochDay(it) } ?: earlier.notice.dueDate,
                        correction?.amountPaise ?: earlier.notice.amountPaise)
                }
                .filter { it.date < today && it.date < row.dueDate }
                .groupBy { it.date }.values.mapNotNull { it.singleOrNull() }
                .sortedByDescending { it.date }.take(12)
            row.copy(earlier = previous)
        }.sortedWith(compareBy({ it.dueDate }, { it.merchantKey }, { it.message.id }))
    }

    private fun toRow(
        resolved: ResolvedUpcoming,
        prefs: UpcomingPrefsSnapshot,
        today: LocalDate
    ): UpcomingRow? {
        val notice = resolved.notice
        if (notice.merchantKey in prefs.ignoredMerchants) return null
        val pref = prefs.byMessageId[resolved.message.id] ?: OccurrencePref()
        if (pref.paid) return null
        val amount = pref.amountPaise ?: notice.amountPaise
        val due = pref.dueEpochDay?.let { LocalDate.ofEpochDay(it) } ?: notice.dueDate
        if (amount <= 0L || due < today) return null
        val blocked = ArrivalRisk.reason(resolved.message.body) != null
        val canRemind = UpcomingRiskPolicy.hasReminderEvidence(resolved.message, blocked)
        return UpcomingRow(
            message = resolved.message,
            kind = notice.kind,
            merchant = notice.merchant,
            merchantKey = notice.merchantKey,
            amountPaise = amount,
            dueDate = due,
            canRemind = canRemind,
            remindOn = pref.remind && canRemind,
            daysEarly = pref.daysEarly
        )
    }
}

internal fun reminderTitle(merchant: String): String = "Upcoming · $merchant"

internal fun reminderText(row: UpcomingRow, locale: Locale): String {
    val date = row.dueDate.format(DateTimeFormatter.ofPattern("d MMM yyyy", locale))
    val sender = SenderNameResolver.resolve(row.message.sender)
    return "${row.amountLabel} for ${row.merchant} is dated $date in an SMS from $sender. " +
        "This alert does not pay or cancel a mandate."
}
