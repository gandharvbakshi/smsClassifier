package com.smsclassifier.app.ui.screens

data class TrialNudgeCopy(
    val title: String,
    val body: String,
    val primaryText: String,
)

fun trialNudgeCopy(
    milestone: Int,
    daysRemaining: Int,
    formattedPrice: String?,
): TrialNudgeCopy {
    require(milestone in setOf(5, 3, 1)) { "Unsupported trial nudge milestone: $milestone" }
    require(daysRemaining in 1..milestone) {
        "Days remaining must be within the milestone window: $daysRemaining/$milestone"
    }

    val title = if (daysRemaining == 1) "Trial ends today" else "Trial ends in $daysRemaining days"
    val body = when (milestone) {
        5 -> "Keep cloud scam warnings and link checks with Pro."
        3 -> "OTP sorting and purpose labels stay free. Pro adds cloud scam warnings."
        else -> "Last day of Pro. Keep scam alerts working after today."
    }
    val primaryText = formattedPrice
        ?.takeIf { it.isNotBlank() }
        ?.let { "Keep Pro — $it" }
        ?: "Keep Pro"

    return TrialNudgeCopy(title = title, body = body, primaryText = primaryText)
}
