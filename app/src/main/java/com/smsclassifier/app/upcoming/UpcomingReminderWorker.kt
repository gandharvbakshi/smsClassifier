package com.smsclassifier.app.upcoming

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.smsclassifier.app.data.AppDatabase
import com.smsclassifier.app.util.AppLog
import com.smsclassifier.app.util.NotificationHelper
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.time.ZoneId

class UpcomingReminderWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        return try {
            val messageId = inputData.getLong(KEY_MESSAGE_ID, -1L)
            val uniqueName = inputData.getString(KEY_NAME).orEmpty()
            val token = inputData.getString(KEY_TOKEN).orEmpty()
            if (messageId < 0L || uniqueName.isBlank() || token.isBlank()) return Result.success()
            val zone = ZoneId.systemDefault()
            val now = System.currentTimeMillis()
            val messages = AppDatabase.getDatabase(applicationContext)
                .messageDao()
                .observeUpcoming(UpcomingEngine.sinceMillis(now, zone))
                .first()
            val prefs = UpcomingPreferenceStore.from(applicationContext).read()
            when (
                val decision = UpcomingDeliveryPolicy.decide(
                    messages = messages,
                    prefs = prefs,
                    messageId = messageId,
                    uniqueName = uniqueName,
                    contentToken = token,
                    nowMillis = now,
                    zone = zone,
                    locale = Locale.getDefault()
                )
            ) {
                DeliveryDecision.Drop -> Result.success()
                is DeliveryDecision.Wait -> {
                    UpcomingReminderScheduler.enqueue(applicationContext, decision.plan, now)
                    Result.success()
                }
                is DeliveryDecision.Notify -> {
                    // Work may be re-enqueued when a screen is reopened. Never replay a delivered alert.
                    val delivered = applicationContext.getSharedPreferences("delivered_reminders", Context.MODE_PRIVATE)
                    val marker = "$uniqueName-$messageId"
                    if (!delivered.contains(marker) && UpcomingReminderNotifier.show(applicationContext, decision.plan)) {
                        val edit = delivered.edit()
                        delivered.all.forEach { (key, value) ->
                            if (value is Long && value < now - TimeUnit.DAYS.toMillis(420)) edit.remove(key)
                        }
                        edit.putLong(marker, now).apply()
                    }
                    Result.success()
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            AppLog.e(TAG, "Upcoming reminder recheck failed: ${error.javaClass.simpleName}")
            if (runAttemptCount >= 3) Result.success() else Result.retry()
        }
    }

    companion object {
        const val KEY_MESSAGE_ID = "messageId"
        const val KEY_NAME = "uniqueName"
        const val KEY_TOKEN = "contentToken"
        private const val TAG = "UpcomingReminder"
    }
}

internal object UpcomingReminderScheduler {
    fun apply(context: Context, commands: List<ScheduleCommand>) {
        try {
            val work = WorkManager.getInstance(context.applicationContext)
            val now = System.currentTimeMillis()
            for (command in commands) {
                when (command) {
                    is ScheduleCommand.Cancel -> work.cancelUniqueWork(command.uniqueName)
                    is ScheduleCommand.Enqueue -> enqueue(work, command.plan, now)
                }
            }
        } catch (error: Exception) {
            AppLog.e(TAG, "Could not update upcoming reminders: ${error.javaClass.simpleName}")
        }
    }

    fun enqueue(context: Context, plan: ReminderPlan, nowMillis: Long) {
        try {
            enqueue(WorkManager.getInstance(context.applicationContext), plan, nowMillis)
        } catch (error: Exception) {
            AppLog.e(TAG, "Could not schedule upcoming reminder: ${error.javaClass.simpleName}")
        }
    }

    private fun enqueue(work: WorkManager, plan: ReminderPlan, nowMillis: Long) {
        val request = OneTimeWorkRequestBuilder<UpcomingReminderWorker>()
            .setInitialDelay(UpcomingSchedulePolicy.initialDelayMs(plan.fireAtMillis, nowMillis), TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build()
            )
            .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES)
            .setInputData(
                workDataOf(
                    UpcomingReminderWorker.KEY_MESSAGE_ID to plan.messageId,
                    UpcomingReminderWorker.KEY_NAME to plan.uniqueName,
                    UpcomingReminderWorker.KEY_TOKEN to plan.contentToken
                )
            )
            .addTag(TAG)
            .build()
        work.enqueueUniqueWork(plan.uniqueName, ExistingWorkPolicy.REPLACE, request)
    }

    private const val TAG = "upcoming_reminder"
}

internal object UpcomingReminderNotifier {
    private const val CHANNEL_ID = "upcoming_reminders"

    fun show(context: Context, plan: ReminderPlan): Boolean {
        if (plan.text.contains("http", ignoreCase = true) || plan.title.contains("http", ignoreCase = true)) {
            return false
        }
        val appContext = context.applicationContext
        val manager = NotificationManagerCompat.from(appContext)
        if (!manager.areNotificationsEnabled()) return false
        if (
            android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val notificationManager = appContext.getSystemService(NotificationManager::class.java)
        notificationManager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Upcoming bill reminders",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Private on-phone reminders for SMS bill and debit dates you turned on."
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
        )
        val open = PendingIntent.getActivity(
            appContext,
            requestCode(plan.messageId),
            NotificationHelper.messageContentIntent(appContext, plan.messageId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(plan.title)
            .setContentText(plan.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(plan.text))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        manager.notify("upcoming", notificationId(plan.messageId), notification)
        return true
    }

    private fun requestCode(messageId: Long): Int = (messageId xor (messageId ushr 32)).toInt()

    private fun notificationId(messageId: Long): Int = (requestCode(messageId) and 0x0FFFFFFF) + 1_000_000
}
