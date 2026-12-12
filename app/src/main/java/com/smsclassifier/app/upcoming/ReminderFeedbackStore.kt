package com.smsclassifier.app.upcoming

import android.content.Context
import androidx.room.withTransaction
import com.smsclassifier.app.data.*
import com.smsclassifier.app.work.FeedbackUploadWorker

/** A missed or incorrect date is never a vote about fraud or OTP status. */
internal suspend fun saveReminderFeedback(
    context: Context,
    db: AppDatabase,
    message: MessageEntity,
    kind: String
) {
    require(UpcomingFeedback.reportCodes.any { it.first == kind })
    val settings = SettingsRepository(context)
    val queued = db.withTransaction {
        val current = checkNotNull(db.messageDao().getById(message.id))
        db.feedbackDao().insert(FeedbackEntity(
            messageId = current.id, originalIsOtp = current.isOtp,
            originalOtpIntent = current.otpIntent, originalIsPhishing = current.isPhishing,
            originalPhishScore = current.phishScore, userCorrection = kind
        ))
        if (!settings.feedbackUploadEnabled || !settings.feedbackConsentAcknowledged) {
            return@withTransaction false
        }
        db.misclassificationLogDao().insert(MisclassificationLogEntity(
            messageId = current.id, sender = current.sender, body = current.body,
            predictedIsOtp = current.isOtp, predictedOtpIntent = current.otpIntent,
            predictedIsPhishing = current.isPhishing, predictedPhishScore = current.phishScore,
            feedbackKind = kind
        ))
        true
    }
    if (queued) FeedbackUploadWorker.enqueue(context)
}
