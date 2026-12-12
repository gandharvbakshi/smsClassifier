package com.smsclassifier.app.upcoming

import com.smsclassifier.app.data.MessageEntity
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

internal data class ReminderPlan(
    val uniqueName: String,
    val messageId: Long,
    val contentToken: String,
    val fireAtMillis: Long,
    val title: String,
    val text: String
)

internal sealed class ScheduleCommand {
    data class Enqueue(val plan: ReminderPlan) : ScheduleCommand()
    data class Cancel(val uniqueName: String) : ScheduleCommand()
}

internal sealed class DeliveryDecision {
    data object Drop : DeliveryDecision()
    data class Wait(val plan: ReminderPlan) : DeliveryDecision()
    data class Notify(val plan: ReminderPlan) : DeliveryDecision()
}

internal object UpcomingSchedulePolicy {
    fun commands(
        rows: List<UpcomingRow>,
        knownNames: Set<String>,
        nowMillis: Long,
        zone: ZoneId
    ): List<ScheduleCommand> {
        val today = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(nowMillis), zone).toLocalDate()
        val active = rows.filter { it.remindOn && !it.dueDate.isBefore(today) }
        val activeNames = active.map { it.uniqueName }.toSet()
        val enqueue = active.map { row ->
            ScheduleCommand.Enqueue(planFor(row, zone))
        }
        val cancel = (knownNames - activeNames).map { ScheduleCommand.Cancel(it) }
        return enqueue + cancel
    }

    fun planFor(row: UpcomingRow, zone: ZoneId, locale: Locale = Locale.getDefault()): ReminderPlan {
        return ReminderPlan(
            uniqueName = row.uniqueName,
            messageId = row.message.id,
            contentToken = row.contentToken,
            fireAtMillis = fireAt(row.dueDate.minusDays(row.daysEarly.toLong()), zone),
            title = reminderTitle(row.merchant),
            text = reminderText(row, locale)
        )
    }

    fun fireAt(dueDate: LocalDate, zone: ZoneId): Long {
        return dueDate.atTime(REMIND_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
    }

    fun initialDelayMs(fireAtMillis: Long, nowMillis: Long): Long {
        val delta = fireAtMillis - nowMillis
        if (delta <= 0L) return 0L
        return delta.coerceAtMost(MAX_INITIAL_DELAY_MS)
    }
}

internal object UpcomingDeliveryPolicy {
    fun decide(
        messages: List<MessageEntity>,
        prefs: UpcomingPrefsSnapshot,
        messageId: Long,
        uniqueName: String,
        contentToken: String,
        nowMillis: Long,
        zone: ZoneId,
        locale: Locale = Locale.US
    ): DeliveryDecision {
        val today = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(nowMillis), zone).toLocalDate()
        val row = UpcomingEngine.rows(messages, prefs, today).firstOrNull { candidate ->
            candidate.message.id == messageId &&
                candidate.uniqueName == uniqueName &&
                candidate.contentToken == contentToken &&
                candidate.remindOn
        } ?: return DeliveryDecision.Drop
        val fire = UpcomingSchedulePolicy.fireAt(row.dueDate.minusDays(row.daysEarly.toLong()), zone)
        val end = row.dueDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        if (nowMillis >= end) return DeliveryDecision.Drop
        val plan = UpcomingSchedulePolicy.planFor(row, zone, locale)
        if (nowMillis + EARLY_SLACK_MS < fire) return DeliveryDecision.Wait(plan)
        return DeliveryDecision.Notify(plan)
    }
}
