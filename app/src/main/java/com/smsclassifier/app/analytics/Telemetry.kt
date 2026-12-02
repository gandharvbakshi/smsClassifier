package com.smsclassifier.app.analytics

import android.app.role.RoleManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import com.google.firebase.analytics.FirebaseAnalytics
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.BuildConfig
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class Telemetry(
    private val context: Context,
    private val consentManager: ConsentManager,
) {
    private val analytics get() = FirebaseAnalytics.getInstance(context)

    private val launchPrefs get() =
        context.getSharedPreferences("telemetry_launch", Context.MODE_PRIVATE)

    private val retentionPrefs get() =
        context.getSharedPreferences("retention_milestones", Context.MODE_PRIVATE)

    fun init() {
        seedRetentionFirstObservedLaunchAt()
        analytics.setAnalyticsCollectionEnabled(consentManager.analyticsEnabledNow())
        analytics.setUserProperty("app_version_name", BuildConfig.VERSION_NAME)
        analytics.setUserProperty("app_version_code", BuildConfig.VERSION_CODE.toString())
    }

    fun logEvent(name: String, params: Map<String, Any?> = emptyMap()) {
        if (!consentManager.analyticsEnabledNow()) return
        if (BuildConfig.DEBUG) validateParams(params)
        val bundle = Bundle()
        for ((k, v) in params) {
            when (v) {
                null -> {}
                is String -> bundle.putString(k, v)
                is Int -> bundle.putLong(k, v.toLong())
                is Long -> bundle.putLong(k, v)
                is Double -> bundle.putDouble(k, v)
                is Float -> bundle.putDouble(k, v.toDouble())
                is Boolean -> bundle.putString(k, v.toString())
                else -> bundle.putString(k, v.toString())
            }
        }
        analytics.logEvent(name, bundle)
    }

    fun logScreenView(route: String) {
        logEvent("screen_view", mapOf("screen_name" to screenName(route)))
    }

    fun logCtaTap(surface: String, action: String) {
        logEvent(
            "cta_tap",
            mapOf("surface" to safeLabel(surface), "action" to safeLabel(action))
        )
    }

    fun logMessageOpen(surface: String) {
        logEvent("message_open", mapOf("surface" to safeLabel(surface)))
    }

    fun logOtpCopied(surface: String) {
        logEvent("otp_copied", mapOf("surface" to safeLabel(surface)))
        observeDefaultSmsRole(successfulUse = true)
    }

    @Synchronized
    internal fun replyConsentToken(): String? {
        if (!consentManager.analyticsEnabledNow()) return null
        return retentionPrefs.getString(KEY_REPLY_CONSENT_TOKEN, null) ?: UUID.randomUUID().toString()
            .also { retentionPrefs.edit().putString(KEY_REPLY_CONSENT_TOKEN, it).apply() }
    }

    @Synchronized
    internal fun logSmsReplySent(consentToken: String?) {
        if (consentToken == null || consentToken != retentionPrefs.getString(KEY_REPLY_CONSENT_TOKEN, null)) return
        logEvent("sms_reply_sent")
        observeDefaultSmsRole(successfulUse = true)
    }

    internal fun onAnalyticsConsentChanged(enabled: Boolean) {
        if (enabled) {
            observeDefaultSmsRole()
        } else {
            synchronized(this) {
                retentionPrefs.edit().remove(KEY_REPLY_CONSENT_TOKEN).apply()
            }
        }
    }

    fun observeDefaultSmsRole() = observeDefaultSmsRole(successfulUse = false)

    private fun observeDefaultSmsRole(successfulUse: Boolean) {
        if (!consentManager.analyticsEnabledNow()) return
        runCatching {
            val held = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_SMS) == true
            } else {
                Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
            }
            if (held) observeDefaultSmsHeld(successfulUse)
        }
    }

    @Synchronized
    private fun observeDefaultSmsHeld(successfulUse: Boolean = false) {
        if (!consentManager.analyticsEnabledNow()) return
        val now = System.currentTimeMillis()
        val firstHeldAt = retentionPrefs.getLong(KEY_FIRST_DEFAULT_SMS_HELD_AT_MS, 0)
            .takeIf { retentionPrefs.contains(KEY_FIRST_DEFAULT_SMS_HELD_AT_MS) }
        when (DefaultSmsRetentionPolicy.eventName(
            firstHeldAt,
            now,
            retentionPrefs.getBoolean(KEY_DEFAULT_SMS_HELD_WEEK_TWO_LOGGED, false)
        )) {
            DefaultSmsRetentionPolicy.FIRST_OBSERVED -> {
                logEvent(DefaultSmsRetentionPolicy.FIRST_OBSERVED)
                retentionPrefs.edit().putLong(KEY_FIRST_DEFAULT_SMS_HELD_AT_MS, now).apply()
            }
            DefaultSmsRetentionPolicy.HELD_WEEK_TWO -> {
                logEvent(DefaultSmsRetentionPolicy.HELD_WEEK_TWO)
                retentionPrefs.edit().putBoolean(KEY_DEFAULT_SMS_HELD_WEEK_TWO_LOGGED, true).apply()
            }
        }
        if (successfulUse &&
            DefaultSmsRetentionPolicy.isWeekTwo(firstHeldAt, now) &&
            !retentionPrefs.getBoolean(KEY_DEFAULT_SMS_VALUE_WEEK_TWO_LOGGED, false)
        ) {
            logEvent("default_sms_value_w2")
            retentionPrefs.edit().putBoolean(KEY_DEFAULT_SMS_VALUE_WEEK_TWO_LOGGED, true).apply()
        }
    }

    fun logBeginCheckout(sku: String) {
        val itemId = safeLabel(sku)
        logEvent(
            FirebaseAnalytics.Event.BEGIN_CHECKOUT,
            mapOf(
                FirebaseAnalytics.Param.ITEM_ID to itemId,
                FirebaseAnalytics.Param.ITEM_NAME to itemId
            )
        )
        logEvent("checkout_started", mapOf("sku" to itemId))
    }

    fun logTrialStartAttempt(source: String, trigger: String) {
        logEvent(
            "trial_start_attempt",
            MonetizationTelemetryPolicy.trialStartAttemptParams(source, trigger)
        )
    }

    fun logTrialStartResult(source: String, trigger: String, outcome: String, reason: String? = null) {
        logEvent(
            "trial_start_result",
            MonetizationTelemetryPolicy.trialStartResultParams(source, trigger, outcome, reason)
        )
    }

    fun logTrialStarted(source: String) {
        val safeSource = safeLabel(source)
        logEvent("trial_started", mapOf("source" to safeSource))
        logEvent(
            "generate_lead",
            mapOf(
                "method" to "trial",
                "source" to safeSource
            )
        )
    }

    fun logTrialNudgeShown(milestone: Int) {
        logEvent("trial_nudge_shown", mapOf("milestone" to milestone))
    }

    fun logTrialNudgeCta(milestone: Int) {
        logEvent("trial_nudge_cta", mapOf("milestone" to milestone))
    }

    fun logPurchaseVerified(sku: String, value: Double, currency: String, tokenFingerprint: String) {
        val itemId = safeLabel(sku)
        val normalizedCurrency = currency.ifBlank { "XXX" }
        logEvent(
            FirebaseAnalytics.Event.PURCHASE,
            mapOf(
                FirebaseAnalytics.Param.ITEM_ID to itemId,
                FirebaseAnalytics.Param.ITEM_NAME to itemId,
                FirebaseAnalytics.Param.VALUE to value,
                FirebaseAnalytics.Param.CURRENCY to normalizedCurrency,
                FirebaseAnalytics.Param.TRANSACTION_ID to tokenFingerprint
            )
        )
        logEvent(
            "purchase_verified",
            mapOf(
                "sku" to itemId,
                "value" to value,
                "currency" to normalizedCurrency,
                "purchase_token_fingerprint" to tokenFingerprint
            )
        )
    }

    fun logPostValueTrialOfferShown(classifiedMessageCount: Int) {
        logEvent(
            "trial_offer_shown",
            mapOf(
                "surface" to "inbox_first_value",
                "classified_count" to classifiedMessageCount.coerceAtLeast(1)
            )
        )
    }

    fun logPostValueTrialOfferAction(action: String) {
        logEvent(
            "trial_offer_action",
            mapOf(
                "surface" to "inbox_first_value",
                "action" to safeLabel(action)
            )
        )
    }

    @Deprecated("Use logPurchaseVerified")
    fun logPurchaseCompleted(sku: String, value: Double, currency: String) {
        val itemId = safeLabel(sku)
        val normalizedCurrency = currency.ifBlank { "XXX" }
        logEvent(
            "purchase_completed",
            mapOf(
                "sku" to itemId,
                "value" to value,
                "currency" to normalizedCurrency
            )
        )
    }

    fun logFilterChanged(filter: String) {
        logEvent("filter_changed", mapOf("filter" to safeLabel(filter)))
    }

    fun logSearchUsed(surface: String) {
        logEvent("search_used", mapOf("surface" to safeLabel(surface)))
    }

    fun setUserProperty(name: String, value: String?) {
        if (!consentManager.analyticsEnabledNow()) return
        analytics.setUserProperty(name, value)
    }

    fun setUserId(uid: String?) {
        if (!consentManager.analyticsEnabledNow()) return
        analytics.setUserId(uid)
    }

    /**
     * Call from [com.smsclassifier.app.MainActivity] on resume: rate-limited [app_open],
     * once-per-UTC-day [daily_active], exact UTC D1/D3/D7 retention logging,
     * and [default_sms_set] on transition to default.
     */
    fun onMainActivityResume(defaultSmsNow: Boolean) {
        maybeLogRetentionMilestone()
        if (defaultSmsNow) runCatching { observeDefaultSmsHeld() }
        if (!consentManager.analyticsEnabledNow()) return
        val now = System.currentTimeMillis()
        val firstOpen = launchPrefs.getLong("first_open_at_ms", now)
        val ageDays = ((now - firstOpen) / 86_400_000L).coerceAtLeast(0L)
        setUserProperty("entitlement_state", AppContainer.entitlementManager.telemetryEntitlementLabel())
        setUserProperty("default_sms", if (defaultSmsNow) "true" else "false")
        setUserProperty("app_install_age_days", ageDays.toString())

        val lastOpen = launchPrefs.getLong("last_app_open_event_ts", 0L)
        if (now - lastOpen >= 60_000L) {
            logEvent("app_open")
            launchPrefs.edit().putLong("last_app_open_event_ts", now).apply()
        }

        val utcDay = Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate().toString()
        val lastDau = launchPrefs.getString("last_dau_date", null)
        if (lastDau != utcDay) {
            logEvent("daily_active", mapOf("dau_date" to utcDay))
            launchPrefs.edit().putString("last_dau_date", utcDay).apply()
        }

        val prevDefault = if (launchPrefs.contains("last_known_default_sms")) {
            launchPrefs.getBoolean("last_known_default_sms", false)
        } else {
            false
        }
        if (defaultSmsNow && !prevDefault) {
            logEvent("default_sms_set")
        }
        launchPrefs.edit().putBoolean("last_known_default_sms", defaultSmsNow).apply()
    }

    /** First successfully classified SMS (one-shot). */
    fun maybeLogFirstSmsClassified() {
        if (!consentManager.analyticsEnabledNow()) return
        if (launchPrefs.getBoolean("first_sms_classified_done", false)) return
        logEvent("first_sms_classified")
        launchPrefs.edit().putBoolean("first_sms_classified_done", true).apply()
    }

    fun logNotificationPermission(granted: Boolean) {
        logEvent(
            if (granted) "permission_post_notifications_granted"
            else "permission_post_notifications_denied"
        )
    }

    fun logConsentChanged(kind: String, value: Boolean) {
        logEvent(
            "consent_changed",
            mapOf("consent_kind" to kind, "value" to value.toString())
        )
    }

    private fun seedRetentionFirstObservedLaunchAt() {
        if (retentionPrefs.contains(KEY_RETENTION_FIRST_OBSERVED_LAUNCH_AT_MS)) return
        val now = System.currentTimeMillis()
        val launchFirstOpenAtMs = launchPrefs.getLong(KEY_FIRST_OPEN_AT_MS, now)
            .takeIf { launchPrefs.contains(KEY_FIRST_OPEN_AT_MS) }
        retentionPrefs.edit()
            .putLong(
                KEY_RETENTION_FIRST_OBSERVED_LAUNCH_AT_MS,
                RetentionMilestonePolicy.seedFirstObservedLaunchAt(
                    existingFirstObservedLaunchAtMs = null,
                    telemetryLaunchFirstOpenAtMs = launchFirstOpenAtMs,
                    nowMs = now,
                )
            )
            .apply()
    }

    private fun maybeLogRetentionMilestone() {
        if (!consentManager.analyticsEnabledNow()) return
        val now = System.currentTimeMillis()
        val firstObservedLaunchAtMs =
            retentionPrefs.getLong(KEY_RETENTION_FIRST_OBSERVED_LAUNCH_AT_MS, now)
                .takeIf { retentionPrefs.contains(KEY_RETENTION_FIRST_OBSERVED_LAUNCH_AT_MS) }
                ?: return
        val loggedMilestones = retentionMilestoneNames()
        val eventName = RetentionMilestonePolicy.dueEventName(
            firstObservedLaunchAtMs = firstObservedLaunchAtMs,
            nowMs = now,
            alreadyLogged = loggedMilestones,
        ) ?: return
        logEvent(eventName)
        retentionPrefs.edit().putBoolean(retentionLoggedKey(eventName), true).apply()
    }

    private fun retentionMilestoneNames(): Set<String> {
        return buildSet {
            if (retentionPrefs.getBoolean(retentionLoggedKey("retention_d1"), false)) add("retention_d1")
            if (retentionPrefs.getBoolean(retentionLoggedKey("retention_d3"), false)) add("retention_d3")
            if (retentionPrefs.getBoolean(retentionLoggedKey("retention_d7"), false)) add("retention_d7")
        }
    }

    private fun safeLabel(value: String): String {
        return value
            .lowercase()
            .replace(Regex("[^a-z0-9_]+"), "_")
            .trim('_')
            .take(40)
            .ifBlank { "unknown" }
    }

    private fun screenName(route: String): String {
        return when {
            route == "detail/{messageId}" || route.startsWith("detail/") -> "detail"
            route == "thread/{threadId}" || route.startsWith("thread/") -> "thread"
            route == "paywall/{trigger}" || route.startsWith("paywall/") -> "paywall"
            else -> safeLabel(route)
        }
    }

    private fun validateParams(params: Map<String, Any?>) {
        val digitRun = Regex("\\d{4,}")
        val phoneish = Regex("\\+?\\d{10,}")
        val emailish = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        val allowedDigitHeavyKeys = setOf(
            "seconds_since_first_open",
            "app_install_age_days",
            "score",
            "value",
            "dau_date",
            "count",
            "classified_count",
            "skipped",
            "uploaded",
            "failed",
            "purchase_token_fingerprint"
        )
        for ((k, v) in params) {
            if (k in allowedDigitHeavyKeys) continue
            val s = v?.toString() ?: continue
            if (digitRun.containsMatchIn(s) || phoneish.containsMatchIn(s) || emailish.containsMatchIn(s)) {
                throw IllegalArgumentException("Telemetry param may contain PII: key=$k")
            }
        }
    }

    companion object {
        private const val KEY_FIRST_OPEN_AT_MS = "first_open_at_ms"
        private const val KEY_RETENTION_FIRST_OBSERVED_LAUNCH_AT_MS = "first_observed_launch_at_ms"
        private const val KEY_FIRST_DEFAULT_SMS_HELD_AT_MS = "first_default_sms_held_at_ms"
        private const val KEY_DEFAULT_SMS_HELD_WEEK_TWO_LOGGED = "default_sms_held_w2_logged"
        private const val KEY_DEFAULT_SMS_VALUE_WEEK_TWO_LOGGED = "default_sms_value_w2_logged"
        private const val KEY_REPLY_CONSENT_TOKEN = "reply_consent_token"

        @JvmField
        var instance: Telemetry? = null

        private fun retentionLoggedKey(eventName: String) = "logged_$eventName"
    }
}
