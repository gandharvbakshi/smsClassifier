package com.smsclassifier.app.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import com.smsclassifier.app.AppContainer

class CopyOtpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val otpCode = intent.getStringExtra(EXTRA_OTP_CODE).orEmpty()
        if (otpCode.isBlank()) return

        val clipboard = context.getSystemService<android.content.ClipboardManager>() ?: return
        val clip = android.content.ClipData.newPlainText("OTP", otpCode)
        if (runCatching { clipboard.setPrimaryClip(clip) }.isFailure) return
        runCatching { AppContainer.telemetry.logOtpCopied("notification") }
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        if (notificationId != -1) {
            NotificationManagerCompat.from(context).cancel(notificationId)
        }
        Toast.makeText(context, "OTP copied to clipboard", Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_OTP_CODE = "otpCode"
        const val EXTRA_NOTIFICATION_ID = "notificationId"
    }
}

