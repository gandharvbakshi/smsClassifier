package com.smsclassifier.app.upcoming

import com.smsclassifier.app.data.MessageEntity

/**
 * High scores, a phishing flag, and [com.smsclassifier.app.util.ArrivalRisk]
 * remove a message from Upcoming entirely. A reminder still needs a review
 * or an explicit low score, and the user has to turn it on.
 */
internal object UpcomingRiskPolicy {
    const val HIGH_SCORE = 0.6f

    fun exclusionReason(message: MessageEntity, arrivalBlocked: Boolean): String? {
        if (message.isPhishing == true) return "phishing"
        val score = message.phishScore
        if (score != null && score >= HIGH_SCORE) return "high_score"
        if (arrivalBlocked) return "arrival_risk"
        return null
    }

    fun hasReminderEvidence(message: MessageEntity, arrivalBlocked: Boolean): Boolean {
        if (exclusionReason(message, arrivalBlocked) != null) return false
        if (message.reviewed) return true
        val score = message.phishScore ?: return false
        return message.isPhishing == false && score >= 0f && score < HIGH_SCORE
    }
}
