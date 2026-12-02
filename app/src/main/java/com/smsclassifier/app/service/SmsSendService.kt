package com.smsclassifier.app.service

import android.app.Activity
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.provider.Telephony
import android.telephony.SmsManager
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.data.AppDatabase
import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.util.AppLog
import com.smsclassifier.app.util.ThreadUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.UUID

class SmsSendService : Service() {
    private val scope = CoroutineScope(Dispatchers.IO)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val address = intent?.getStringExtra(EXTRA_PHONE_NUMBER)
                ?: intent?.data?.schemeSpecificPart
            val message = intent?.getStringExtra(EXTRA_SMS_MESSAGE_BODY)
                ?: intent?.getStringExtra(Intent.EXTRA_TEXT)

            if (!address.isNullOrBlank() && !message.isNullOrBlank()) {
                val smsManager = SmsManager.getDefault()
                val timestamp = System.currentTimeMillis()
                val localThreadId = intent?.getLongExtra(EXTRA_LOCAL_THREAD_ID, -1L)?.takeIf { it >= 0L }
                val threadId = localThreadId ?: ThreadUtils.calculateThreadId(address)
                
                // Create sent message entity
                val sentMessage = MessageEntity(
                    sender = address,  // For sent messages, sender is the recipient
                    body = message,
                    ts = timestamp,
                    threadId = threadId,
                    type = 4, // 4 = outbox (pending)
                    read = true, // Sent messages are considered read
                    seen = true,
                    status = -1, // -1 = pending
                    serviceCenter = null,
                    dateSent = timestamp,
                    language = null,
                    featuresJson = null,
                    isOtp = null,
                    otpIntent = null,
                    isPhishing = null,
                    phishScore = null,
                    reasonsJson = null,
                    reviewed = false,
                    version = 1
                )
                
                // Save to database first (synchronously to get message ID)
                var messageId: Long = -1
                var replyConsentToken: String? = null
                try {
                    val dao = AppDatabase.getDatabase(applicationContext).messageDao()
                    messageId = runBlocking(Dispatchers.IO) { dao.insert(sentMessage) }
                    AppLog.d(TAG, "Saved sent message to database with id=$messageId")
                    if (localThreadId != null && intent?.action == null) {
                        replyConsentToken = runCatching {
                            AppContainer.telemetry.replyConsentToken()?.takeIf {
                                runBlocking(Dispatchers.IO) { dao.hasIncomingMessage(threadId) }
                            }
                        }.getOrNull()
                    }
                } catch (e: Exception) {
                    AppLog.e(TAG, "Failed to save sent message", e)
                }
                
                val sendId = UUID.randomUUID().toString()
                try {
                    val parts = smsManager.divideMessage(message)
                    val sent = ArrayList<PendingIntent>(parts.size)
                    val delivered = ArrayList<PendingIntent>(parts.size)
                    for (part in parts.indices) {
                        sent += SmsSentReceiver.callback(this, sendId, messageId, part, parts.size, replyConsentToken)
                        delivered += PendingIntent.getBroadcast(
                            this,
                            0,
                            Intent(this, SmsDeliveredReceiver::class.java).apply {
                                action = ACTION_SMS_DELIVERED
                                data = Uri.fromParts("sms-send", "$sendId/$part", null)
                            },
                            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
                        )
                    }
                    if (replyConsentToken != null) {
                        runCatching { SmsSendCallbackStore.start(this, sendId, timestamp) }
                    }
                    if (parts.size == 1) {
                        smsManager.sendTextMessage(address, null, parts.single(), sent.single(), delivered.single())
                    } else {
                        smsManager.sendMultipartTextMessage(address, null, parts, sent, delivered)
                    }
                } catch (e: Exception) {
                    if (replyConsentToken != null) {
                        runCatching { SmsSendCallbackStore.cancel(this, sendId) }
                    }
                    if (messageId > 0) {
                        runBlocking(Dispatchers.IO) {
                            AppDatabase.getDatabase(applicationContext).messageDao()
                                .markSendFailed(messageId, SmsManager.RESULT_ERROR_GENERIC_FAILURE)
                        }
                    }
                    throw e
                }

                // Persist to system Telephony provider so other apps see the conversation.
                val providerId = writeSentToSystemSmsProvider(applicationContext, address, message, timestamp)
                if (messageId > 0) {
                    scope.launch {
                        try {
                            AppDatabase.getDatabase(applicationContext).messageDao().markSent(messageId, providerId)
                        } catch (e: Exception) {
                            AppLog.e(TAG, "Failed to update sent message status", e)
                        }
                    }
                }
            } else {
                AppLog.w(TAG, "Missing address or message in SmsSendService")
            }
        } catch (t: Throwable) {
            AppLog.e(TAG, "Failed to send SMS", t)
        } finally {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun writeSentToSystemSmsProvider(
        context: Context,
        address: String,
        body: String,
        timestamp: Long
    ): Long? {
        return try {
            val subId = runCatching {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.LOLLIPOP_MR1) {
                    android.telephony.SubscriptionManager.getDefaultSmsSubscriptionId()
                } else {
                    -1
                }
            }.getOrDefault(-1)

            val values = ContentValues().apply {
                put(Telephony.Sms.ADDRESS, address)
                put(Telephony.Sms.BODY, body)
                put(Telephony.Sms.DATE, timestamp)
                put(Telephony.Sms.DATE_SENT, timestamp)
                put(Telephony.Sms.READ, 1)
                put(Telephony.Sms.SEEN, 1)
                put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT)
                if (subId != -1) put(Telephony.Sms.SUBSCRIPTION_ID, subId)
            }
            // Use the generic Sms URI so the system fills in THREAD_ID and other
            // derived columns the same way AOSP Messaging does.
            val uri = context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
            AppLog.d(TAG, "Wrote sent SMS to system provider at $uri (subId=$subId)")
            uri?.lastPathSegment?.toLongOrNull()
        } catch (t: Throwable) {
            AppLog.e(TAG, "Failed to write sent SMS to system provider", t)
            null
        }
    }

    companion object {
        private const val TAG = "SmsSendService"
        private const val EXTRA_PHONE_NUMBER = "android.intent.extra.PHONE_NUMBER"
        private const val EXTRA_SMS_MESSAGE_BODY = "android.intent.extra.TEXT"
        const val ACTION_SMS_SENT = "com.smsclassifier.app.SMS_SENT"
        const val ACTION_SMS_DELIVERED = "com.smsclassifier.app.SMS_DELIVERED"
        const val EXTRA_MESSAGE_ID = "message_id"
        const val EXTRA_LOCAL_THREAD_ID = "local_thread_id"
        internal const val EXTRA_SEND_ID = "send_id"
        internal const val EXTRA_PART_INDEX = "part_index"
        internal const val EXTRA_PART_COUNT = "part_count"
        internal const val EXTRA_REPLY_CONSENT_TOKEN = "reply_consent_token"
    }
}

// Broadcast receivers for SMS send status
class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SmsSendService.ACTION_SMS_SENT) return
        val sendId = intent.getStringExtra(SmsSendService.EXTRA_SEND_ID) ?: return
        val messageId = intent.getLongExtra(SmsSendService.EXTRA_MESSAGE_ID, -1)
        val part = intent.getIntExtra(SmsSendService.EXTRA_PART_INDEX, -1)
        val partCount = intent.getIntExtra(SmsSendService.EXTRA_PART_COUNT, 0)
        val replyConsentToken = intent.getStringExtra(SmsSendService.EXTRA_REPLY_CONSENT_TOKEN)
        val sendResult = resultCode
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching {
                    if (messageId > 0) AppContainer.telemetry.observeDefaultSmsRole()
                    if (replyConsentToken != null) {
                        val outcome = SmsSendCallbackStore.record(
                            context, sendId, part, partCount, sendResult == Activity.RESULT_OK
                        )
                        if (outcome == SmsSendOutcome.SENT) {
                            AppContainer.telemetry.logSmsReplySent(replyConsentToken)
                        }
                    }
                }
                if (sendResult != Activity.RESULT_OK && messageId > 0) {
                    AppDatabase.getDatabase(context).messageDao().markSendFailed(messageId, sendResult)
                }
            } catch (e: Exception) {
                AppLog.e(TAG, "Failed to handle SMS send result", e)
            } finally {
                pending.finish()
            }
        }
    }
    
    companion object {
        private const val TAG = "SmsSentReceiver"

        internal fun callback(
            context: Context,
            sendId: String,
            messageId: Long,
            part: Int,
            partCount: Int,
            replyConsentToken: String?
        ): PendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, SmsSentReceiver::class.java).apply {
                action = SmsSendService.ACTION_SMS_SENT
                data = Uri.fromParts("sms-send", "$sendId/$part", null)
                putExtra(SmsSendService.EXTRA_SEND_ID, sendId)
                putExtra(SmsSendService.EXTRA_MESSAGE_ID, messageId)
                putExtra(SmsSendService.EXTRA_PART_INDEX, part)
                putExtra(SmsSendService.EXTRA_PART_COUNT, partCount)
                putExtra(SmsSendService.EXTRA_REPLY_CONSENT_TOKEN, replyConsentToken)
            },
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

class SmsDeliveredReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SmsSendService.ACTION_SMS_DELIVERED) return
        when (resultCode) {
            android.app.Activity.RESULT_OK -> {
                AppLog.d(TAG, "SMS delivered")
                // Message is already marked as sent, delivery is just confirmation
            }
            else -> {
                AppLog.d(TAG, "SMS delivery status: $resultCode")
            }
        }
    }
    
    companion object {
        private const val TAG = "SmsDeliveredReceiver"
    }
}
