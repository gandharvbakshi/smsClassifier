package com.smsclassifier.app.util

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.smsclassifier.app.BuildConfig
import com.smsclassifier.app.MainActivity
import com.smsclassifier.app.R
import com.smsclassifier.app.classification.HeuristicOtpClassifier
import com.smsclassifier.app.data.AppDatabase
import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.data.NotificationDebugLogEntity
import com.smsclassifier.app.data.SettingsRepository
import com.smsclassifier.app.util.ClassificationUtils.extractOtpForCopy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Builds rich SMS notifications. For OTP messages we use a prominent layout with the
 * OTP code rendered in very large bold text so it can be read at a glance from the
 * lock screen / notification shade.
 */
object NotificationHelper {
    private const val CHANNEL_ID_DEFAULT = "sms_notifications"
    private const val CHANNEL_NAME_DEFAULT = "SMS Notifications"
    private const val CHANNEL_ID_OTP = "sms_otp_notifications"
    private const val CHANNEL_NAME_OTP = "OTP Notifications"
    private const val NOTIFICATION_GROUP = "sms_group"
    private const val EXTRA_CAUTION = "smsclassifier.caution"
    private val escalated = object : LinkedHashMap<Long, Boolean>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?) = size > 256
    }
    const val ACTION_REPLY = "com.smsclassifier.app.action.REPLY"
    const val EXTRA_REPLY_MESSAGE_ID = "replyMessageId"
    const val ACTION_OPEN_MESSAGE = "com.smsclassifier.app.action.OPEN_MESSAGE"
    const val EXTRA_OPEN_MESSAGE_ID = "openMessageId"

    internal fun messageContentIntent(context: Context, messageId: Long): Intent =
        Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_MESSAGE
            data = Uri.parse("smsclassifier://notification/message/$messageId")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_MESSAGE_ID, messageId)
        }

    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val defaultChannel = NotificationChannel(
            CHANNEL_ID_DEFAULT,
            CHANNEL_NAME_DEFAULT,
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Notifications for incoming SMS messages"
            enableVibration(true)
            enableLights(true)
        }
        notificationManager.createNotificationChannel(defaultChannel)

        val otpChannel = NotificationChannel(
            CHANNEL_ID_OTP,
            CHANNEL_NAME_OTP,
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "High-priority notifications for OTP / verification codes"
            enableVibration(true)
            enableLights(true)
            setBypassDnd(false)
        }
        notificationManager.createNotificationChannel(otpChannel)
    }

    fun showNewMessageNotification(
        context: Context,
        messageId: Long,
        sender: String,
        body: String,
        threadId: Long
    ) {
        createNotificationChannel(context)

        val notificationManager = NotificationManagerCompat.from(context)
        if (!notificationManager.areNotificationsEnabled()) {
            AppLog.w("NotificationHelper", "Notifications are disabled by user")
            return
        }

        val muted = runCatching { InboxPrefs.muted(context, sender) }.getOrDefault(false)
        val plan = ArrivalRisk.plan(body, muted)
        if (!plan.notify) {
            AppLog.d("NotificationHelper", "Notification suppressed")
            return
        }

        val heuristic = HeuristicOtpClassifier.classify(body, sender)
        val otpCode = if (plan.quickActions) extractOtpForCopy(body, sender, null) else null
        val channelId = if (otpCode != null && plan.reason == null) CHANNEL_ID_OTP else CHANNEL_ID_DEFAULT
        val otpPresentation = otpCode?.let {
            OtpIntentResolver.resolve(
                otpIntent = heuristic.suggestedIntent,
                sender = sender,
                body = body
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = notificationManager.getNotificationChannel(channelId)
            if (channel?.importance == NotificationManager.IMPORTANCE_NONE) {
                AppLog.w("NotificationHelper", "Notification channel is disabled")
                return
            }
        }

        AppLog.d("NotificationHelper", "Showing notification for message $messageId")

        // Show immediately with raw sender, then update with contact name if found.
        renderNotification(
            context = context,
            messageId = messageId,
            displayName = SenderNameResolver.resolve(sender),
            sender = sender,
            body = body,
            threadId = threadId,
            otpCode = otpCode,
            channelId = channelId,
            otpPresentation = otpPresentation,
            riskReason = plan.reason,
            allowQuickActions = plan.quickActions,
            silentUpdate = false
        )

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val contactName = ContactHelper.getContactName(context, sender)
                if (contactName.isNullOrBlank() || contactName == sender) return@launch
                if (!ArrivalRisk.mayUpdatePostedAlert(isAlertPosted(context, messageId))) return@launch
                val latest = runCatching {
                    AppDatabase.getDatabase(context.applicationContext).messageDao().getById(messageId)
                }.getOrNull()
                val latestBody = latest?.body ?: body
                val caution = latest != null && ClassificationUtils.requiresCaution(latest)
                val reason = ArrivalRisk.reason(latestBody)
                    ?: if (caution) firstStoredReason(latest?.reasonsJson) ?: ArrivalRisk.CAUTION_TEXT else null
                val quick = reason == null && !caution
                val latestSender = latest?.sender ?: sender
                val latestOtp = if (quick) extractOtpForCopy(latestBody, latestSender, latest?.isOtp) else null
                val latestChannel = if (latestOtp != null && reason == null) CHANNEL_ID_OTP else CHANNEL_ID_DEFAULT
                val presentation = latestOtp?.let {
                    OtpIntentResolver.resolve(
                        otpIntent = latest?.otpIntent ?: heuristic.suggestedIntent,
                        sender = latestSender,
                        body = latestBody
                    )
                }
                renderNotification(
                    context = context,
                    messageId = messageId,
                    displayName = contactName,
                    sender = latestSender,
                    body = latestBody,
                    threadId = latest?.threadId ?: threadId,
                    otpCode = latestOtp,
                    channelId = latestChannel,
                    otpPresentation = presentation,
                    riskReason = reason,
                    allowQuickActions = quick,
                    silentUpdate = true
                )
            } catch (_: Exception) {
                AppLog.w("NotificationHelper", "Failed to load contact name for notification")
            }
        }

        showSummaryNotification(context, channelId)
    }

    suspend fun escalateActiveAlert(context: Context, message: MessageEntity) {
        val reason = ArrivalRisk.reason(message.body)
            ?: if (ClassificationUtils.requiresCaution(message)) {
                firstStoredReason(message.reasonsJson) ?: ArrivalRisk.CAUTION_TEXT
            } else {
                return
            }
        if (!ArrivalRisk.mayUpdatePostedAlert(isAlertPosted(context, message.id))) return
        createNotificationChannel(context)
        val contactName = runCatching { ContactHelper.getContactName(context, message.sender) }.getOrNull()
        val displayName = contactName?.takeIf { it.isNotBlank() && it != message.sender }
            ?: SenderNameResolver.resolve(message.sender)
        renderNotification(
            context = context,
            messageId = message.id,
            displayName = displayName,
            sender = message.sender,
            body = message.body,
            threadId = message.threadId,
            otpCode = null,
            channelId = CHANNEL_ID_DEFAULT,
            otpPresentation = null,
            riskReason = reason,
            allowQuickActions = false,
            silentUpdate = true
        )
    }

    @Synchronized
    private fun renderNotification(
        context: Context,
        messageId: Long,
        displayName: String,
        sender: String,
        body: String,
        threadId: Long,
        otpCode: String?,
        channelId: String,
        otpPresentation: OtpIntentPresentation?,
        riskReason: String?,
        allowQuickActions: Boolean,
        silentUpdate: Boolean
    ) {
        val settingsRepository = SettingsRepository(context)
        val soundEnabled = settingsRepository.notificationSoundEnabled
        val vibrationEnabled = settingsRepository.notificationVibrationEnabled

        val intent = messageContentIntent(context, messageId)
        val pendingIntent = PendingIntent.getActivity(
            context,
            messageId.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setContentTitle(if (otpCode != null) "OTP from $displayName" else displayName)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setGroup(NOTIFICATION_GROUP)
            .setShowWhen(true)
            .setAllowSystemGeneratedContextualActions(false)

        val quickCode = otpCode?.takeIf { riskReason == null && allowQuickActions }
        if (quickCode != null) {
            val presentation = otpPresentation ?: OtpIntentResolver.resolve(
                otpIntent = null,
                sender = sender,
                body = body
            )
            val talkBackDescription = OtpIntentResolver.talkBackDescription(
                presentation = presentation,
                senderName = displayName,
                code = quickCode
            )
            val collapsed = RemoteViews(context.packageName, R.layout.notification_otp_collapsed)
            collapsed.setTextViewText(
                R.id.notif_otp_sender,
                "${presentation.label} from $displayName"
            )
            collapsed.setTextViewText(R.id.notif_otp_code, quickCode)
            collapsed.setContentDescription(R.id.notif_otp_code, talkBackDescription)

            val expanded = RemoteViews(context.packageName, R.layout.notification_otp_expanded)
            expanded.setTextViewText(R.id.notif_otp_sender, "OTP from $displayName")
            expanded.setTextViewText(R.id.notif_otp_code, quickCode)
            expanded.setTextViewText(R.id.notif_otp_purpose, presentation.label)
            expanded.setTextViewText(R.id.notif_otp_body, body)
            expanded.setTextViewText(R.id.notif_otp_warning, presentation.safetyMessage.orEmpty())
            expanded.setViewVisibility(
                R.id.notif_otp_warning,
                if (presentation.safetyMessage != null) View.VISIBLE else View.GONE
            )
            expanded.setContentDescription(R.id.notif_otp_code, talkBackDescription)

            builder
                .setContentTitle("${presentation.label} from $displayName")
                .setContentText("${presentation.label}: $quickCode")
                .setCustomContentView(collapsed)
                .setCustomBigContentView(expanded)
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())

            val copyOtpIntent = Intent(context, CopyOtpReceiver::class.java).apply {
                putExtra(CopyOtpReceiver.EXTRA_OTP_CODE, quickCode)
                putExtra(CopyOtpReceiver.EXTRA_NOTIFICATION_ID, messageId.toInt())
            }
            val copyOtpPendingIntent = PendingIntent.getBroadcast(
                context,
                (messageId + 30000).toInt(),
                copyOtpIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_menu_edit,
                "Copy OTP",
                copyOtpPendingIntent
            )
        } else {
            val warning = riskReason ?: if (!allowQuickActions) ArrivalRisk.CAUTION_TEXT else null
            val shownBody = if (warning != null) ArrivalRisk.hideLinks(body) else body
            if (warning != null) {
                builder
                    .setContentTitle("Review first · $displayName")
                    .setContentText(warning)
                    .setStyle(NotificationCompat.BigTextStyle().bigText("$warning\n$shownBody"))
            } else {
                builder
                    .setContentText(shownBody)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(shownBody))
            }

            val markReadIntent = Intent(context, MarkAsReadReceiver::class.java).apply {
                putExtra("threadId", threadId)
            }
            val markReadPendingIntent = PendingIntent.getBroadcast(
                context,
                (messageId + 20000).toInt(),
                markReadIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (warning == null && allowQuickActions && ReplyPolicy.recipient(sender) != null) {
                val replyIntent = Intent(context, MainActivity::class.java).apply {
                    action = ACTION_REPLY
                    data = Uri.parse("smsclassifier://notification/reply/$messageId")
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(EXTRA_REPLY_MESSAGE_ID, messageId)
                }
                val replyPendingIntent = PendingIntent.getActivity(
                    context,
                    (messageId + 10_000).toInt(),
                    replyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(android.R.drawable.ic_menu_send, "Reply", replyPendingIntent)
            }
            builder.addAction(android.R.drawable.ic_menu_view, "Mark as read", markReadPendingIntent)
        }

        if (silentUpdate || !soundEnabled) builder.setSilent(true)
        if (silentUpdate || !vibrationEnabled) builder.setVibrate(longArrayOf(0))
        if (silentUpdate) builder.setOnlyAlertOnce(true)

        val notification = builder.build()
        if (quickCode != null) {
            val label = otpPresentation?.label ?: "OTP"
            notification.extras.putCharSequence(
                NotificationCompat.EXTRA_BIG_TEXT,
                "$label\n$body"
            )
            notification.extras.putCharSequence(
                NotificationCompat.EXTRA_TEXT,
                "$label: $quickCode"
            )
        }
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            AppLog.w("NotificationHelper", "Notification permission is not granted")
            return
        }
        val caution = riskReason != null || !allowQuickActions
        if (silentUpdate) {
            val current = runCatching {
                context.getSystemService(NotificationManager::class.java)?.activeNotifications
                    ?.firstOrNull { it.id == messageId.toInt() && it.tag == null }
            }.getOrNull() ?: return
            // An older contact lookup must never restore actions to an escalated notification.
            if (!caution && (escalated[messageId] == true ||
                    current.notification.extras.getBoolean(EXTRA_CAUTION))) return
        } else escalated.remove(messageId)
        if (caution) escalated[messageId] = true
        notification.extras.putBoolean(EXTRA_CAUTION, caution)
        NotificationManagerCompat.from(context).notify(messageId.toInt(), notification)
        if (BuildConfig.DEBUG) {
            captureDebugSnapshot(
                context = context,
                notification = notification,
                messageId = messageId,
                sender = sender,
                body = body,
                otpCode = otpCode,
                channelId = channelId
            )
        }
    }

    private fun captureDebugSnapshot(
        context: Context,
        notification: android.app.Notification,
        messageId: Long,
        sender: String,
        body: String,
        otpCode: String?,
        channelId: String
    ) {
        if (!BuildConfig.DEBUG) return
        val extras = notification.extras
        val styleClass = extras.getString(NotificationCompat.EXTRA_TEMPLATE)
            ?.substringAfterLast('.')
            ?: "Unknown"
        val entity = NotificationDebugLogEntity(
            messageId = messageId,
            sender = sender,
            isOtp = otpCode != null,
            otpCode = otpCode,
            channelId = channelId,
            styleClass = styleClass,
            categoryStr = notification.category,
            priority = notification.priority,
            extraTitle = extras.getCharSequence(NotificationCompat.EXTRA_TITLE)?.toString(),
            extraText = extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString(),
            extraBigText = extras.getCharSequence(NotificationCompat.EXTRA_BIG_TEXT)?.toString(),
            extraSubText = extras.getCharSequence(NotificationCompat.EXTRA_SUB_TEXT)?.toString(),
            hasCustomContentView = notification.contentView != null,
            hasCustomBigContentView = notification.bigContentView != null,
            rawBody = body
        )
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val dao = AppDatabase.getDatabase(context.applicationContext)
                    .notificationDebugLogDao()
                dao.insert(entity)
                dao.pruneOldest()
            } catch (t: Throwable) {
                AppLog.w("NotificationHelper", "Failed to capture debug snapshot: ${t.message}", t)
            }
        }
    }

    private fun showSummaryNotification(context: Context, channelId: String) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val platformManager = context.getSystemService(NotificationManager::class.java)
        val activeChildCount = platformManager.activeNotifications.count { statusBarNotification ->
                statusBarNotification.id != 0 &&
                statusBarNotification.notification.group == NOTIFICATION_GROUP &&
                statusBarNotification.notification.flags and
                    android.app.Notification.FLAG_GROUP_SUMMARY == 0
        }
        if (activeChildCount < 2) {
            NotificationManagerCompat.from(context).cancel(0)
            return
        }
        val summaryIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val summaryPendingIntent = PendingIntent.getActivity(
            context,
            0,
            summaryIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val summaryNotification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_stat_sms)
            .setContentTitle("New Messages")
            .setGroup(NOTIFICATION_GROUP)
            .setGroupSummary(true)
            .setContentIntent(summaryPendingIntent)
            .setAutoCancel(true)
            .build()

        NotificationManagerCompat.from(context).notify(0, summaryNotification)
    }

    fun cancelNotification(context: Context, notificationId: Int) {
        NotificationManagerCompat.from(context).cancel(notificationId)
    }

    fun cancelAllNotifications(context: Context) {
        NotificationManagerCompat.from(context).cancelAll()
    }

    private fun isAlertPosted(context: Context, messageId: Long): Boolean {
        return runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return@runCatching false
            manager.activeNotifications.any { it.id == messageId.toInt() }
        }.getOrDefault(false)
    }

    private fun firstStoredReason(reasonsJson: String?): String? {
        if (reasonsJson.isNullOrBlank()) return null
        return Regex("\"([^\"\\\\]+)\"")
            .findAll(reasonsJson)
            .map { it.groupValues[1] }
            .firstOrNull { reason ->
                val text = reason.lowercase()
                !text.startsWith("classification error") &&
                    "cloud check" !in text &&
                    "on-device classification" !in text
            }
    }
}
