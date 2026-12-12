package com.smsclassifier.app.feedback

import com.smsclassifier.app.BuildConfig
import com.smsclassifier.app.classification.LinkVerdict
import com.smsclassifier.app.util.AppLog
import com.smsclassifier.app.util.SmsRedactor
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private val feedbackJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    explicitNulls = false
    encodeDefaults = true
}

private val linkVerdictJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
}

@Serializable
data class FeedbackVerdictMetadata(
    val predictedIsOtp: Boolean? = null,
    val predictedOtpIntent: String? = null,
    val predictedIsPhishing: Boolean? = null,
    val predictedPhishScore: Float? = null,
    val correctedOtpIntent: String? = null,
    val linkVerdictStatuses: List<String> = emptyList(),
    val linkThreatTypes: List<String> = emptyList(),
    val decisionSource: String? = null
)

@Serializable
data class FeedbackRequest(
    val installId: String,
    val firebaseUid: String? = null,
    val appVersionCode: Int,
    val appVersionName: String,
    val sender: String,
    val body: String,
    val bodyRedactionScheme: String = SmsRedactor.TRAINING_REDACTION_SCHEME,
    val predictedIsOtp: Boolean? = null,
    val predictedOtpIntent: String? = null,
    val correctedOtpIntent: String? = null,
    val predictedIsPhishing: Boolean? = null,
    val predictedPhishScore: Float? = null,
    val userCorrection: String? = null,
    val userNote: String? = null,
    val clientCreatedAt: Long,
    val feedbackKind: String? = null,
    val satisfactionScore: Int? = null,
    val clientEventId: String? = null,
    val clientDecisionPolicyVersion: String? = null,
    val verdictMetadata: FeedbackVerdictMetadata? = null
)

@Serializable
data class FeedbackResponse(
    val ok: Boolean = false,
    val id: String? = null,
    val error: String? = null
)

object FeedbackPayloadPolicy {
    const val CLIENT_DECISION_POLICY_VERSION = "client_feedback_decision_v1"
    const val BODY_MAX_LEN = 4000

    private val eventIdPattern = Regex("^fb_[a-f0-9]{32}$")
    private val safeToken = Regex("^[A-Z0-9_]{1,40}$")
    private val satisfactionKind = Regex("^satisfaction_[a-z0-9]{1,16}$")
    private val decisionSources = setOf("on_device_fallback", "stored_verdict")
    private val classificationKinds = setOf(
        "actually_otp",
        "not_otp",
        "phishing",
        "not_phishing",
        "other"
    )
    private val reviewOnlyKinds = setOf(
        "wrong_date",
        "wrong_amount",
        "wrong_merchant",
        "not_upcoming",
        "not_recurring",
        "missed_reminder"
    )
    val otpIntents = setOf(
        "NOT_OTP",
        "APP_ACCOUNT_CHANGE_OTP",
        "APP_LOGIN_OTP",
        "BANK_OR_CARD_TXN_OTP",
        "DELIVERY_OR_SERVICE_OTP",
        "FINANCIAL_LOGIN_OTP",
        "GENERIC_APP_ACTION_OTP",
        "KYC_OR_ESIGN_OTP",
        "UPI_TXN_OR_PIN_OTP"
    )

    fun stableReportEventId(
        installId: String,
        reportId: Long,
        messageId: Long,
        createdAt: Long
    ): String {
        val material = listOf(
            installId.trim(),
            reportId.toString(),
            messageId.toString(),
            createdAt.toString()
        ).joinToString("\n")
        return "fb_" + sha256Hex(material).take(32)
    }

    fun buildMisclassificationRequest(
        installId: String,
        appVersionCode: Int,
        appVersionName: String,
        reportId: Long,
        messageId: Long,
        sender: String,
        body: String,
        createdAt: Long,
        feedbackKind: String?,
        predictedIsOtp: Boolean?,
        predictedOtpIntent: String?,
        correctedOtpIntent: String?,
        predictedIsPhishing: Boolean?,
        predictedPhishScore: Float?,
        linkVerdictsJson: String?,
        reasonsJson: String?
    ): FeedbackRequest {
        val kind = acceptedKind(feedbackKind)
        val score = cleanScore(predictedPhishScore)
        val predictedIntent = cleanIntent(predictedOtpIntent)
        val correctedIntent = cleanIntent(correctedOtpIntent)
        return FeedbackRequest(
            installId = installId,
            firebaseUid = null,
            appVersionCode = appVersionCode,
            appVersionName = appVersionName,
            sender = sender,
            body = body.take(BODY_MAX_LEN),
            bodyRedactionScheme = SmsRedactor.TRAINING_REDACTION_SCHEME,
            predictedIsOtp = predictedIsOtp,
            predictedOtpIntent = predictedIntent,
            correctedOtpIntent = correctedIntent,
            predictedIsPhishing = predictedIsPhishing,
            predictedPhishScore = score,
            userCorrection = null,
            userNote = null,
            clientCreatedAt = createdAt,
            feedbackKind = kind,
            clientEventId = stableReportEventId(installId, reportId, messageId, createdAt),
            clientDecisionPolicyVersion = CLIENT_DECISION_POLICY_VERSION,
            verdictMetadata = verdictMetadata(
                predictedIsOtp = predictedIsOtp,
                predictedOtpIntent = predictedIntent,
                predictedIsPhishing = predictedIsPhishing,
                predictedPhishScore = score,
                correctedOtpIntent = correctedIntent,
                linkVerdictsJson = linkVerdictsJson,
                reasonsJson = reasonsJson
            )
        )
    }

    fun sanitizeForUpload(request: FeedbackRequest): FeedbackRequest {
        val kind = acceptedKind(request.feedbackKind)
        val stripped = stripFreeformNote(request.body, kind)
        val redactedBody = SmsRedactor.redactForTraining(stripped, request.installId)
            .take(BODY_MAX_LEN)
        val eventId = validEventId(request.clientEventId)
            ?: fallbackEventId(request, kind, redactedBody)
        val predictedIntent = cleanIntent(request.predictedOtpIntent)
        val correctedIntent = cleanIntent(request.correctedOtpIntent)
        val score = cleanScore(request.predictedPhishScore)
        val metadata = cleanMetadata(request.verdictMetadata)?.let { incoming ->
            incoming.copy(
                predictedIsOtp = request.predictedIsOtp ?: incoming.predictedIsOtp,
                predictedOtpIntent = predictedIntent ?: incoming.predictedOtpIntent,
                predictedIsPhishing = request.predictedIsPhishing ?: incoming.predictedIsPhishing,
                predictedPhishScore = score ?: incoming.predictedPhishScore,
                correctedOtpIntent = correctedIntent ?: incoming.correctedOtpIntent
            )
        } ?: verdictMetadata(
            predictedIsOtp = request.predictedIsOtp,
            predictedOtpIntent = predictedIntent,
            predictedIsPhishing = request.predictedIsPhishing,
            predictedPhishScore = score,
            correctedOtpIntent = correctedIntent,
            linkVerdictsJson = null,
            reasonsJson = null
        )
        return request.copy(
            firebaseUid = null,
            sender = SmsRedactor.redactSenderForTraining(request.sender, request.installId).take(200),
            body = redactedBody,
            bodyRedactionScheme = SmsRedactor.TRAINING_REDACTION_SCHEME,
            predictedOtpIntent = predictedIntent,
            correctedOtpIntent = correctedIntent,
            predictedPhishScore = score,
            userCorrection = null,
            userNote = null,
            feedbackKind = kind,
            satisfactionScore = request.satisfactionScore?.takeIf { it in 1..5 },
            clientEventId = eventId,
            clientDecisionPolicyVersion = CLIENT_DECISION_POLICY_VERSION,
            verdictMetadata = metadata
        )
    }

    /**
     * A durable ack is HTTP success plus ok=true and a stable id.
     * Empty or ambiguous 2xx bodies stay queued.
     */
    fun interpretAck(httpCode: Int, responseText: String): Result<String> {
        if (httpCode !in 200..299) {
            return Result.failure(IOException("HTTP $httpCode"))
        }
        val decoded = runCatching { feedbackJson.decodeFromString<FeedbackResponse>(responseText) }
            .getOrNull()
        val id = decoded?.id?.trim().orEmpty()
        if (decoded?.ok == true && eventIdPattern.matches(id)) {
            return Result.success(id)
        }
        if (decoded?.ok == true && Regex("^[A-Za-z0-9_\\-]{8,80}$").matches(id)) {
            return Result.success(id)
        }
        return Result.failure(IOException("feedback ack was not durable"))
    }

    fun acceptedKind(raw: String?): String? {
        val token = raw?.trim()?.lowercase()?.replace(Regex("[^a-z0-9]+"), "_")?.trim('_')
            ?.takeIf { it.length in 1..64 }
            ?: return null
        if (token in classificationKinds || token in reviewOnlyKinds) return token
        if (satisfactionKind.matches(token)) return token
        return null
    }

    private fun verdictMetadata(
        predictedIsOtp: Boolean?,
        predictedOtpIntent: String?,
        predictedIsPhishing: Boolean?,
        predictedPhishScore: Float?,
        correctedOtpIntent: String?,
        linkVerdictsJson: String?,
        reasonsJson: String?
    ): FeedbackVerdictMetadata? {
        val (statuses, threats) = linkVerdictSummary(linkVerdictsJson)
        val source = decisionSourceFromReasons(reasonsJson)
        if (
            predictedIsOtp == null &&
            predictedOtpIntent == null &&
            predictedIsPhishing == null &&
            predictedPhishScore == null &&
            correctedOtpIntent == null &&
            statuses.isEmpty() &&
            threats.isEmpty() &&
            source == null
        ) {
            return null
        }
        return FeedbackVerdictMetadata(
            predictedIsOtp = predictedIsOtp,
            predictedOtpIntent = predictedOtpIntent,
            predictedIsPhishing = predictedIsPhishing,
            predictedPhishScore = predictedPhishScore,
            correctedOtpIntent = correctedOtpIntent,
            linkVerdictStatuses = statuses,
            linkThreatTypes = threats,
            decisionSource = source
        )
    }

    private fun cleanMetadata(metadata: FeedbackVerdictMetadata?): FeedbackVerdictMetadata? {
        if (metadata == null) return null
        val cleaned = metadata.copy(
            predictedOtpIntent = cleanIntent(metadata.predictedOtpIntent),
            correctedOtpIntent = cleanIntent(metadata.correctedOtpIntent),
            predictedPhishScore = cleanScore(metadata.predictedPhishScore),
            linkVerdictStatuses = metadata.linkVerdictStatuses.filter { safeToken.matches(it) }.distinct(),
            linkThreatTypes = metadata.linkThreatTypes.filter { safeToken.matches(it) }.distinct(),
            decisionSource = metadata.decisionSource?.takeIf { it in decisionSources }
        )
        if (
            cleaned.predictedIsOtp == null &&
            cleaned.predictedOtpIntent == null &&
            cleaned.predictedIsPhishing == null &&
            cleaned.predictedPhishScore == null &&
            cleaned.correctedOtpIntent == null &&
            cleaned.linkVerdictStatuses.isEmpty() &&
            cleaned.linkThreatTypes.isEmpty() &&
            cleaned.decisionSource == null
        ) {
            return null
        }
        return cleaned
    }

    fun decisionSourceFromReasons(reasonsJson: String?): String? {
        if (reasonsJson.isNullOrBlank()) return null
        val lower = reasonsJson.lowercase()
        return when {
            "on-device" in lower ||
                "offline" in lower ||
                "cloud check skipped" in lower ||
                "cloud check unavailable" in lower -> "on_device_fallback"
            else -> "stored_verdict"
        }
    }

    private fun linkVerdictSummary(json: String?): Pair<List<String>, List<String>> {
        if (json.isNullOrBlank()) return emptyList<String>() to emptyList()
        val decoded = runCatching {
            linkVerdictJson.decodeFromString<List<LinkVerdict>>(json)
        }.getOrNull() ?: return emptyList<String>() to emptyList()
        val statuses = decoded.map { it.status }.filter { safeToken.matches(it) }.distinct()
        val threats = decoded.flatMap { it.threatTypes }.filter { safeToken.matches(it) }.distinct()
        return statuses to threats
    }

    private fun stripFreeformNote(body: String, kind: String?): String {
        if (kind?.startsWith("satisfaction_") == true || body.startsWith("Satisfaction score")) {
            return body.replace(Regex("(?is)\\s*\\.?\\s*Note:.*$"), "").trim()
        }
        return body
    }

    private fun validEventId(raw: String?): String? =
        raw?.trim()?.lowercase()?.takeIf { eventIdPattern.matches(it) }

    private fun fallbackEventId(request: FeedbackRequest, kind: String?, redactedBody: String): String {
        val material = listOf(
            request.installId.trim(),
            request.clientCreatedAt.toString(),
            kind.orEmpty(),
            request.satisfactionScore?.takeIf { it in 1..5 }?.toString().orEmpty(),
            sha256Hex(redactedBody)
        ).joinToString("\n")
        return "fb_" + sha256Hex(material).take(32)
    }

    private fun cleanIntent(raw: String?): String? = raw?.takeIf { it in otpIntents }

    private fun cleanScore(score: Float?): Float? =
        score?.takeIf { it.isFinite() && it in 0f..1f }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }
}

class FeedbackUploader(
    private val baseUrl: String = BuildConfig.SERVER_API_BASE_URL
) {

    companion object {
        private const val TAG = "FeedbackUploader"
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10L, TimeUnit.SECONDS)
        .readTimeout(10L, TimeUnit.SECONDS)
        .writeTimeout(10L, TimeUnit.SECONDS)
        .build()

    suspend fun upload(req: FeedbackRequest): Result<String> = withContext(Dispatchers.IO) {
        val sanitized = FeedbackPayloadPolicy.sanitizeForUpload(req)
        if (sanitized.body.isBlank()) {
            return@withContext Result.failure(IOException("redacted feedback body was empty"))
        }
        try {
            val url = "${baseUrl.trimEnd('/')}/feedback"
            val jsonBody = feedbackJson.encodeToString(sanitized).toByteArray(Charsets.UTF_8)
            val body = jsonBody.toRequestBody("application/json".toMediaType())
            val httpRequest = Request.Builder()
                .url(url)
                .post(body)
                .build()
            client.newCall(httpRequest).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val ack = FeedbackPayloadPolicy.interpretAck(response.code, text)
                if (ack.isFailure) {
                    AppLog.w(TAG, "Feedback upload was not acknowledged HTTP ${response.code}")
                }
                ack
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "Feedback upload error: ${e.message}", e)
            Result.failure(e)
        }
    }
}
