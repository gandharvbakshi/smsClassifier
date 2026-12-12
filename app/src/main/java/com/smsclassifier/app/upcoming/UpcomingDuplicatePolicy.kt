package com.smsclassifier.app.upcoming

import com.smsclassifier.app.data.MessageEntity

internal data class ResolvedUpcoming(
    val message: MessageEntity,
    val notice: UpcomingNotice
)

internal data class DuplicateResolution(
    val kept: List<ResolvedUpcoming>,
    val cancelledKeys: Set<String>
)

/**
 * Same sender, merchant, amount, date, and kind collapse to the newest incoming SMS.
 * A newer SMS replaces or cancels an older one only when it states the old
 * amount and date, or states the full cancellation.
 */
internal object UpcomingDuplicatePolicy {
    fun resolve(messages: List<MessageEntity>): DuplicateResolution {
        val ordered = messages
            .filter { it.type == 1 && it.body.isNotBlank() }
            .sortedWith(compareBy({ it.ts }, { it.id }))
        val slots = linkedMapOf<String, ResolvedUpcoming>()
        val removed = mutableSetOf<String>()
        for (message in ordered) {
            val cancellation = UpcomingNoticeParser.parseCancellation(message.body)
            if (cancellation != null) {
                val key = message.sender + "|" + occurrenceKey(
                    cancellation.kind,
                    cancellation.merchantKey,
                    cancellation.amountPaise,
                    cancellation.dueDate.toEpochDay()
                )
                val existing = slots[key]
                if (existing == null || isNewer(message, existing.message)) {
                    slots.remove(key)
                    removed.add(key)
                }
                continue
            }
            val notice = UpcomingNoticeParser.parse(message.body) ?: continue
            val previousAmount = notice.revisionOfAmountPaise
            val previousDate = notice.revisionOfDate
            if (previousAmount != null && previousDate != null) {
                val oldKey = message.sender + "|" + occurrenceKey(
                    notice.kind,
                    notice.merchantKey,
                    previousAmount,
                    previousDate.toEpochDay()
                )
                val existing = slots[oldKey]
                if (existing != null && isNewer(message, existing.message)) {
                    slots.remove(oldKey)
                    removed.add(oldKey)
                }
            }
            val key = message.sender + "|" + occurrenceKey(
                notice.kind,
                notice.merchantKey,
                notice.amountPaise,
                notice.dueDate.toEpochDay()
            )
            val existing = slots[key]
            if (existing == null || isNewer(message, existing.message)) {
                slots[key] = ResolvedUpcoming(message, notice)
                removed.remove(key)
            }
        }
        val kept = slots.values.sortedWith(compareBy({ it.notice.dueDate }, { it.message.id }))
        return DuplicateResolution(kept, removed)
    }

    private fun isNewer(candidate: MessageEntity, current: MessageEntity): Boolean {
        return candidate.ts > current.ts || (candidate.ts == current.ts && candidate.id > current.id)
    }
}
