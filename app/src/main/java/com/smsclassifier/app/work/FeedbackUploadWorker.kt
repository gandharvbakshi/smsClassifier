package com.smsclassifier.app.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.BuildConfig
import com.smsclassifier.app.data.AppDatabase
import com.smsclassifier.app.data.SettingsRepository
import com.smsclassifier.app.feedback.FeedbackPayloadPolicy
import com.smsclassifier.app.feedback.FeedbackUploader
import com.smsclassifier.app.util.AppLog
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object FeedbackUploadRules {
    const val PENDING_BATCH = 50

    fun needsAnotherDrainPass(fetchedCount: Int): Boolean = fetchedCount >= PENDING_BATCH
}

class FeedbackUploadWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val settings = SettingsRepository(applicationContext)
            if (!settings.feedbackUploadEnabled || !settings.feedbackConsentAcknowledged) {
                AppLog.d(TAG, "Skipping feedback upload — toggle disabled")
                return@withContext Result.success()
            }
            val database = AppDatabase.getDatabase(applicationContext)
            val dao = database.misclassificationLogDao()
            val uploader = FeedbackUploader()
            val installId = settings.installId
            val versionCode = BuildConfig.VERSION_CODE
            val versionName = BuildConfig.VERSION_NAME
            val attempted = mutableSetOf<Long>()
            var anyFailure = false
            var uploadedCount = 0
            var failedCount = 0
            while (!anyFailure) {
                if (!settings.feedbackUploadEnabled || !settings.feedbackConsentAcknowledged) {
                    break
                }
                val pending = dao.getPendingUpload(FeedbackUploadRules.PENDING_BATCH)
                if (pending.isEmpty()) break
                if (pending.all { it.id in attempted }) {
                    anyFailure = true
                    break
                }
                for (row in pending) {
                    if (!attempted.add(row.id)) continue
                    val message = runCatching { database.messageDao().getById(row.messageId) }.getOrNull()
                    val request = FeedbackPayloadPolicy.buildMisclassificationRequest(
                        installId = installId,
                        appVersionCode = versionCode,
                        appVersionName = versionName,
                        reportId = row.id,
                        messageId = row.messageId,
                        sender = row.sender,
                        body = row.body,
                        createdAt = row.createdAt,
                        feedbackKind = row.feedbackKind,
                        predictedIsOtp = row.predictedIsOtp,
                        predictedOtpIntent = row.predictedOtpIntent,
                        correctedOtpIntent = row.correctedOtpIntent,
                        predictedIsPhishing = row.predictedIsPhishing,
                        predictedPhishScore = row.predictedPhishScore,
                        linkVerdictsJson = message?.linkVerdictsJson,
                        reasonsJson = message?.reasonsJson
                    )
                    val now = System.currentTimeMillis()
                    if (!settings.feedbackUploadEnabled || !settings.feedbackConsentAcknowledged) {
                        return@withContext Result.success()
                    }
                    val result = uploader.upload(request)
                    if (result.isSuccess) {
                        dao.markUploaded(row.id, now)
                        uploadedCount++
                    } else {
                        dao.markUploadAttempt(row.id, now)
                        failedCount++
                        anyFailure = true
                    }
                }
                if (anyFailure) break
                if (!FeedbackUploadRules.needsAnotherDrainPass(pending.size)) break
                if (dao.countPendingUpload() == 0) break
            }
            AppContainer.telemetry.logEvent(
                "feedback_upload_result",
                mapOf(
                    "success" to (!anyFailure).toString(),
                    "uploaded" to uploadedCount,
                    "failed" to failedCount
                )
            )
            if (anyFailure) Result.retry() else Result.success()
        } catch (e: Exception) {
            AppLog.e(TAG, "Feedback upload worker failed", e)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "FeedbackUploadWorker"
        private const val WORK_NAME = "feedback_upload"

        fun enqueue(context: Context) {
            AppLog.d(TAG, "Enqueue feedback upload job")
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<FeedbackUploadWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }
    }
}
