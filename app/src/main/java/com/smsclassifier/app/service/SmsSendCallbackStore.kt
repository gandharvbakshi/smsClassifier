package com.smsclassifier.app.service

import android.content.Context

internal enum class SmsSendOutcome { WAITING, SENT, FAILED }

internal data class SmsSendProgress(val acknowledgedParts: Set<Int> = emptySet()) {
    fun outcome(part: Int, partCount: Int, successful: Boolean): SmsSendOutcome? {
        if (part !in 0 until partCount || part in acknowledgedParts) return null
        if (!successful) return SmsSendOutcome.FAILED
        return if (acknowledgedParts.size + 1 == partCount) SmsSendOutcome.SENT else SmsSendOutcome.WAITING
    }
}

/** Process-death recovery for the platform's one-shot callbacks, keyed by send attempt. */
internal object SmsSendCallbackStore {
    internal const val PREFS = "sms_send_callbacks"
    private const val MAX_AGE_MS = 7 * 24 * 60 * 60 * 1000L

    @Synchronized
    fun start(context: Context, sendId: String, startedAt: Long) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        prefs.all.forEach { (id, value) ->
            val previousStart = (value as? String)?.substringBefore(':')?.toLongOrNull()
            if (previousStart == null || startedAt - previousStart > MAX_AGE_MS) editor.remove(id)
        }
        editor.putString(sendId, "$startedAt:").apply()
    }

    @Synchronized
    fun cancel(context: Context, sendId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(sendId).apply()
    }

    @Synchronized
    fun record(context: Context, sendId: String, part: Int, partCount: Int, successful: Boolean): SmsSendOutcome? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(sendId, null) ?: return null
        val acknowledgedParts = saved.substringAfter(':').split(',').mapNotNull { it.toIntOrNull() }.toSet()
        val outcome = SmsSendProgress(acknowledgedParts).outcome(part, partCount, successful) ?: return null
        val editor = prefs.edit()
        if (outcome == SmsSendOutcome.WAITING) {
            val startedAt = saved.substringBefore(':')
            val updatedParts = (acknowledgedParts + part).joinToString(",")
            editor.putString(sendId, "$startedAt:$updatedParts")
        } else {
            editor.remove(sendId)
        }
        editor.commit()
        return outcome
    }
}
