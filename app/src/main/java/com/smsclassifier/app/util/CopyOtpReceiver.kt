package com.smsclassifier.app.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CopyOtpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val otpCode = intent.getStringExtra(EXTRA_OTP_CODE).orEmpty()
        if (otpCode.isBlank()) return
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        val pending = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (copyBlocked(appContext, notificationId)) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            appContext,
                            "Copy is unavailable for this message",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    copyCode(appContext, otpCode, notificationId)
                }
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun copyBlocked(context: Context, notificationId: Int): Boolean {
        if (notificationId == -1) return false
        val message = runCatching {
            AppDatabase.getDatabase(context).messageDao().getById(notificationId.toLong())
        }.getOrNull() ?: return false
        return ArrivalRisk.blocksQuickCopy(
            message.body,
            ClassificationUtils.requiresCaution(message)
        )
    }

    private fun copyCode(context: Context, otpCode: String, notificationId: Int) {
        val clipboard = context.getSystemService<android.content.ClipboardManager>() ?: return
        val clip = android.content.ClipData.newPlainText("OTP", otpCode)
        if (runCatching { clipboard.setPrimaryClip(clip) }.isFailure) return
        runCatching { AppContainer.telemetry.logOtpCopied("notification") }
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
