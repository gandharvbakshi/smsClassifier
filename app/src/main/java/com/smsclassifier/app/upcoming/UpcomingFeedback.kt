package com.smsclassifier.app.upcoming

/**
 * Reason codes passed to [UpcomingScreen]'s `onFeedback` callback.
 * The host owns what happens after the user explicitly submits a report.
 */
object UpcomingFeedback {
    const val WRONG_AMOUNT = "wrong_amount"
    const val WRONG_DATE = "wrong_date"
    const val WRONG_MERCHANT = "wrong_merchant"
    const val NOT_UPCOMING = "not_upcoming"
    const val NOT_RECURRING = "not_recurring"

    val reportCodes: List<Pair<String, String>> = listOf(
        WRONG_AMOUNT to "Wrong amount",
        WRONG_DATE to "Wrong date",
        WRONG_MERCHANT to "Wrong merchant",
        NOT_UPCOMING to "Not an upcoming debit or bill",
        NOT_RECURRING to "Not recurring"
    )
}
