package com.smsclassifier.app.ui.components

/**
 * Plain risk-warning decisions for the message detail screen.
 * Official help destinations are fixed. Nothing in the message body is opened or dialed.
 */
object RiskWarningPolicy {
    const val SAFE_ACTION_LABEL = "Verify independently"
    const val SAFE_ACTION_BODY =
        "Do not use a phone number, link, or code from this message. Check the bank, app, or person through a number or app you already trust."
    const val DEFAULT_CAUTION =
        "This message asks you to act quickly or share something private."
    const val CYBERCRIME_URL = "https://cybercrime.gov.in"
    const val CHAKSHU_URL = "https://sancharsaathi.gov.in/"
    const val LOSS_HELPLINE = "1930"
    const val LOSS_DIAL_URI = "tel:1930"
    const val REPORT_SCAM_KIND = "phishing"
    const val LEGITIMATE_KIND = "not_phishing"
    const val REPORT_SCAM_TEXT = "Report scam. Saved on this phone."
    const val LEGITIMATE_TEXT = "Looks legitimate. Saved on this phone."
    const val UNDO_TEXT = "Undo. Restored the previous classification on this phone."

    enum class DecisionKind { REPORT_SCAM, LOOKS_LEGITIMATE }

    enum class OfficialAction { DIAL_1930, CYBERCRIME, CHAKSHU }

    data class RiskDecision(
        val kind: DecisionKind,
        val otp: Boolean?,
        val intent: String?,
        val phishing: Boolean?,
        val score: Float?,
        val otpChanged: Boolean,
        val riskChanged: Boolean,
        val correctionKind: String,
        val correctionText: String
    )

    data class DecisionWrite(
        val otp: Boolean?,
        val intent: String?,
        val phishing: Boolean?,
        val score: Float?,
        val otpChanged: Boolean,
        val riskChanged: Boolean
    )

    data class ClassificationSnapshot(
        val isOtp: Boolean?,
        val otpIntent: String?,
        val isPhishing: Boolean?,
        val phishScore: Float?,
        val reasonsJson: String?,
        val linkVerdictsJson: String?,
        val reviewed: Boolean,
        val userCorrected: Boolean,
        val riskCorrected: Boolean,
        val otpCorrected: Boolean
    )

    data class ActedPlan(
        val title: String,
        val primary: List<OfficialAction>,
        val secondary: List<OfficialAction>
    )

    fun warningText(
        arrivalReason: String?,
        classifierCaution: Boolean,
        fallback: String?,
        riskDismissed: Boolean
    ): String? {
        if (riskDismissed) return null
        val arrival = arrivalReason?.trim()?.takeIf { it.isNotEmpty() }
        if (arrival != null) return arrival
        if (!classifierCaution) return null
        return fallback?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_CAUTION
    }

    fun allowMessageLinks(riskVisible: Boolean, policyAllowed: Boolean): Boolean =
        !riskVisible && policyAllowed

    fun copyIsGuarded(riskVisible: Boolean): Boolean = riskVisible

    fun replyNeedsConfirmation(riskVisible: Boolean, policyRequires: Boolean): Boolean =
        riskVisible || policyRequires

    fun reportScam(currentScore: Float?): RiskDecision {
        val score = maxOf(currentScore ?: 0f, 0.8f)
        return RiskDecision(
            kind = DecisionKind.REPORT_SCAM,
            otp = null,
            intent = null,
            phishing = true,
            score = score,
            otpChanged = false,
            riskChanged = true,
            correctionKind = REPORT_SCAM_KIND,
            correctionText = REPORT_SCAM_TEXT
        )
    }

    fun looksLegitimate(): RiskDecision = RiskDecision(
        kind = DecisionKind.LOOKS_LEGITIMATE,
        otp = null,
        intent = null,
        phishing = false,
        score = 0f,
        otpChanged = false,
        riskChanged = true,
        correctionKind = LEGITIMATE_KIND,
        correctionText = LEGITIMATE_TEXT
    )

    fun writeFor(
        currentOtp: Boolean?,
        currentIntent: String?,
        currentPhishing: Boolean?,
        currentScore: Float?,
        decision: RiskDecision
    ): DecisionWrite = DecisionWrite(
        otp = if (decision.otpChanged) decision.otp else currentOtp,
        intent = if (decision.otpChanged) decision.intent else currentIntent,
        phishing = if (decision.riskChanged) decision.phishing else currentPhishing,
        score = if (decision.riskChanged) decision.score else currentScore,
        otpChanged = decision.otpChanged,
        riskChanged = decision.riskChanged
    )

    fun applyLocally(before: ClassificationSnapshot, decision: RiskDecision): ClassificationSnapshot {
        val write = writeFor(
            currentOtp = before.isOtp,
            currentIntent = before.otpIntent,
            currentPhishing = before.isPhishing,
            currentScore = before.phishScore,
            decision = decision
        )
        return before.copy(
            isOtp = write.otp,
            otpIntent = write.intent,
            isPhishing = write.phishing,
            phishScore = write.score,
            reviewed = true,
            userCorrected = before.userCorrected || write.otpChanged || write.riskChanged,
            otpCorrected = before.otpCorrected || write.otpChanged,
            riskCorrected = before.riskCorrected || write.riskChanged
        )
    }

    fun undo(before: ClassificationSnapshot): ClassificationSnapshot = before

    fun mayQueueRedactedUpload(
        optedIn: Boolean,
        uploadEnabled: Boolean,
        consentAcknowledged: Boolean
    ): Boolean = optedIn && uploadEnabled && consentAcknowledged

    fun isFinancialLoss(body: String): Boolean = FINANCIAL_LOSS.containsMatchIn(body)

    fun actedPlan(body: String): ActedPlan = if (isFinancialLoss(body)) {
        ActedPlan(
            title = "If you lost money or shared a code",
            primary = listOf(OfficialAction.DIAL_1930, OfficialAction.CYBERCRIME),
            secondary = listOf(OfficialAction.CHAKSHU)
        )
    } else {
        ActedPlan(
            title = "Report this communication",
            primary = listOf(OfficialAction.CHAKSHU),
            secondary = listOf(OfficialAction.DIAL_1930, OfficialAction.CYBERCRIME)
        )
    }

    fun destination(action: OfficialAction): String = when (action) {
        OfficialAction.DIAL_1930 -> LOSS_DIAL_URI
        OfficialAction.CYBERCRIME -> CYBERCRIME_URL
        OfficialAction.CHAKSHU -> CHAKSHU_URL
    }

    fun isOfficialHttp(url: String): Boolean = url == CYBERCRIME_URL || url == CHAKSHU_URL

    fun actionLabel(action: OfficialAction): String = when (action) {
        OfficialAction.DIAL_1930 -> "Call 1930"
        OfficialAction.CYBERCRIME -> "Open cybercrime.gov.in"
        OfficialAction.CHAKSHU -> "Open Chakshu on Sanchar Saathi"
    }

    private val FINANCIAL_LOSS = Regex(
        "(otp|one[- ]time|\\bupi\\b|debit|credit|deduct|\\bcvv\\b|\\bpin\\b|\\bkyc\\b|refund|payment|transaction|bank|₹|\\brs\\.?\\b|\\binr\\b)",
        RegexOption.IGNORE_CASE
    )
}
