package com.smsclassifier.app.classification

internal object OtpIntentLabels {
    // Model encoder order. Index positions are contractual.
    val modelOrder = listOf(
        "APP_ACCOUNT_CHANGE_OTP",
        "APP_LOGIN_OTP",
        "BANK_OR_CARD_TXN_OTP",
        "DELIVERY_OR_SERVICE_OTP",
        "FINANCIAL_LOGIN_OTP",
        "GENERIC_APP_ACTION_OTP",
        "KYC_OR_ESIGN_OTP",
        "NOT_OTP",
        "UPI_TXN_OR_PIN_OTP"
    )
}
