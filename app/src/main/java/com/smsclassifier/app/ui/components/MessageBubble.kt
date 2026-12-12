package com.smsclassifier.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Forward
import androidx.compose.material.icons.filled.Report
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smsclassifier.app.AppContainer
import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.util.ClassificationUtils
import com.smsclassifier.app.util.OtpIntentPresentation
import com.smsclassifier.app.util.OtpIntentResolver
import com.smsclassifier.app.util.SenderNameResolver
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MessageBubble(
    message: MessageEntity,
    onCopy: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    onForward: (() -> Unit)? = null,
    onReport: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var showMenu by remember { mutableStateOf(false) }
    val clipboardManager = LocalClipboardManager.current
    val isSent = message.type == 2

    val otpCode = remember(message) {
        ClassificationUtils.extractOtpForCopy(message)
    }
    val reviewFirst = remember(message) {
        !isSent && com.smsclassifier.app.util.ReplyPolicy.requiresConfirmation(message)
    }
    val otpPresentation = otpCode?.let { OtpIntentResolver.resolve(message) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = if (isSent) Arrangement.End else Arrangement.Start
    ) {
        Box {
            Column(
                modifier = Modifier
                    .widthIn(max = 320.dp)
                    .clip(
                        RoundedCornerShape(
                            topStart = 18.dp,
                            topEnd = 18.dp,
                            bottomEnd = if (isSent) 4.dp else 18.dp,
                            bottomStart = if (isSent) 18.dp else 4.dp
                        )
                    )
                    .background(
                        if (isSent) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surfaceVariant
                    )
                    .combinedClickable(
                        onClick = { showMenu = true },
                        onLongClick = { showMenu = true }
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                if (!isSent) {
                    ClassificationUtils.riskBadgeType(message)?.let { badge ->
                        com.smsclassifier.app.ui.badges.ClassificationBadge(type = badge)
                        Spacer(modifier = Modifier.height(4.dp))
                    }
                }
                if (otpCode != null && !isSent) {
                    OtpHighlight(
                        otpCode = otpCode,
                        body = message.body,
                        presentation = otpPresentation ?: OtpIntentResolver.resolve(message),
                        senderName = SenderNameResolver.resolve(message.sender),
                        onTapCopy = {
                            clipboardManager.setText(AnnotatedString(otpCode))
                            AppContainer.telemetry.logOtpCopied("message_bubble")
                            onCopy?.invoke()
                        }
                    )
                } else {
                    Text(
                        text = message.body,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (isSent) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurface
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = formatTimestamp(message.ts),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isSent) MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.75f)
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.End)
                )
            }

            DropdownMenu(
                expanded = showMenu,
                onDismissRequest = { showMenu = false }
            ) {
                if (otpCode != null) {
                    DropdownMenuItem(
                        text = { Text("Copy OTP ($otpCode)") },
                        leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                        onClick = {
                            clipboardManager.setText(AnnotatedString(otpCode))
                            AppContainer.telemetry.logOtpCopied("message_menu")
                            onCopy?.invoke()
                            showMenu = false
                        }
                    )
                }
                if (!reviewFirst) DropdownMenuItem(
                    text = { Text("Copy message") },
                    leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                    onClick = {
                        clipboardManager.setText(AnnotatedString(message.body))
                        onCopy?.invoke()
                        showMenu = false
                    }
                )
                if (onForward != null && !reviewFirst) {
                    DropdownMenuItem(
                        text = { Text("Forward") },
                        leadingIcon = { Icon(Icons.Default.Forward, null) },
                        onClick = { onForward(); showMenu = false }
                    )
                }
                if (onReport != null) {
                    DropdownMenuItem(
                        text = { Text(if (reviewFirst) "Review warning" else "Details and actions") },
                        leadingIcon = { Icon(Icons.Default.Report, null) },
                        onClick = {
                            AppContainer.telemetry.logEvent(
                                "feedback_started",
                                mapOf("surface" to "message_menu")
                            )
                            onReport()
                            showMenu = false
                        }
                    )
                }
                if (onDelete != null) {
                    DropdownMenuItem(
                        text = {
                            Text("Delete", color = MaterialTheme.colorScheme.error)
                        },
                        leadingIcon = {
                            Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error)
                        },
                        onClick = { onDelete(); showMenu = false }
                    )
                }
            }
        }
    }
}

@Composable
private fun OtpHighlight(
    otpCode: String,
    body: String,
    presentation: OtpIntentPresentation,
    senderName: String,
    onTapCopy: () -> Unit
) {
    val talkBackDescription = OtpIntentResolver.talkBackDescription(
        presentation = presentation,
        senderName = senderName,
        code = otpCode
    )
    Column {
        OtpPurposeLabel(presentation = presentation)
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = otpCode,
            fontSize = 38.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            letterSpacing = 4.sp,
            color = MaterialTheme.colorScheme.onSurface
        )
        if (presentation.safetyMessage != null) {
            Spacer(modifier = Modifier.height(6.dp))
            OtpSafetyLine(presentation = presentation)
        }
        Spacer(modifier = Modifier.height(8.dp))
        Button(
            onClick = onTapCopy,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .semantics { contentDescription = talkBackDescription }
        ) {
            Icon(
                Icons.Default.ContentCopy,
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("Copy OTP", style = MaterialTheme.typography.titleMedium)
        }
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f)
        )
    }
}

private fun formatTimestamp(timestamp: Long): String {
    val date = Date(timestamp)
    val now = Date()
    val diff = now.time - date.time

    return when {
        diff < 60_000 -> "Just now"
        diff < 3_600_000 -> "${diff / 60_000}m ago"
        diff < 86_400_000 -> SimpleDateFormat("h:mm a", Locale.getDefault()).format(date)
        else -> SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(date)
    }
}
