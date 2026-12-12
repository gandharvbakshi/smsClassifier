package com.smsclassifier.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.data.SettingsRepository
import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.ui.badges.SensitivityType
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import androidx.compose.material.icons.filled.Delete
import com.smsclassifier.app.ui.components.SingleSmsDeleteDialog
import com.smsclassifier.app.ui.components.AlreadyActedDialog
import com.smsclassifier.app.ui.components.GuardedCopyDialog
import com.smsclassifier.app.ui.components.MessageSenderCard
import com.smsclassifier.app.ui.components.MessageVerdictBand
import com.smsclassifier.app.ui.components.MessageVerdictTone
import com.smsclassifier.app.ui.components.OrganizeMessage
import com.smsclassifier.app.ui.components.OtpHeroCard
import com.smsclassifier.app.ui.components.ReportWrongButton
import com.smsclassifier.app.ui.components.RiskDecisionDialog
import com.smsclassifier.app.ui.components.RiskWarningCard
import com.smsclassifier.app.ui.components.RiskWarningPolicy
import com.smsclassifier.app.ui.components.VerifyIndependentlyDialog
import com.smsclassifier.app.ui.components.WhyList
import com.smsclassifier.app.util.ArrivalRisk
import com.smsclassifier.app.ui.viewmodel.DetailViewModel
import com.smsclassifier.app.util.ClassificationUtils
import com.smsclassifier.app.util.LinkInteractionPolicy
import com.smsclassifier.app.util.ReplyPolicy
import com.smsclassifier.app.util.formatFriendlyTime
import com.smsclassifier.app.util.SenderNameResolver
import com.smsclassifier.app.util.SmsRedactor
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(
    messageId: Long,
    viewModel: DetailViewModel,
    onBack: () -> Unit,
    onReply: (MessageEntity) -> Unit,
    showReplyWarningOnOpen: Boolean = false,
    onReplyWarningShown: () -> Unit = {},
    onOpenPaywall: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val message by viewModel.message.collectAsState()
    val isRetrying by viewModel.isRetrying.collectAsState()
    val canUndoRisk by viewModel.canUndoRisk.collectAsState()
    
    LaunchedEffect(messageId) {
        viewModel.loadMessage(messageId)
    }
    
    val snackbarHostState = remember { SnackbarHostState() }
    val clipboardManager = LocalClipboardManager.current
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val entitlementManager = AppContainer.entitlementManager
    val trialAvailable = !entitlementManager.hasTrialStarted()
    val trialLabel = entitlementManager.trialDurationLabel()

    var showDelete by remember(messageId) { mutableStateOf(false) }
    var showReportDialog by remember { mutableStateOf(false) }
    var reportNote by remember { mutableStateOf("") }
    var reportType by remember { mutableStateOf<ReportIssueOption?>(null) }
    var reportCorrectedOtpIntent by remember { mutableStateOf<String?>(null) }
    var reportSubmitting by remember { mutableStateOf(false) }
    val reportSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val canReply = message?.let { ReplyPolicy.recipient(it.sender) != null } == true
    val warningText = remember(
        message?.id,
        message?.body,
        message?.isPhishing,
        message?.phishScore,
        message?.userCorrected,
        message?.riskCorrected,
        message?.reasonsJson
    ) {
        val loaded = message ?: return@remember null
        RiskWarningPolicy.warningText(
            arrivalReason = ArrivalRisk.reason(loaded.body),
            classifierCaution = ClassificationUtils.requiresCaution(loaded),
            fallback = ClassificationUtils.plainReasons(loaded, parseReasons(loaded.reasonsJson)).firstOrNull(),
            riskDismissed = loaded.riskCorrected && loaded.isPhishing != true
        )
    }
    val riskDismissed = message?.let { it.riskCorrected && it.isPhishing != true } == true
    val riskVisible = warningText != null
    val riskyReply = RiskWarningPolicy.replyNeedsConfirmation(
        riskVisible = riskVisible,
        policyRequires = message?.let(ReplyPolicy::requiresConfirmation) == true
    )
    var showReplyWarning by rememberSaveable(messageId) { mutableStateOf(false) }
    var showVerify by remember(messageId) { mutableStateOf(false) }
    var showActed by remember(messageId) { mutableStateOf(false) }
    var pendingRiskKind by remember(messageId) { mutableStateOf<RiskWarningPolicy.DecisionKind?>(null) }
    var contributeRedacted by remember(messageId) { mutableStateOf(false) }
    var guardedCopyText by remember(messageId) { mutableStateOf<String?>(null) }
    LaunchedEffect(showReplyWarningOnOpen, message) {
        val loaded = message ?: return@LaunchedEffect
        if (showReplyWarningOnOpen) {
            showReplyWarning = riskVisible || ReplyPolicy.route(loaded) == ReplyPolicy.Route.CONFIRM
            onReplyWarningShown()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        "Message details",
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleMedium
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { showDelete = true }, enabled = message?.id == messageId) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete message")
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        bottomBar = {
            message?.let { loaded ->
                Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .testTag("detail-reply-bar")
                    ) {
                        if (canReply) {
                            OutlinedButton(
                                onClick = {
                                    AppContainer.telemetry.logCtaTap("detail", "reply")
                                    if (riskyReply) showReplyWarning = true else onReply(loaded)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("detail-reply")
                            ) {
                                Text(if (riskyReply) "Reply…" else "Reply")
                            }
                        } else {
                            Text(
                                text = ReplyPolicy.UNAVAILABLE_MESSAGE,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("detail-reply-unavailable"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        message?.let { msg ->
            val friendlySender = SenderNameResolver.resolve(msg.sender)
            val otpCode = remember(msg.id, msg.body, msg.sender, msg.isOtp, msg.userCorrected) {
                ClassificationUtils.extractOtpForCopy(msg)
            }
            val reasons = parseReasons(msg.reasonsJson)
            val riskLevel = ClassificationUtils.detailRiskLevel(msg)
            val unchecked = riskLevel == ClassificationUtils.RiskLevel.NONE
            val hasError = unchecked && !msg.userCorrected && reasons.any {
                it.contains("Classification error", ignoreCase = true) ||
                    it.contains("using basic on-device", ignoreCase = true)
            }
            val showUpgrade = AppContainer.entitlementManager.shouldShowDetailUnlockPlaceholder(msg) &&
                !hasError && !msg.userCorrected && msg.type == 1
            val linkSafetyPassed = RiskWarningPolicy.allowMessageLinks(
                riskVisible = riskVisible,
                policyAllowed = riskLevel == ClassificationUtils.RiskLevel.LOW &&
                    LinkInteractionPolicy.isAllowed(
                        scamLikely = ClassificationUtils.requiresCaution(msg),
                        linkVerdictsJson = msg.linkVerdictsJson,
                        messageBody = msg.body
                    )
            )
            val phone = ReplyPolicy.recipient(msg.sender)
            val plainReasons = ClassificationUtils.plainReasons(msg, reasons)
            Column(
                modifier = modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(remember(msg.id) { ScrollState(0) })
                    .padding(16.dp)
                    .testTag("detail-scroll"),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                warningText?.let { reason ->
                    RiskWarningCard(
                        reason = reason,
                        canUndo = canUndoRisk,
                        onVerify = { showVerify = true },
                        onAlreadyActed = { showActed = true },
                        onReportScam = {
                            contributeRedacted = false
                            pendingRiskKind = RiskWarningPolicy.DecisionKind.REPORT_SCAM
                        },
                        onLooksLegitimate = {
                            contributeRedacted = false
                            pendingRiskKind = RiskWarningPolicy.DecisionKind.LOOKS_LEGITIMATE
                        },
                        onUndo = {
                            viewModel.undoRiskDecision { saved ->
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (saved) "Restored the previous warning."
                                        else "Could not restore the previous warning."
                                    )
                                }
                            }
                        }
                    )
                }
                if (canUndoRisk && !riskVisible) {
                    TextButton(onClick = { viewModel.undoRiskDecision() }) {
                        Text("Marked as legitimate  ·  Undo")
                    }
                }
                MessageSenderCard(
                    friendlySender = friendlySender,
                    rawSender = msg.sender,
                    timestamp = formatFriendlyTime(msg.ts),
                    body = msg.body,
                    linksEnabled = linkSafetyPassed,
                    copyGuarded = RiskWarningPolicy.copyIsGuarded(riskVisible),
                    onCopyMessage = {
                        if (RiskWarningPolicy.copyIsGuarded(riskVisible)) {
                            guardedCopyText = msg.body
                        } else {
                            clipboardManager.setText(AnnotatedString(msg.body))
                            AppContainer.telemetry.logCtaTap("detail", "copy_message")
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar("Message copied to clipboard")
                            }
                        }
                    },
                    onOpenLink = { url ->
                        if (linkSafetyPassed) {
                            AppContainer.telemetry.logCtaTap("detail", "open_safe_link")
                            runCatching { uriHandler.openUri(url) }
                                .onFailure {
                                    coroutineScope.launch {
                                        snackbarHostState.showSnackbar("Could not open this link")
                                    }
                                }
                        } else {
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar("This link stays closed until the message is safe")
                            }
                        }
                    }
                )
                OrganizeMessage(message = msg)

                if (phone != null && !riskVisible) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        TextButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                clipboardManager.setText(AnnotatedString(phone))
                                coroutineScope.launch { snackbarHostState.showSnackbar("Number copied") }
                            }
                        ) { Text("Copy number") }
                        TextButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                val intent = Intent(Intent.ACTION_INSERT_OR_EDIT).apply {
                                    type = ContactsContract.Contacts.CONTENT_ITEM_TYPE
                                    putExtra(ContactsContract.Intents.Insert.PHONE, phone)
                                }
                                runCatching { context.startActivity(intent) }.onFailure {
                                    coroutineScope.launch { snackbarHostState.showSnackbar("Could not open Contacts") }
                                }
                            }
                        ) { Text("Save contact") }
                    }
                }

                if (!riskVisible && !riskDismissed && ClassificationUtils.requiresCaution(msg)) {
                    val high = riskLevel == ClassificationUtils.RiskLevel.HIGH
                    val tone = if (high) MessageVerdictTone.SCAM else MessageVerdictTone.CAUTION
                    MessageVerdictBand(
                        tone = tone,
                        title = if (high) "This looks like a scam" else "Be careful",
                        body = "Verify the sender independently. Avoid links and keep personal details private."
                    )
                    if (plainReasons.isNotEmpty()) {
                        WhyList(title = "Why it looks risky", reasons = plainReasons, tone = tone)
                    }
                }

                if (otpCode != null && !riskVisible) {
                    OtpHeroCard(
                        message = msg,
                        code = otpCode,
                        onCopy = {
                            clipboardManager.setText(AnnotatedString(otpCode))
                            AppContainer.telemetry.logOtpCopied("detail")
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar("OTP copied to clipboard")
                            }
                        }
                    )
                }

                if (showUpgrade && !riskVisible && !riskDismissed) {
                    Text(
                        "Local checks can miss scams. Pro can also check message text and sender in the cloud over HTTPS.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = {
                        AppContainer.telemetry.logEvent("pro_feature_blocked", mapOf("surface" to "detail"))
                        onOpenPaywall()
                    }) {
                        Text(if (trialAvailable) "See $trialLabel trial details" else "See Pro features")
                    }
                }

                if (hasError) {
                    Text("Scam check unavailable. Verify the sender before acting.")
                    if (AppContainer.entitlementManager.isPro()) {
                        OutlinedButton(
                            onClick = { viewModel.retryClassification() },
                            enabled = !isRetrying
                        ) { Text(if (isRetrying) "Retrying..." else "Retry check") }
                    }
                } else if (unchecked && !showUpgrade && !riskVisible && msg.type == 1) {
                    Text(
                        if (msg.userCorrected) "Your correction was saved. The sender is unverified."
                        else "No cloud verdict. Check the sender independently.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (riskLevel == ClassificationUtils.RiskLevel.LOW && otpCode == null && msg.type == 1) {
                    Text(
                        "No scam signs detected. This does not verify the sender.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                ReportWrongButton(
                    onClick = {
                        AppContainer.telemetry.logEvent(
                            "feedback_started",
                            mapOf("surface" to "detail")
                        )
                        reportNote = ""
                        reportType = null
                        reportCorrectedOtpIntent = null
                        showReportDialog = true
                    }
                )
            }
        } ?: run {
            Box(modifier = Modifier.fillMaxSize()) {
                CircularProgressIndicator()
            }
        }
    }

    if (showDelete) {
        message?.takeIf { it.id == messageId }?.let { target ->
            SingleSmsDeleteDialog(
                message = target,
                deletion = viewModel.bulkDelete,
                onDismiss = { showDelete = false },
                onDeleted = onBack
            )
        }
    }

    if (showReplyWarning && riskyReply) {
        AlertDialog(
            onDismissRequest = { showReplyWarning = false },
            title = { Text("Reply to this sender?") },
            text = {
                Text("This message was flagged as suspicious. Replying may confirm your number is active. Keep passwords, verification codes, and financial details private.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showReplyWarning = false
                        message?.let(onReply)
                    },
                    modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                ) { Text("Reply anyway") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showReplyWarning = false },
                    modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                ) { Text("Cancel") }
            }
        )
    }

    if (showReportDialog) {
        val closeSheet = {
            showReportDialog = false
            reportNote = ""
            reportType = null
            reportCorrectedOtpIntent = null
            reportSubmitting = false
        }
        ModalBottomSheet(
            onDismissRequest = {
                AppContainer.telemetry.logEvent(
                    "feedback_cancelled",
                    mapOf("surface" to "detail")
                )
                closeSheet()
            },
            sheetState = reportSheetState
        ) {
            ReportClassificationSheet(
                redactedPreview = message?.let { previewMsg ->
                    val installId = SettingsRepository(context).installId
                    SmsRedactor.redactForTraining(previewMsg.body, installId)
                },
                selectedOption = reportType,
                selectedOtpIntent = reportCorrectedOtpIntent,
                note = reportNote,
                submitting = reportSubmitting,
                onOptionSelected = {
                    reportType = it
                    if (it.correctionKind != "other") {
                        reportCorrectedOtpIntent = null
                    }
                },
                onOtpIntentSelected = { reportCorrectedOtpIntent = it },
                onNoteChange = { reportNote = it },
                onCancel = {
                    AppContainer.telemetry.logEvent(
                        "feedback_cancelled",
                        mapOf("surface" to "detail")
                    )
                    closeSheet()
                },
                onSubmit = {
                    if (!reportSubmitting) {
                        val selected = reportType
                        val correctedIntent = if (selected?.correctionKind == "other") {
                            reportCorrectedOtpIntent
                        } else {
                            null
                        }
                        val finalNote = buildString {
                            selected?.let { append(it.title).append(". ").append(it.description) }
                            if (reportNote.isNotBlank()) {
                                if (isNotBlank()) append(" ")
                                append(reportNote.trim())
                            }
                        }.trim()
                        reportSubmitting = true
                        val uploadsEnabled = SettingsRepository(context).feedbackUploadEnabled
                        viewModel.reportAsWrong(
                            selected?.correctionKind ?: "other",
                            finalNote,
                            correctedIntent
                        ) { saved ->
                            closeSheet()
                            coroutineScope.launch {
                                snackbarHostState.showSnackbar(
                                    if (!saved) {
                                        "Report could not be saved. Try again."
                                    } else if (uploadsEnabled) {
                                        "Report saved and queued for redacted upload."
                                    } else {
                                        "Report saved on this phone. Turn on redacted uploads to send it."
                                    }
                                )
                            }
                        }
                    }
                }
            )
        }
    }

    if (showVerify) {
        VerifyIndependentlyDialog(onDismiss = { showVerify = false })
    }
    if (showActed) {
        AlreadyActedDialog(
            body = message?.body.orEmpty(),
            onDismiss = { showActed = false },
            onDial1930 = {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse(RiskWarningPolicy.LOSS_DIAL_URI))
                runCatching { context.startActivity(intent) }.onFailure {
                    coroutineScope.launch { snackbarHostState.showSnackbar("Could not open the phone app") }
                }
            },
            onOpenUrl = { url ->
                if (RiskWarningPolicy.isOfficialHttp(url)) {
                    runCatching { uriHandler.openUri(url) }.onFailure {
                        coroutineScope.launch { snackbarHostState.showSnackbar("Could not open this link") }
                    }
                }
            }
        )
    }
    guardedCopyText?.let { pendingCopy ->
        GuardedCopyDialog(
            onDismiss = { guardedCopyText = null },
            onCopyAnyway = {
                clipboardManager.setText(AnnotatedString(pendingCopy))
                guardedCopyText = null
                coroutineScope.launch { snackbarHostState.showSnackbar("Copied to clipboard") }
            }
        )
    }
    pendingRiskKind?.let { kind ->
        val settings = SettingsRepository(context)
        val consentReady = settings.feedbackUploadEnabled && settings.feedbackConsentAcknowledged
        RiskDecisionDialog(
            kind = kind,
            contribute = contributeRedacted,
            consentAllowsUpload = consentReady,
            onContributeChange = { contributeRedacted = it },
            onDismiss = {
                pendingRiskKind = null
                contributeRedacted = false
            },
            onSave = {
                val loaded = message
                val decision = when (kind) {
                    RiskWarningPolicy.DecisionKind.REPORT_SCAM ->
                        RiskWarningPolicy.reportScam(loaded?.phishScore)
                    RiskWarningPolicy.DecisionKind.LOOKS_LEGITIMATE ->
                        RiskWarningPolicy.looksLegitimate()
                }
                val optedIn = contributeRedacted
                val uploadsOn = settings.feedbackUploadEnabled
                val acked = settings.feedbackConsentAcknowledged
                pendingRiskKind = null
                contributeRedacted = false
                if (loaded != null) {
                    viewModel.applyRiskDecision(
                        decision = decision,
                        contributeRedacted = optedIn,
                        uploadEnabled = uploadsOn,
                        consentAcknowledged = acked
                    ) { saved ->
                        val queued = saved && RiskWarningPolicy.mayQueueRedactedUpload(
                            optedIn = optedIn,
                            uploadEnabled = uploadsOn,
                            consentAcknowledged = acked
                        )
                        coroutineScope.launch {
                            snackbarHostState.showSnackbar(
                                when {
                                    !saved -> "Could not save that choice. Try again."
                                    queued -> "Saved on this phone and queued as a redacted upload."
                                    optedIn -> "Saved on this phone. Redacted uploads are off, so nothing was sent."
                                    else -> "Saved on this phone."
                                }
                            )
                        }
                    }
                }
            }
        )
    }
}

private data class ReportIssueOption(
    val title: String,
    val description: String,
    val correctionKind: String
)

private val reportIssueOptions = listOf(
    ReportIssueOption(
        title = "Should be OTP",
        description = "This message should be classified as OTP.",
        correctionKind = "actually_otp"
    ),
    ReportIssueOption(
        title = "Should not be OTP",
        description = "This message should not be classified as OTP.",
        correctionKind = "not_otp"
    ),
    ReportIssueOption(
        title = "Wrong OTP purpose",
        description = "The OTP type or purpose is incorrect.",
        correctionKind = "other"
    ),
    ReportIssueOption(
        title = "Should be scam",
        description = "This message should be marked as a scam.",
        correctionKind = "phishing"
    ),
    ReportIssueOption(
        title = "Should not be scam",
        description = "This message should not be marked as a scam.",
        correctionKind = "not_phishing"
    ),
    ReportIssueOption(
        title = "Missing from Upcoming",
        description = "This bill or pre-debit notice was missed.",
        correctionKind = "missed_reminder"
    )
)

private data class CanonicalOtpIntentOption(
    val intent: String,
    val label: String
)

private val canonicalOtpIntentOptions = listOf(
    "BANK_OR_CARD_TXN_OTP",
    "UPI_TXN_OR_PIN_OTP",
    "FINANCIAL_LOGIN_OTP",
    "APP_ACCOUNT_CHANGE_OTP",
    "APP_LOGIN_OTP",
    "KYC_OR_ESIGN_OTP",
    "DELIVERY_OR_SERVICE_OTP",
    "GENERIC_APP_ACTION_OTP"
).map { intent ->
    CanonicalOtpIntentOption(
        intent = intent,
        label = ClassificationUtils.humanizeIntent(intent) ?: intent
    )
}

@Composable
private fun ReportClassificationSheet(
    redactedPreview: String?,
    selectedOption: ReportIssueOption?,
    selectedOtpIntent: String?,
    note: String,
    submitting: Boolean,
    onOptionSelected: (ReportIssueOption) -> Unit,
    onOtpIntentSelected: (String) -> Unit,
    onNoteChange: (String) -> Unit,
    onCancel: () -> Unit,
    onSubmit: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Report a mistake",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "Tell us what looked wrong. This helps improve OTPs and scam warnings.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (!redactedPreview.isNullOrBlank()) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "Upload preview",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = redactedPreview,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "What should be corrected?",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                reportIssueOptions.forEach { option ->
                    ReportIssueOptionRow(
                        option = option,
                        selected = selectedOption == option,
                        enabled = !submitting,
                        onClick = { onOptionSelected(option) }
                    )
                }
            }

            if (selectedOption?.correctionKind == "other") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Pick the correct OTP purpose",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Choose what the code was meant for.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    canonicalOtpIntentOptions.forEach { option ->
                        CanonicalIntentOptionRow(
                            label = option.label,
                            selected = selectedOtpIntent == option.intent,
                            enabled = !submitting,
                            onClick = { onOtpIntentSelected(option.intent) }
                        )
                    }
                }
            }

            OutlinedTextField(
                value = note,
                onValueChange = onNoteChange,
                label = { Text("Any feedback for the developer? (optional)") },
                placeholder = { Text("Add context, expected label, or why this felt wrong.") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 3,
                maxLines = 5,
                enabled = !submitting
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onCancel, enabled = !submitting) {
                Text("Cancel")
            }
            val canSubmit = when {
                submitting -> false
                selectedOption == null -> note.isNotBlank()
                selectedOption.correctionKind == "other" -> selectedOtpIntent != null
                else -> true
            }
            Button(
                onClick = onSubmit,
                enabled = canSubmit
            ) {
                if (submitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Submitting")
                } else {
                    Text("Submit report")
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun ReportIssueOptionRow(
    option: ReportIssueOption,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    option.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    option.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun CanonicalIntentOptionRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
        shape = MaterialTheme.shapes.medium,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled
            )
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

private fun parseReasons(json: String?): List<String> {
    if (json.isNullOrBlank()) return emptyList()
    return try {
        Json.parseToJsonElement(json).jsonArray.map { it.jsonPrimitive.content }
    } catch (e: Exception) {
        emptyList()
    }
}
