package com.smsclassifier.app.entitlement

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PurchaseVerificationPolicyTest {
    private val verified = PurchaseVerifyResponse(ok = true, validationStatus = "verified", proActive = true)
    private val ended = verified.copy(status = "subscription_inactive", validationStatus = "invalid", proActive = false)

    private fun decide(
        response: PurchaseVerifyResponse?,
        savedSku: String? = "pro_yearly",
        savedToken: String? = "first",
    ) = PurchaseVerificationPolicy.decide(response, "pro_yearly", "first", savedSku, savedToken)

    @Test fun freshInstallAndRepeatRequireVerifiedAccess() {
        assertEquals(PurchaseDecision.VERIFIED, decide(verified, null, null))
        assertEquals(PurchaseDecision.VERIFIED, decide(verified))
        assertEquals(PurchaseDecision.REJECTED, decide(verified.copy(proActive = false)))
        assertEquals(PurchaseDecision.REJECTED, decide(verified.copy(ok = false)))
    }

    @Test fun accountProCannotVerifyAnInvalidToken() {
        assertEquals(PurchaseDecision.REJECTED, decide(verified.copy(validationStatus = "invalid")))
        assertEquals(PurchaseDecision.REJECTED, decide(verified.copy(validationStatus = "unknown")))
        assertEquals(PurchaseDecision.UNAVAILABLE, decide(verified.copy(validationStatus = "unavailable")))
        assertEquals(PurchaseDecision.UNAVAILABLE, decide(null))
    }

    @Test fun onlyAuthoritativeMatchCanReplaceCachedAccess() {
        assertEquals(PurchaseDecision.INACTIVE, decide(ended))
        assertEquals(PurchaseDecision.INACTIVE, decide(ended.copy(proActive = true)))
        assertEquals(PurchaseDecision.REJECTED, decide(ended, savedToken = "replacement"))
        assertEquals(PurchaseDecision.REJECTED, decide(ended, savedSku = "pro_lifetime"))
        assertEquals(PurchaseDecision.REJECTED, decide(ended.copy(status = "ok")))
        assertEquals(PurchaseDecision.REJECTED, decide(ended.copy(ok = false)))
    }

    @Test fun missingPlayPurchaseRechecksOnlyKnownPaidSubscriptions() {
        assertTrue(PurchaseVerificationPolicy.shouldRecheck(true, "pro_yearly", "first"))
        assertFalse(PurchaseVerificationPolicy.shouldRecheck(true, "pro_lifetime", "first"))
        assertFalse(PurchaseVerificationPolicy.shouldRecheck(true, "pro_yearly", null))
        assertFalse(PurchaseVerificationPolicy.shouldRecheck(false, "pro_yearly", "first"))
    }
}
