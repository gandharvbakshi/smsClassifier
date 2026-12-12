package com.smsclassifier.app.work

import com.smsclassifier.app.classification.Prediction
import com.smsclassifier.app.data.MessageEntity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object ClassificationWorkerPolicy {
    const val BATCH_WORK_NAME = "classify_sms"
    const val ARRIVAL_WORK_NAME = "classify_sms_arrival"
    const val ARRIVAL_MESSAGE_ID = "arrivalMessageId"
    const val OFFLINE_FALLBACK_REASON =
        "Cloud check skipped because the phone was offline; using basic on-device classification."
    const val SERVER_FALLBACK_REASON =
        "Cloud check unavailable; using basic on-device classification."

    fun workName(arrivalMessageId: Long): String {
        return if (arrivalMessageId > 0L) ARRIVAL_WORK_NAME else BATCH_WORK_NAME
    }

    fun needsClassification(message: MessageEntity): Boolean {
        if (message.userCorrected && !message.otpCorrected && !message.riskCorrected) return false
        val needsOtp = message.isOtp == null || (message.isOtp == true && message.otpIntent == null)
        val needsRisk = !message.reviewed && (message.isPhishing == null || message.phishScore == null)
        return (!message.otpCorrected && needsOtp) || (!message.riskCorrected && needsRisk)
    }

    fun hasUsableServerResult(prediction: Prediction): Boolean {
        return prediction.isOtp != null || prediction.isPhishing != null
    }

    fun fallbackPrediction(heuristicPrediction: Prediction, reason: String): Prediction {
        return heuristicPrediction.copy(
            reasons = (heuristicPrediction.reasons + reason).distinct()
        )
    }

    fun mergeServerWithHeuristic(
        serverPrediction: Prediction,
        heuristicPrediction: Prediction
    ): Prediction {
        val resolvedIsOtp = serverPrediction.isOtp ?: heuristicPrediction.isOtp
        val resolvedIntent = when {
            resolvedIsOtp != true -> null
            !serverPrediction.otpIntent.isNullOrBlank() -> serverPrediction.otpIntent
            else -> heuristicPrediction.otpIntent ?: "GENERIC_APP_ACTION_OTP"
        }
        return serverPrediction.copy(
            isOtp = resolvedIsOtp,
            otpIntent = resolvedIntent
        )
    }

    fun updatedMessage(
        message: MessageEntity,
        prediction: Prediction,
        usedServerResult: Boolean
    ): MessageEntity {
        val keepLocalRisk = keepLocalRisk(message, prediction, usedServerResult)
        val resolvedIsOtp = if (!usedServerResult && message.isOtp == true) {
            true
        } else {
            prediction.isOtp
        }
        return message.copy(
            isOtp = resolvedIsOtp,
            otpIntent = if (resolvedIsOtp == true) {
                prediction.otpIntent ?: message.otpIntent ?: "GENERIC_APP_ACTION_OTP"
            } else {
                null
            },
            // Keep the arrival score when the cloud result is missing or less sure.
            isPhishing = if (keepLocalRisk || !usedServerResult) message.isPhishing else prediction.isPhishing,
            phishScore = if (keepLocalRisk || !usedServerResult) message.phishScore else prediction.phishScore,
            reasonsJson = resolvedReasons(message, prediction, keepLocalRisk),
            linkVerdictsJson = if (usedServerResult) {
                Json.encodeToString(prediction.linkVerdicts)
            } else {
                message.linkVerdictsJson ?: Json.encodeToString(prediction.linkVerdicts)
            },
            reviewed = true
        )
    }

    fun failedMessage(message: MessageEntity, errorMessage: String): MessageEntity {
        // A failed backfill must not revoke an earlier warning or clear an existing OTP.
        val preserveWarning = com.smsclassifier.app.util.ClassificationUtils.requiresCaution(message)
        return message.copy(
            isOtp = message.isOtp == true,
            otpIntent = if (message.isOtp == true) message.otpIntent ?: "GENERIC_APP_ACTION_OTP" else null,
            isPhishing = if (preserveWarning) message.isPhishing else null,
            phishScore = if (preserveWarning) message.phishScore else null,
            reasonsJson = if (preserveWarning && !message.reasonsJson.isNullOrBlank()) {
                message.reasonsJson
            } else {
                reasonsJson(listOf("Classification error: ${errorMessage.take(80)}"))
            },
            linkVerdictsJson = "[]",
            reviewed = true
        )
    }

    private fun keepLocalRisk(
        message: MessageEntity,
        prediction: Prediction,
        usedServerResult: Boolean
    ): Boolean {
        if (!com.smsclassifier.app.util.ClassificationUtils.requiresCaution(message)) return false
        if (!usedServerResult) return true
        val completeRisk = prediction.isPhishing != null && prediction.phishScore?.let { it in 0f..1f } == true
        if (!completeRisk && prediction.isPhishing != true) return true
        val localScore = localStrength(message) ?: return true
        val cloudScore = prediction.phishScore
        if (cloudScore == null || cloudScore !in 0f..1f) return true
        return cloudScore <= localScore
    }

    private fun localStrength(message: MessageEntity): Float? {
        val score = message.phishScore
        if (score != null && score in 0f..1f) return score
        if (message.isPhishing == true) return 0.6f
        return null
    }

    private fun resolvedReasons(
        message: MessageEntity,
        prediction: Prediction,
        keepLocalRisk: Boolean
    ): String? {
        if ((keepLocalRisk || prediction.reasons.none { it.isNotBlank() }) &&
            !message.reasonsJson.isNullOrBlank()
        ) {
            return message.reasonsJson
        }
        return reasonsJson(prediction.reasons)
    }

    fun reasonsJson(reasons: List<String>): String? {
        val cleanReasons = reasons.filter { it.isNotBlank() }
        if (cleanReasons.isEmpty()) return null
        return cleanReasons.joinToString(prefix = "[", postfix = "]", separator = ",") { reason ->
            "\"${reason.escapeJsonString()}\""
        }
    }

    private fun String.escapeJsonString(): String {
        return buildString(length) {
            this@escapeJsonString.forEach { char ->
                when (char) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(char)
                }
            }
        }
    }
}
