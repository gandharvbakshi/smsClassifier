package com.smsclassifier.app.entitlement

import com.smsclassifier.app.billing.PlayBillingRepository.Companion.SKU_PRO_YEARLY

internal enum class PurchaseDecision { VERIFIED, INACTIVE, REJECTED, UNAVAILABLE }

internal object PurchaseVerificationPolicy {
    // proActive describes the account. It can be true for an unrelated token or gift.
    fun decide(
        response: PurchaseVerifyResponse?,
        sku: String,
        token: String,
        savedSku: String?,
        savedToken: String?,
    ): PurchaseDecision = when {
        response == null || response.validationStatus == "unavailable" -> PurchaseDecision.UNAVAILABLE
        !response.ok -> PurchaseDecision.REJECTED
        response.validationStatus == "verified" && response.proActive -> PurchaseDecision.VERIFIED
        response.validationStatus == "invalid" && response.status == "subscription_inactive" &&
            sku == SKU_PRO_YEARLY && sku == savedSku && token == savedToken -> PurchaseDecision.INACTIVE
        else -> PurchaseDecision.REJECTED
    }

    fun shouldRecheck(isPaid: Boolean, cachedSku: String?, cachedToken: String?): Boolean =
        isPaid && cachedSku == SKU_PRO_YEARLY && !cachedToken.isNullOrBlank()
}
