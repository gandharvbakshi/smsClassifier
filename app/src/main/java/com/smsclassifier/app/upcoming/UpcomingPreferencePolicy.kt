package com.smsclassifier.app.upcoming

import android.content.Context
import android.content.SharedPreferences

internal data class OccurrencePref(
    val remind: Boolean = false,
    val paid: Boolean = false,
    val amountPaise: Long? = null,
    val dueEpochDay: Long? = null,
    val daysEarly: Int = 0
) {
    val isEmpty: Boolean
        get() = !remind && !paid && amountPaise == null && dueEpochDay == null
}

internal data class UndoRecord(
    val messageId: Long,
    val previous: OccurrencePref?,
    val ignoredMerchants: Set<String>,
    val action: String
)

internal data class UpcomingPrefsSnapshot(
    val byMessageId: Map<Long, OccurrencePref> = emptyMap(),
    val ignoredMerchants: Set<String> = emptySet(),
    val undo: UndoRecord? = null,
    val scheduledNames: Set<String> = emptySet()
)

internal object UpcomingPreferencePolicy {
    fun setRemind(snapshot: UpcomingPrefsSnapshot, messageId: Long, on: Boolean, daysEarly: Int = 0): UpcomingPrefsSnapshot {
        return push(snapshot, messageId, if (on) ACTION_REMIND_ON else ACTION_REMIND_OFF) { pref ->
            pref.copy(remind = on, paid = if (on) false else pref.paid,
                daysEarly = if (on && daysEarly in setOf(1, 3)) daysEarly else 0)
        }
    }

    fun markPaid(snapshot: UpcomingPrefsSnapshot, messageId: Long): UpcomingPrefsSnapshot {
        return push(snapshot, messageId, ACTION_PAID) { pref ->
            pref.copy(paid = true, remind = false)
        }
    }

    fun ignoreMerchant(
        snapshot: UpcomingPrefsSnapshot,
        messageId: Long,
        merchantKey: String
    ): UpcomingPrefsSnapshot {
        return push(
            snapshot,
            messageId,
            ACTION_IGNORE,
            snapshot.ignoredMerchants + merchantKey
        ) { pref ->
            pref.copy(remind = false)
        }
    }

    fun edit(
        snapshot: UpcomingPrefsSnapshot,
        messageId: Long,
        amountPaise: Long,
        dueEpochDay: Long
    ): UpcomingPrefsSnapshot {
        return push(snapshot, messageId, ACTION_EDIT) { pref ->
            pref.copy(amountPaise = amountPaise, dueEpochDay = dueEpochDay)
        }
    }

    fun undo(snapshot: UpcomingPrefsSnapshot): UpcomingPrefsSnapshot {
        val record = snapshot.undo ?: return snapshot
        val map = snapshot.byMessageId.toMutableMap()
        val previous = record.previous
        if (previous == null || previous.isEmpty) map.remove(record.messageId) else map[record.messageId] = previous
        return snapshot.copy(
            byMessageId = map,
            ignoredMerchants = record.ignoredMerchants,
            undo = null
        )
    }

    private fun push(
        snapshot: UpcomingPrefsSnapshot,
        messageId: Long,
        action: String,
        ignored: Set<String> = snapshot.ignoredMerchants,
        transform: (OccurrencePref) -> OccurrencePref
    ): UpcomingPrefsSnapshot {
        val current = snapshot.byMessageId[messageId]
        val updated = transform(current ?: OccurrencePref())
        val map = snapshot.byMessageId.toMutableMap()
        if (updated.isEmpty) map.remove(messageId) else map[messageId] = updated
        return snapshot.copy(
            byMessageId = map,
            ignoredMerchants = ignored,
            undo = UndoRecord(
                messageId = messageId,
                previous = current,
                ignoredMerchants = snapshot.ignoredMerchants,
                action = action
            )
        )
    }
}

internal object UpcomingPrefsCodec {
    fun encode(snapshot: UpcomingPrefsSnapshot): String {
        val lines = mutableListOf("v1")
        snapshot.byMessageId.toSortedMap().forEach { (id, pref) ->
            lines.add(
                listOf(
                    "m",
                    id.toString(),
                    if (pref.remind) "1" else "0",
                    if (pref.paid) "1" else "0",
                    pref.amountPaise?.toString() ?: "-",
                    pref.dueEpochDay?.toString() ?: "-",
                    pref.daysEarly.toString()
                ).joinToString("\t")
            )
        }
        snapshot.ignoredMerchants.filter { it.isNotBlank() && !it.contains('\t') && !it.contains('\n') }
            .sorted()
            .forEach { lines.add("i\t$it") }
        snapshot.undo?.let { undo ->
            val previous = undo.previous
            lines.add(
                listOf(
                    "u",
                    undo.messageId.toString(),
                    undo.action,
                    when {
                        previous == null -> "-"
                        previous.remind -> "1"
                        else -> "0"
                    },
                    when {
                        previous == null -> "-"
                        previous.paid -> "1"
                        else -> "0"
                    },
                    previous?.amountPaise?.toString() ?: "-",
                    previous?.dueEpochDay?.toString() ?: "-",
                    undo.ignoredMerchants.sorted().joinToString("\u001f"),
                    (previous?.daysEarly ?: 0).toString()
                ).joinToString("\t")
            )
        }
        snapshot.scheduledNames.filter { SCHEDULED.matches(it) }.sorted().forEach { lines.add("s\t$it") }
        return lines.joinToString("\n")
    }

    fun decode(raw: String): UpcomingPrefsSnapshot {
        val lines = raw.lines()
        if (lines.firstOrNull() != "v1") return UpcomingPrefsSnapshot()
        val prefs = mutableMapOf<Long, OccurrencePref>()
        val ignored = mutableSetOf<String>()
        val scheduled = mutableSetOf<String>()
        var undo: UndoRecord? = null
        for (line in lines.drop(1)) {
            val parts = line.split('\t')
            when (parts.firstOrNull()) {
                "m" -> decodePref(parts)?.let { (id, pref) -> prefs[id] = pref }
                "i" -> parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { ignored.add(it) }
                "u" -> undo = decodeUndo(parts)
                "s" -> parts.getOrNull(1)?.takeIf { SCHEDULED.matches(it) }?.let { scheduled.add(it) }
            }
        }
        return UpcomingPrefsSnapshot(prefs, ignored, undo, scheduled)
    }

    private fun decodePref(parts: List<String>): Pair<Long, OccurrencePref>? {
        if (parts.size < 6) return null
        val id = parts[1].toLongOrNull() ?: return null
        val pref = OccurrencePref(
            remind = parts[2] == "1",
            paid = parts[3] == "1",
            amountPaise = parts[4].toLongOrNull(),
            dueEpochDay = parts[5].toLongOrNull(),
            daysEarly = parts.getOrNull(6)?.toIntOrNull()?.takeIf { it == 1 || it == 3 } ?: 0
        )
        return id to pref
    }

    private fun decodeUndo(parts: List<String>): UndoRecord? {
        if (parts.size < 8) return null
        val id = parts[1].toLongOrNull() ?: return null
        val action = parts[2]
        if (!action.matches(Regex("[a-z_]+"))) return null
        val previous = if (parts[3] == "-") {
            null
        } else {
            OccurrencePref(
                remind = parts[3] == "1",
                paid = parts[4] == "1",
                amountPaise = parts[5].toLongOrNull(),
                dueEpochDay = parts[6].toLongOrNull(),
                daysEarly = parts.getOrNull(8)?.toIntOrNull()?.takeIf { it == 1 || it == 3 } ?: 0
            )
        }
        val ignored = parts[7].split('\u001f').filter { it.isNotBlank() }.toSet()
        return UndoRecord(id, previous, ignored, action)
    }

    private val SCHEDULED = Regex("""upcoming_[0-9a-f]{16}""")
}

internal class UpcomingPreferenceStore private constructor(
    private val preferences: SharedPreferences
) {
    fun read(): UpcomingPrefsSnapshot = update { it }

    fun update(block: (UpcomingPrefsSnapshot) -> UpcomingPrefsSnapshot): UpcomingPrefsSnapshot {
        synchronized(lock) {
            val current = UpcomingPrefsCodec.decode(preferences.getString(KEY, "").orEmpty())
            val next = block(current)
            if (next != current) {
                preferences.edit().putString(KEY, UpcomingPrefsCodec.encode(next)).apply()
            }
            return next
        }
    }

    companion object {
        private const val PREFS = "upcoming_local_prefs"
        private const val KEY = "snapshot"
        private val lock = Any()

        fun from(context: Context): UpcomingPreferenceStore {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return UpcomingPreferenceStore(prefs)
        }
    }
}
