package com.smsclassifier.app.util

import android.content.Context
import java.security.MessageDigest

object InboxPrefs {
    private fun settings(context: Context) = context.getSharedPreferences("inbox_display", Context.MODE_PRIVATE)
    private fun key(sender: String) = "mute_" + MessageDigest.getInstance("SHA-256")
        .digest(sender.toByteArray()).joinToString("") { "%02x".format(it) }
    fun muted(context: Context, sender: String) = settings(context).getBoolean(key(sender), false)
    fun mute(context: Context, sender: String, value: Boolean) {
        settings(context).edit().putBoolean(key(sender), value).apply()
    }
    fun compact(context: Context) = settings(context).getBoolean("compact", false)
    fun setCompact(context: Context, value: Boolean) {
        settings(context).edit().putBoolean("compact", value).apply()
    }
}
