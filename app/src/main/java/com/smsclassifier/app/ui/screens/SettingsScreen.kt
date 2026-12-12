package com.smsclassifier.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.PrivacyTip
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.BuildConfig
import com.smsclassifier.app.R
import com.smsclassifier.app.entitlement.EntitlementState
import com.smsclassifier.app.ui.components.AppScaffold
import com.smsclassifier.app.ui.theme.Spacing
import com.smsclassifier.app.ui.viewmodel.SettingsViewModel
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onDefaultSmsChanged: () -> Unit = {},
    onNavigateToNotifications: () -> Unit,
    onNavigateToExport: () -> Unit,
    onNavigateToLogs: () -> Unit,
    onNavigateToAbout: () -> Unit,
    onNavigateToPaywall: () -> Unit = {},
    onNavigateToConsent: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val isDefaultSms by viewModel.isDefaultSmsApp.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val activity = remember(context) { context.findActivity() }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val feedbackUploadEnabled by viewModel.feedbackUploadEnabled.collectAsState()
    var showFeedbackComposer by remember { mutableStateOf(false) }
    var feedbackText by remember { mutableStateOf("") }
    if (showFeedbackComposer) {
        var failed by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showFeedbackComposer = false },
            title = { Text("Help improve the app") },
            text = {
                androidx.compose.material3.OutlinedTextField(
                    value = feedbackText,
                    onValueChange = { feedbackText = it.take(1500) },
                    label = { Text("What happened?") },
                    placeholder = { Text("What were you trying to do? What went wrong?") },
                    minLines = 3,
                    maxLines = 6,
                    isError = failed,
                    supportingText = {
                        Text(if (failed) "Could not open an email app."
                             else "Leave out OTPs, phone numbers and private messages. Review your note and app version before sending.")
                    }
                )
            },
            confirmButton = {
                TextButton(enabled = feedbackText.isNotBlank(), onClick = {
                    failed = !viewModel.contactDeveloper(feedbackText)
                    if (!failed) {
                        feedbackText = ""
                        showFeedbackComposer = false
                    }
                }) { Text("Review in email") }
            },
            dismissButton = {
                TextButton(onClick = { showFeedbackComposer = false }) { Text("Cancel") }
            }
        )
    }
    var showFeedbackConsentDialog by remember { mutableStateOf(false) }
    var deleteConfirm by remember { mutableStateOf(false) }
    var deleteLoading by remember { mutableStateOf(false) }
    var entitlementState by remember { mutableStateOf(AppContainer.entitlementManager.currentState()) }

    val analyticsConsent by AppContainer.consentManager.analyticsConsent.collectAsState(
        initial = AppContainer.consentManager.analyticsEnabledNow()
    )
    val crashConsent by AppContainer.consentManager.crashlyticsConsent.collectAsState(
        initial = AppContainer.consentManager.crashlyticsEnabledNow()
    )

    LaunchedEffect(Unit) {
        viewModel.refreshDefaultSmsStatus()
        AppContainer.entitlementManager.refreshFromServer()
        entitlementState = AppContainer.entitlementManager.currentState()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                coroutineScope.launch {
                    AppContainer.entitlementManager.refreshFromServer()
                    entitlementState = AppContainer.entitlementManager.currentState()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val exportError by viewModel.lastExportError.collectAsState()
    LaunchedEffect(exportError) {
        exportError?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.consumeExportError()
        }
    }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshDefaultSmsStatus()
        onDefaultSmsChanged()
    }

    Box(modifier = modifier.fillMaxSize()) {
    AppScaffold(
        title = "Settings",
        onBack = onBack,
        snackbarHostState = snackbarHostState,
        modifier = Modifier.fillMaxSize(),
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.xl, vertical = Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.xl)
        ) {
            SettingsSection(title = "General") {
                Text("New in 1.3  ·  Find texts in folders, check Upcoming and review scam warnings in Protection. Open a message to change its folder or correct a warning.",
                    modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                SettingsRow(
                    icon = Icons.Default.Phone,
                    title = "Default SMS app",
                    subtitle = if (isDefaultSms)
                        "Imports and sorts SMS on this phone"
                    else
                        "Make this app default to import existing SMS and sort new ones",
                    trailing = {
                        if (!isDefaultSms) {
                            FilledTonalButton(
                                onClick = {
                                    val intent = viewModel.createDefaultSmsIntent()
                                    if (intent != null && activity != null) launcher.launch(intent)
                                }
                            ) { Text("Set default") }
                        } else {
                            Text(
                                text = "Active",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                )
                SectionDivider()
                SettingsRow(
                    icon = Icons.Default.Notifications,
                    title = "Notifications",
                    subtitle = "Manage alerts in Android settings",
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    onClick = onNavigateToNotifications
                )
            }

            SettingsSection(title = "Privacy & data") {
                Text(
                    text = stringResource(R.string.privacy_cloud_checks_summary),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SectionDivider()
                ToggleRow(
                    title = "Help us improve the app",
                    subtitle = "Share feature usage only. Message content is never included.",
                    checked = analyticsConsent,
                    onCheckedChange = { on ->
                    coroutineScope.launch {
                        AppContainer.consentManager.setAnalyticsConsent(on)
                        AppContainer.telemetry.logConsentChanged("analytics", on)
                    }
                    }
                )
                SectionDivider()
                ToggleRow(
                    title = "Crash reports",
                    subtitle = "Helps us fix bugs. No message text is included.",
                    checked = crashConsent,
                    onCheckedChange = { on ->
                    coroutineScope.launch {
                        AppContainer.consentManager.setCrashlyticsConsent(on)
                        AppContainer.telemetry.logConsentChanged("crash_reports", on)
                    }
                    }
                )
                SectionDivider()
                SettingsRow(
                    icon = Icons.Default.CloudUpload,
                    title = "Share mistake reports",
                    subtitle = "Send app mistake reports after private details are hidden.",
                    trailing = {
                        Switch(
                            checked = feedbackUploadEnabled,
                            onCheckedChange = { on ->
                                if (!on) {
                                    viewModel.setFeedbackUploadEnabled(false)
                                } else if (!viewModel.feedbackConsentAlreadyAcknowledged()) {
                                    showFeedbackConsentDialog = true
                                } else {
                                    viewModel.setFeedbackUploadEnabled(true)
                                }
                            }
                        )
                    }
                )
                SectionDivider()
                SettingsRow(
                    icon = Icons.Default.BugReport,
                    title = "Reports you've sent",
                    subtitle = "See reports you sent about app mistakes",
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    onClick = onNavigateToLogs
                )
                SectionDivider()
                SettingsRow(
                    icon = Icons.Default.PrivacyTip,
                    title = "Privacy policy",
                    subtitle = "Opens in browser",
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    onClick = {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(context.getString(R.string.privacy_policy_url)))
                        )
                    }
                )
                SectionDivider()
                SettingsRow(
                    icon = Icons.Default.Description,
                    title = "Export my data",
                    subtitle = "One zip with labels, full export, and mistake reports",
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    onClick = onNavigateToExport
                )
                SectionDivider()
                SettingsRow(
                    icon = Icons.Default.DeleteOutline,
                    title = "Delete my data",
                    subtitle = "Remove data linked to this phone",
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    onClick = {
                        if (!deleteLoading) deleteConfirm = true
                    }
                )
            }

            SettingsSection(title = "Pro") {
                val proActive = entitlementState == EntitlementState.PRO
                SettingsRow(
                    icon = Icons.Default.Star,
                    title = if (proActive) "Pro active" else "Upgrade to Pro",
                    subtitle = if (proActive) {
                        "Annual Pro is active on this device"
                    } else {
                        "Extra cloud checks for suspicious messages and links. Local warnings stay free."
                    },
                    trailing = {
                        if (proActive) {
                            Text(
                                text = "Active",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold
                            )
                        } else {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    onClick = if (proActive) null else onNavigateToPaywall
                )
            }

            SettingsSection(title = "Backup and switching") {
                com.smsclassifier.app.recovery.RecoveryTools(com.smsclassifier.app.data.AppDatabase.getDatabase(context))
            }

            SettingsSection(title = "Help") {
                SettingsRow(
                    icon = Icons.Default.Email,
                    title = "Contact developer",
                    subtitle = "Feedback, bug reports, and ideas",
                    trailing = {
                        FilledTonalButton(onClick = { showFeedbackComposer = true }) {
                            Text("Email")
                        }
                    }
                )
                SectionDivider()
                SettingsRow(
                    icon = Icons.Filled.Info,
                    title = "About",
                    subtitle = "Version and notices",
                    trailing = {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    onClick = onNavigateToAbout
                )
            }

            if (showFeedbackConsentDialog) {
                AlertDialog(
                    onDismissRequest = { showFeedbackConsentDialog = false },
                    title = { Text("Share mistake reports?") },
                    text = {
                        Text(
                            "When you report a mistake, send it to us so we can improve the app. " +
                                "OTPs, long numbers, phone numbers, links, and emails are hidden before upload. " +
                                "This is off unless you turn it on."
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                viewModel.markFeedbackConsentAcknowledged()
                                viewModel.setFeedbackUploadEnabled(true)
                                showFeedbackConsentDialog = false
                            }
                        ) { Text("Turn on") }
                    },
                    dismissButton = {
                        TextButton(onClick = { showFeedbackConsentDialog = false }) {
                            Text("Cancel")
                        }
                    }
                )
            }

            if (deleteConfirm) {
                AlertDialog(
                    onDismissRequest = { if (!deleteLoading) deleteConfirm = false },
                    title = { Text("Delete my data") },
                    text = {
                        Text(
                            buildAnnotatedString {
                                append(
                                    "This permanently removes all SMS classifications, feedback, " +
                                        "and account data on this device. "
                                )
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                    append("Your purchase will be preserved by Google Play.")
                                }
                                append(" Continue?")
                            }
                        )
                    },
                    confirmButton = {
                        TextButton(
                            enabled = !deleteLoading,
                            onClick = {
                                coroutineScope.launch {
                                    deleteLoading = true
                                    deleteConfirm = false
                                    val result = viewModel.deleteAllData()
                                    deleteLoading = false
                                    result.fold(
                                        onSuccess = {
                                            snackbarHostState.showSnackbar("All data deleted.")
                                            if (!AppContainer.consentManager.onboardingSeenNow()) {
                                                onNavigateToConsent()
                                            }
                                        },
                                        onFailure = {
                                            snackbarHostState.showSnackbar(
                                                "Can't reach us right now. Try again."
                                            )
                                        }
                                    )
                                }
                            }
                        ) { Text("Delete") }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = { deleteConfirm = false },
                            enabled = !deleteLoading
                        ) { Text("Cancel") }
                    }
                )
            }

            if (BuildConfig.DEBUG) {
                TextButton(
                    onClick = {
                        val id =
                            com.smsclassifier.app.data.SettingsRepository(context).installId
                        viewModel.openDeleteDataEmailFallback(id)
                    },
                    modifier = Modifier.padding(horizontal = 8.dp)
                ) {
                    Text("Debug: email delete-data request")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
        if (deleteLoading) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator()
            }
        }
    }
}
