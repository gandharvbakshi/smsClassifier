package com.smsclassifier.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.data.AppDatabase
import com.smsclassifier.app.data.FeedbackEntity
import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.data.MisclassificationLogEntity
import com.smsclassifier.app.data.SettingsRepository
import com.smsclassifier.app.ui.components.RiskWarningPolicy
import com.smsclassifier.app.util.AppLog
import com.smsclassifier.app.util.ClassificationUtils
import com.smsclassifier.app.work.ClassificationWorker
import com.smsclassifier.app.work.FeedbackUploadWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class DetailViewModel(
    private val database: AppDatabase,
    private val context: Context? = null
) : ViewModel() {
    internal val bulkDelete = com.smsclassifier.app.data.BulkSmsDeletion(database)
    private val _message = MutableStateFlow<MessageEntity?>(null)
    val message: StateFlow<MessageEntity?> = _message.asStateFlow()

    private val _isRetrying = MutableStateFlow(false)
    val isRetrying: StateFlow<Boolean> = _isRetrying.asStateFlow()
    private val _canUndoRisk = MutableStateFlow(false)
    val canUndoRisk: StateFlow<Boolean> = _canUndoRisk.asStateFlow()
    private var messageObservation: Job? = null
    private var riskSnapshot: RiskWarningPolicy.ClassificationSnapshot? = null
    private var riskSnapshotMessageId: Long? = null

    fun loadMessage(id: Long) {
        if (riskSnapshotMessageId != id) {
            riskSnapshot = null
            riskSnapshotMessageId = null
            _canUndoRisk.value = false
        }
        messageObservation?.cancel()
        messageObservation = viewModelScope.launch {
            database.messageDao().markAsRead(id)
            database.messageDao().observeById(id).collect { _message.value = it }
        }
    }

    fun reportAsWrong(
        correctionKind: String,
        correctionText: String,
        correctedOtpIntent: String? = null,
        onComplete: (Boolean) -> Unit = {}
    ) {
        viewModelScope.launch {
            var saved = false
            try {
                val msg = _message.value ?: return@launch
                val telemetryParams = buildMap<String, Any?> {
                    put("correction_kind", correctionKind)
                    correctedOtpIntent?.let { put("corrected_otp_intent", it) }
                }
                AppContainer.telemetry.logEvent(
                    "feedback_submitted",
                    telemetryParams
                )
                database.feedbackDao().insert(
                    FeedbackEntity(
                        messageId = msg.id,
                        originalIsOtp = msg.isOtp,
                        originalOtpIntent = msg.otpIntent,
                        originalIsPhishing = msg.isPhishing,
                        originalPhishScore = msg.phishScore,
                        userCorrection = correctionText
                    )
                )
                val allowUpload = context?.let { SettingsRepository(it) }?.let {
                    it.feedbackUploadEnabled && it.feedbackConsentAcknowledged
                } == true
                if (allowUpload) database.misclassificationLogDao().insert(
                    MisclassificationLogEntity(
                        messageId = msg.id,
                        sender = msg.sender,
                        body = msg.body,
                        predictedIsOtp = msg.isOtp,
                        predictedOtpIntent = msg.otpIntent,
                        correctedOtpIntent = correctedOtpIntent,
                        predictedIsPhishing = msg.isPhishing,
                        predictedPhishScore = msg.phishScore,
                        feedbackKind = correctionKind,
                        userNote = correctionText.ifBlank { null }
                    )
                )
                val correctedMessage = ClassificationUtils.applyUserCorrection(
                    msg,
                    correctionKind,
                    correctedOtpIntent
                )
                val otpChanged = correctionKind == "actually_otp" || correctionKind == "not_otp" ||
                    (correctionKind == "other" && correctedOtpIntent != null)
                val riskChanged = correctionKind == "phishing" || correctionKind == "not_phishing"
                if (otpChanged || riskChanged) {
                    database.messageDao().saveUserDecision(
                        msg.id, correctedMessage.isOtp, correctedMessage.otpIntent,
                        correctedMessage.isPhishing, correctedMessage.phishScore, otpChanged, riskChanged
                    )
                }
                _message.value = database.messageDao().getById(msg.id) ?: correctedMessage
                saved = true
                context?.applicationContext?.let { appCtx ->
                    if (SettingsRepository(appCtx).feedbackUploadEnabled) {
                        FeedbackUploadWorker.enqueue(appCtx)
                    }
                }
            } catch (e: Exception) {
                AppLog.e(TAG, "Failed to save feedback report", e)
            } finally {
                onComplete(saved)
            }
        }
    }

    fun applyRiskDecision(
        decision: RiskWarningPolicy.RiskDecision,
        contributeRedacted: Boolean,
        uploadEnabled: Boolean,
        consentAcknowledged: Boolean,
        onComplete: (Boolean) -> Unit = {}
    ) {
        viewModelScope.launch {
            var saved = false
            try {
                val msg = _message.value ?: return@launch
                val before = snapshotOf(msg)
                val write = RiskWarningPolicy.writeFor(
                    currentOtp = msg.isOtp,
                    currentIntent = msg.otpIntent,
                    currentPhishing = msg.isPhishing,
                    currentScore = msg.phishScore,
                    decision = decision
                )
                database.messageDao().saveUserDecision(
                    id = msg.id,
                    otp = write.otp,
                    intent = write.intent,
                    phishing = write.phishing,
                    score = write.score,
                    otpChanged = write.otpChanged,
                    riskChanged = write.riskChanged
                )
                database.messageDao().markReviewed(msg.id)
                database.feedbackDao().insert(
                    FeedbackEntity(
                        messageId = msg.id,
                        originalIsOtp = msg.isOtp,
                        originalOtpIntent = msg.otpIntent,
                        originalIsPhishing = msg.isPhishing,
                        originalPhishScore = msg.phishScore,
                        userCorrection = decision.correctionText
                    )
                )
                val queueUpload = RiskWarningPolicy.mayQueueRedactedUpload(
                    optedIn = contributeRedacted,
                    uploadEnabled = uploadEnabled,
                    consentAcknowledged = consentAcknowledged
                )
                if (queueUpload) {
                    database.misclassificationLogDao().insert(
                        MisclassificationLogEntity(
                            messageId = msg.id,
                            sender = msg.sender,
                            body = msg.body,
                            predictedIsOtp = msg.isOtp,
                            predictedOtpIntent = msg.otpIntent,
                            predictedIsPhishing = msg.isPhishing,
                            predictedPhishScore = msg.phishScore,
                            feedbackKind = decision.correctionKind,
                            userNote = decision.correctionText
                        )
                    )
                    context?.applicationContext?.let { appCtx ->
                        FeedbackUploadWorker.enqueue(appCtx)
                    }
                }
                riskSnapshot = before
                riskSnapshotMessageId = msg.id
                _canUndoRisk.value = true
                _message.value = database.messageDao().getById(msg.id) ?: msg
                saved = true
                runCatching {
                    AppContainer.telemetry.logEvent(
                        "risk_decision",
                        mapOf(
                            "kind" to decision.correctionKind,
                            "contribute" to contributeRedacted,
                            "queued" to queueUpload
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, "Failed to save risk decision", e)
            } finally {
                onComplete(saved)
            }
        }
    }

    fun undoRiskDecision(onComplete: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            var saved = false
            try {
                val msg = _message.value ?: return@launch
                val before = riskSnapshot?.takeIf { riskSnapshotMessageId == msg.id } ?: return@launch
                val latest = database.messageDao().getById(msg.id) ?: msg
                database.messageDao().restoreRisk(
                    msg.id, before.isPhishing, before.phishScore, before.reasonsJson,
                    before.linkVerdictsJson, before.reviewed, before.riskCorrected
                )
                if (!before.reviewed && !before.riskCorrected) {
                    context?.applicationContext?.let { ClassificationWorker.enqueue(it) }
                }
                database.feedbackDao().insert(
                    FeedbackEntity(
                        messageId = msg.id,
                        originalIsOtp = msg.isOtp,
                        originalOtpIntent = msg.otpIntent,
                        originalIsPhishing = msg.isPhishing,
                        originalPhishScore = msg.phishScore,
                        userCorrection = RiskWarningPolicy.UNDO_TEXT
                    )
                )
                riskSnapshot = null
                riskSnapshotMessageId = null
                _canUndoRisk.value = false
                _message.value = database.messageDao().getById(msg.id) ?: latest
                saved = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.e(TAG, "Failed to undo risk decision", e)
            } finally {
                onComplete(saved)
            }
        }
    }

    private fun snapshotOf(msg: MessageEntity) = RiskWarningPolicy.ClassificationSnapshot(
        isOtp = msg.isOtp,
        otpIntent = msg.otpIntent,
        isPhishing = msg.isPhishing,
        phishScore = msg.phishScore,
        reasonsJson = msg.reasonsJson,
        linkVerdictsJson = msg.linkVerdictsJson,
        reviewed = msg.reviewed,
        userCorrected = msg.userCorrected,
        riskCorrected = msg.riskCorrected,
        otpCorrected = msg.otpCorrected
    )

    fun retryClassification() {
        viewModelScope.launch {
            val msg = _message.value ?: return@launch
            if (context == null) return@launch

            _isRetrying.value = true
            try {
                // Keep the local OTP result and let the existing Room observer refresh the view.
                database.messageDao().queueRiskRetry(msg.id)
                ClassificationWorker.enqueue(context)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.w(TAG, "Could not schedule a retry", e)
            } finally {
                _isRetrying.value = false
            }
        }
    }

    companion object {
        private const val TAG = "DetailViewModel"
    }
}

