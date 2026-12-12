package com.smsclassifier.app.ui.screens

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.R
import com.smsclassifier.app.analytics.Telemetry
import com.smsclassifier.app.ui.components.AppScaffold
import com.smsclassifier.app.ui.components.InfoCard
import com.smsclassifier.app.ui.components.PrimaryButton
import com.smsclassifier.app.ui.components.SecondaryButton
import com.smsclassifier.app.ui.theme.Spacing
import kotlinx.coroutines.launch

@Composable
fun ConsentOnboardingScreen(
    isDefaultSmsApp: Boolean,
    onContinueBasic: () -> Unit,
    onSetDefaultSms: () -> Unit,
    onCompleteOnboarding: (suspend (analyticsOn: Boolean, crashOn: Boolean) -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val consent = AppContainer.consentManager
    var step by rememberSaveable { mutableStateOf(0) }
    val onboardingAlreadySeen = remember { consent.onboardingSeenNow() }

    var analyticsOn by rememberSaveable {
        mutableStateOf(if (onboardingAlreadySeen) consent.analyticsEnabledNow() else true)
    }
    var crashOn by rememberSaveable {
        mutableStateOf(if (onboardingAlreadySeen) consent.crashlyticsEnabledNow() else true)
    }
    var rolePrompted by rememberSaveable { mutableStateOf(false) }
    var completionInFlight by remember { mutableStateOf(false) }
    val onboardingScrollState = remember(step) { ScrollState(0) }

    val finishOnboarding = {
        if (!completionInFlight) {
            completionInFlight = true
            scope.launch {
                try {
                    if (onCompleteOnboarding != null) {
                        onCompleteOnboarding(analyticsOn, crashOn)
                    } else {
                        applyConsentChoices(consent, analyticsOn, crashOn)
                        completeOnboarding(context, consent)
                    }
                    onContinueBasic()
                } finally {
                    completionInFlight = false
                }
            }
        }
    }
    LaunchedEffect(isDefaultSmsApp, rolePrompted, step) {
        if (isDefaultSmsApp && rolePrompted && step == 2) finishOnboarding()
    }

    AppScaffold(
        title = "Set up SMS Classifier",
        modifier = Modifier.fillMaxSize()
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(onboardingScrollState)
                    .padding(horizontal = Spacing.xl, vertical = Spacing.lg),
                verticalArrangement = Arrangement.spacedBy(Spacing.lg),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                StepProgress(step = step)

                when (step) {
                    0 -> WelcomeStep()
                    1 -> PrivacyStep(
                        context = context,
                        analyticsOn = analyticsOn,
                        crashOn = crashOn,
                        onAnalyticsChange = { analyticsOn = it },
                        onCrashChange = { crashOn = it }
                    )
                    2 -> DefaultSmsStep(
                        isDefaultSmsApp = isDefaultSmsApp,
                        rolePrompted = rolePrompted,
                        onSetDefaultSms = {
                            rolePrompted = true
                            onSetDefaultSms()
                        }
                    )
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.xl, vertical = Spacing.md),
                    verticalArrangement = Arrangement.spacedBy(Spacing.sm)
                ) {
                    if (step < 2) {
                        PrimaryButton(
                            text = "Continue",
                            onClick = { step++ }
                        )
                    } else {
                        PrimaryButton(
                            text = "Open inbox",
                            onClick = finishOnboarding,
                            enabled = isDefaultSmsApp && !completionInFlight
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StepProgress(step: Int) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        Text(
            text = "Step ${step + 1} of 3",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            repeat(3) { index ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(6.dp)
                        .clip(RoundedCornerShape(100.dp))
                        .background(
                            if (index <= step) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            }
                        )
                )
            }
        }
    }
}

@Composable
private fun WelcomeStep() {
    Text(
        text = "Find OTPs and spot risky texts",
        style = MaterialTheme.typography.headlineMedium,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center
    )
    Text(
        text = "SMS Classifier sorts your texts, highlights OTPs, and warns you when a message looks unsafe.",
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center
    )
    OnboardingDemoSamples()
}

@Composable
private fun PrivacyStep(
    context: Context,
    analyticsOn: Boolean,
    crashOn: Boolean,
    onAnalyticsChange: (Boolean) -> Unit,
    onCrashChange: (Boolean) -> Unit
) {
    Text(
        text = "Privacy and diagnostics",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth()
    )
    Text(
        text = "Diagnostics are on to help us fix problems. They never include message content.",
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center
    )
    InfoCard {
        Text(
            text = "Help improve the app",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = "These are on to help us find bugs. You can turn either off now or later in Settings.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        ConsentToggleRow(
            title = "Usage diagnostics",
            subtitle = "Feature usage only. Message content is not included.",
            checked = analyticsOn,
            onCheckedChange = onAnalyticsChange,
            testTag = "consent-analytics"
        )
        ConsentToggleRow(
            title = "Crash reports",
            subtitle = "Crash details only. Message text is not included.",
            checked = crashOn,
            onCheckedChange = onCrashChange,
            testTag = "consent-crash"
        )
        SecondaryButton(
            text = "Read privacy policy",
            onClick = {
                val url = context.getString(R.string.privacy_policy_url)
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            }
        )
    }
}

@Composable
private fun DefaultSmsStep(
    isDefaultSmsApp: Boolean,
    rolePrompted: Boolean,
    onSetDefaultSms: () -> Unit
) {
    Text(
        text = "Make this your texting app",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth()
    )
    Text(
        text = "This lets SMS Classifier import your texts and sort new messages.",
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
        textAlign = TextAlign.Center
    )
    InfoCard {
        Text(
            text = if (isDefaultSmsApp) "SMS Classifier is your texting app" else "Set as default SMS app",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            text = when {
                !isDefaultSmsApp -> "Your existing SMS stay on this phone. RCS chats do not transfer and MMS support is limited. Switch back in Android Settings under Default apps at any time."
                rolePrompted -> "Setup complete. Opening your inbox."
                else -> "SMS Classifier is ready. Select Open inbox to continue."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (isDefaultSmsApp) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                androidx.compose.material3.Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Text(
                    text = "Ready",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }
        } else {
            SecondaryButton(
                text = "Set as default SMS app",
                onClick = onSetDefaultSms
            )
        }
    }
}

@Composable
private fun ConsentToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}

private suspend fun applyConsentChoices(
    consent: com.smsclassifier.app.analytics.ConsentManager,
    analyticsOn: Boolean,
    crashOn: Boolean
) {
    consent.setAnalyticsConsent(analyticsOn)
    consent.setCrashlyticsConsent(crashOn)
}

private suspend fun completeOnboarding(
    context: Context,
    consent: com.smsclassifier.app.analytics.ConsentManager
) {
    consent.markOnboardingConsentSeen()

    val launchPrefs = context.getSharedPreferences("telemetry_launch", Context.MODE_PRIVATE)
    val alreadyLogged = launchPrefs.getBoolean("logged_app_first_open", false)
    launchPrefs.edit()
        .putLong("first_open_at_ms", System.currentTimeMillis())
        .putBoolean("logged_app_first_open", true)
        .apply()
    if (!alreadyLogged) {
        Telemetry.instance?.logEvent("app_first_open")
    }
    Telemetry.instance?.logEvent("onboarding_complete")
}
