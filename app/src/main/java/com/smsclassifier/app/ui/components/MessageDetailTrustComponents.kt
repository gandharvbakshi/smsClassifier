package com.smsclassifier.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.smsclassifier.app.util.MessageLinkParser
import com.smsclassifier.app.ui.theme.PhishingRed
import com.smsclassifier.app.ui.theme.PhishingRedSoft
import com.smsclassifier.app.ui.theme.SuspiciousAmber
import com.smsclassifier.app.ui.theme.SuspiciousAmberText
import com.smsclassifier.app.ui.theme.avatarColor

enum class MessageVerdictTone { CAUTION, SCAM }

@Composable
fun MessageSenderCard(
    friendlySender: String,
    rawSender: String,
    timestamp: String,
    body: String,
    modifier: Modifier = Modifier,
    linksEnabled: Boolean = false,
    copyGuarded: Boolean = false,
    onCopyMessage: () -> Unit = {},
    onOpenLink: (String) -> Unit = {}
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top
            ) {
                Surface(
                    modifier = Modifier.size(40.dp),
                    shape = CircleShape,
                    color = avatarColor(rawSender),
                    contentColor = Color.White
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = friendlySender.firstOrNull()?.uppercaseChar()?.toString() ?: "?",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = friendlySender,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (friendlySender != rawSender) {
                        Text(
                            text = rawSender,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Text(
                    text = timestamp,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.End
                )
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp),
                color = MaterialTheme.colorScheme.outlineVariant
            ) {}
            SelectableMessageBody(
                body = body,
                linksEnabled = linksEnabled,
                selectionEnabled = !copyGuarded,
                onOpenLink = onOpenLink
            )
            if (!linksEnabled && MessageLinkParser.findLinks(body).isNotEmpty()) {
                Text(
                    text = "Links are disabled until this message passes a safety check.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(
                    onClick = onCopyMessage,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (copyGuarded) "Copy message…" else "Copy message",
                        modifier = Modifier.padding(start = 8.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectableMessageBody(
    body: String,
    linksEnabled: Boolean,
    selectionEnabled: Boolean,
    onOpenLink: (String) -> Unit
) {
    val links = remember(body) { MessageLinkParser.findLinks(body) }
    val linkColor = MaterialTheme.colorScheme.primary
    val annotatedBody = remember(body, links, linksEnabled, linkColor) {
        buildAnnotatedString {
            append(body)
            if (linksEnabled) {
                links.forEach { link ->
                    addStringAnnotation(
                        tag = "URL",
                        annotation = link.url,
                        start = link.start,
                        end = link.endExclusive
                    )
                    addStyle(
                        style = SpanStyle(
                            color = linkColor,
                            textDecoration = TextDecoration.Underline
                        ),
                        start = link.start,
                        end = link.endExclusive
                    )
                }
            }
        }
    }

    if (!selectionEnabled) {
        Text(
            text = body,
            style = MaterialTheme.typography.bodyLarge,
            lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
        )
        return
    }
    SelectionContainer {
        if (linksEnabled && links.isNotEmpty()) {
            ClickableText(
                text = annotatedBody,
                style = MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
                ),
                onClick = { offset ->
                    annotatedBody
                        .getStringAnnotations(tag = "URL", start = offset, end = offset)
                        .firstOrNull()
                        ?.let { onOpenLink(it.item) }
                }
            )
        } else {
            Text(
                text = body,
                style = MaterialTheme.typography.bodyLarge,
                lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
            )
        }
    }
}

@Composable
fun MessageVerdictBand(
    tone: MessageVerdictTone,
    title: String,
    body: String,
    modifier: Modifier = Modifier
) {
    val dark = isSystemInDarkTheme()
    val contentColor = when (tone) {
        MessageVerdictTone.CAUTION -> if (dark) SuspiciousAmber else SuspiciousAmberText
        MessageVerdictTone.SCAM -> MaterialTheme.colorScheme.error
    }
    val containerColor = when (tone) {
        MessageVerdictTone.CAUTION -> SuspiciousAmber.copy(alpha = 0.15f)
        MessageVerdictTone.SCAM -> if (dark) PhishingRed.copy(alpha = 0.18f) else PhishingRedSoft
    }
    val icon = when (tone) {
        MessageVerdictTone.CAUTION -> Icons.Default.Warning
        MessageVerdictTone.SCAM -> Icons.Default.Warning
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        contentColor = contentColor
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(22.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = contentColor
                )
            }
        }
    }
}

@Composable
fun WhyList(
    title: String,
    reasons: List<String>,
    tone: MessageVerdictTone,
    modifier: Modifier = Modifier
) {
    val icon = when (tone) {
        MessageVerdictTone.SCAM -> Icons.Default.Warning
        MessageVerdictTone.CAUTION -> Icons.Default.Warning
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = title.uppercase(),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        reasons.forEach { reason ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
fun ReportWrongButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
        )
    ) {
        Icon(
            imageVector = Icons.Default.Info,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = "Report a mistake",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(start = 8.dp)
        )
    }
}

@Composable
fun RiskWarningCard(
    reason: String,
    canUndo: Boolean,
    onVerify: () -> Unit,
    onAlreadyActed: () -> Unit,
    onReportScam: () -> Unit,
    onLooksLegitimate: () -> Unit,
    onUndo: () -> Unit,
    modifier: Modifier = Modifier
) {
    val dark = isSystemInDarkTheme()
    val contentColor = MaterialTheme.colorScheme.error
    val containerColor = if (dark) PhishingRed.copy(alpha = 0.18f) else PhishingRedSoft
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("risk-warning"),
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        contentColor = contentColor
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Check this before you act",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(text = reason, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "This check stays on your phone.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            Button(
                onClick = onVerify,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("risk-verify")
            ) {
                Text(RiskWarningPolicy.SAFE_ACTION_LABEL)
            }
            OutlinedButton(
                onClick = onAlreadyActed,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("risk-acted"),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = contentColor)
            ) {
                Text("I already acted")
            }
            OutlinedButton(
                onClick = onReportScam,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("risk-report-scam"),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = contentColor)
            ) {
                Text("Report scam")
            }
            OutlinedButton(
                onClick = onLooksLegitimate,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("risk-looks-legitimate"),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = contentColor)
            ) {
                Text("Looks legitimate")
            }
            if (canUndo) {
                TextButton(
                    onClick = onUndo,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("risk-undo")
                ) {
                    Text("Undo warning")
                }
            }
        }
    }
}

@Composable
fun VerifyIndependentlyDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(RiskWarningPolicy.SAFE_ACTION_LABEL) },
        text = { Text(RiskWarningPolicy.SAFE_ACTION_BODY) },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("risk-verify-close")
            ) {
                Text("OK")
            }
        }
    )
}

@Composable
fun AlreadyActedDialog(
    body: String,
    onDismiss: () -> Unit,
    onDial1930: () -> Unit,
    onOpenUrl: (String) -> Unit
) {
    val plan = RiskWarningPolicy.actedPlan(body)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("I already acted") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("Nothing is sent for you. These open official India services.")
                Text(plan.title, fontWeight = FontWeight.SemiBold)
                plan.primary.forEach { action ->
                    OfficialActionButton(
                        action = action,
                        emphasized = true,
                        onDial1930 = onDial1930,
                        onOpenUrl = onOpenUrl
                    )
                }
                if (plan.secondary.isNotEmpty()) {
                    Text(
                        text = if (plan.primary.firstOrNull() == RiskWarningPolicy.OfficialAction.CHAKSHU) {
                            "If you lost money"
                        } else {
                            "To report the communication"
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    plan.secondary.forEach { action ->
                        OfficialActionButton(
                            action = action,
                            emphasized = false,
                            onDial1930 = onDial1930,
                            onOpenUrl = onOpenUrl
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("risk-acted-close")
            ) {
                Text("Close")
            }
        }
    )
}

@Composable
fun GuardedCopyDialog(
    onDismiss: () -> Unit,
    onCopyAnyway: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Copy this message?") },
        text = {
            Text(
                "Copying does not make this message safe. Do not paste codes, links, or account details from it into a site or app you opened from the message."
            )
        },
        confirmButton = {
            TextButton(
                onClick = onCopyAnyway,
                modifier = Modifier.testTag("risk-copy-anyway")
            ) {
                Text("Copy anyway")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Not now") }
        }
    )
}

@Composable
fun RiskDecisionDialog(
    kind: RiskWarningPolicy.DecisionKind,
    contribute: Boolean,
    consentAllowsUpload: Boolean,
    onContributeChange: (Boolean) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit
) {
    val title = if (kind == RiskWarningPolicy.DecisionKind.REPORT_SCAM) {
        "Report scam?"
    } else {
        "Mark as legitimate?"
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "This updates the warning on this phone. It does not contact the sender or file a government report."
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Checkbox(
                        checked = contribute,
                        onCheckedChange = onContributeChange,
                        modifier = Modifier.testTag("risk-contribute")
                    )
                    Column {
                        Text("Send a redacted copy")
                        Text(
                            text = if (consentAllowsUpload) {
                                "Only if you check this. Redacted uploads are already on."
                            } else {
                                "Redacted uploads are off, so this still stays on this phone."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onSave,
                modifier = Modifier.testTag("risk-decision-save")
            ) {
                Text("Save on this phone")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Not now") }
        }
    )
}

@Composable
private fun OfficialActionButton(
    action: RiskWarningPolicy.OfficialAction,
    emphasized: Boolean,
    onDial1930: () -> Unit,
    onOpenUrl: (String) -> Unit
) {
    val destination = RiskWarningPolicy.destination(action)
    val onClick = {
        if (action == RiskWarningPolicy.OfficialAction.DIAL_1930) {
            onDial1930()
        } else {
            onOpenUrl(destination)
        }
    }
    val modifier = Modifier
        .fillMaxWidth()
        .heightIn(min = 48.dp)
        .testTag("risk-action-${action.name}")
    if (emphasized) {
        Button(onClick = onClick, modifier = modifier) {
            Text(RiskWarningPolicy.actionLabel(action))
        }
    } else {
        TextButton(onClick = onClick, modifier = modifier) {
            Text(RiskWarningPolicy.actionLabel(action))
        }
    }
}
