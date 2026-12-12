package com.smsclassifier.app.upcoming

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.smsclassifier.app.data.AppDatabase
import com.smsclassifier.app.data.MessageEntity
import com.smsclassifier.app.util.SenderNameResolver
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val LIMITATION =
    "This list only uses SMS already on this phone. It cannot cancel a bank, card, or UPI mandate, and it cannot show a bill that never arrived by text."

@Composable
fun UpcomingScreen(
    database: AppDatabase,
    onOpen: (Long) -> Unit,
    modifier: Modifier = Modifier,
    onFeedback: (MessageEntity, String) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val zone = remember { ZoneId.systemDefault() }
    val since = remember { UpcomingEngine.sinceMillis(System.currentTimeMillis(), zone) }
    val store = remember(context) { UpcomingPreferenceStore.from(context) }
    var prefs by remember { mutableStateOf(store.read()) }
    val source = remember(database, since) { database.messageDao().observeUpcoming(since) }
    val incoming by source.collectAsState(initial = null)
    val today = LocalDate.now(zone)
    val rowState = produceState<List<UpcomingRow>?>(null, incoming, prefs, today) {
        val snapshot = incoming ?: return@produceState
        val selections = prefs
        value = withContext(Dispatchers.Default) { UpcomingEngine.rows(snapshot, selections, today) }
    }
    val rows = rowState.value
    val rowsState = rememberUpdatedState(rows)
    val remindSignature = rows.orEmpty()
        .filter { it.remindOn }
        .joinToString(";") { "${it.uniqueName}=${it.contentToken}" }
    var confirming by remember { mutableStateOf<UpcomingRow?>(null) }
    var editing by remember { mutableStateOf<UpcomingRow?>(null) }
    var reporting by remember { mutableStateOf<UpcomingRow?>(null) }
    var reportedId by remember { mutableStateOf<Long?>(null) }

    fun mutate(block: (UpcomingPrefsSnapshot) -> UpcomingPrefsSnapshot) {
        prefs = store.update(block)
    }

    LaunchedEffect(remindSignature, rows != null) {
        if (rows == null) return@LaunchedEffect
        val currentRows = rowsState.value.orEmpty()
        val names = currentRows.filter { it.remindOn }.map { it.uniqueName }.toSet()
        UpcomingReminderScheduler.apply(
            context,
            UpcomingSchedulePolicy.commands(
                rows = currentRows,
                knownNames = store.read().scheduledNames,
                nowMillis = System.currentTimeMillis(),
                zone = zone
            )
        )
        prefs = store.update { current ->
            if (current.scheduledNames == names) current else current.copy(scheduledNames = names)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        if (notificationsBlocked(context)) {
            Text(
                text = "Notifications are off, so a reminder set here cannot appear until you allow them for this app.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
            )
        }
        prefs.undo?.let { undo ->
            TextButton(
                onClick = { mutate { UpcomingPreferencePolicy.undo(it) } },
                modifier = Modifier
                    .padding(horizontal = 8.dp)
                    .heightIn(min = 48.dp)
            ) {
                Text(undoLabel(undo.action))
            }
        }
        when {
            rows == null -> Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.semantics { contentDescription = "Loading upcoming SMS" }
                )
            }
            rows.isEmpty() -> Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "No upcoming debits or bills found in recent SMS.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            else -> LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 12.dp)
            ) {
                rows.groupBy { it.dueDate }.forEach { (date, group) ->
                    item(key = "date-$date") {
                        Text(
                            text = dateHeading(date, today),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                                .semantics { heading() }
                        )
                    }
                    items(group, key = { "${it.message.id}-${it.uniqueName}" }) { row ->
                        UpcomingRowCard(
                            row = row,
                            reportSent = reportedId == row.message.id,
                            onOpen = { onOpen(row.message.id) },
                            onRemind = { turnOn ->
                                if (turnOn) confirming = row
                                else mutate { UpcomingPreferencePolicy.setRemind(it, row.message.id, false) }
                            },
                            onPaid = { mutate { UpcomingPreferencePolicy.markPaid(it, row.message.id) } },
                            onEdit = { editing = row },
                            onIgnore = {
                                mutate {
                                    UpcomingPreferencePolicy.ignoreMerchant(it, row.message.id, row.merchantKey)
                                }
                            },
                            onReport = { reporting = row }
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text(
            text = LIMITATION,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp)
        )
    }

    confirming?.let { row ->
        AlertDialog(
            onDismissRequest = { confirming = null },
            title = { Text("Remind on this phone?") },
            text = {
                Text(
                    "A private alert for ${row.merchant}, ${row.amountLabel}, on ${editableDate(row.dueDate)}. " +
                        "It does not pay the bill or change a mandate."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        mutate { UpcomingPreferencePolicy.setRemind(it, row.message.id, true) }
                        confirming = null
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Turn on reminder") }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirming = null },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) { Text("Not now") }
            }
        )
    }
    editing?.let { row ->
        EditUpcomingDialog(
            row = row,
            onDismiss = { editing = null },
            onSave = { amount, date ->
                mutate { UpcomingPreferencePolicy.edit(it, row.message.id, amount, date.toEpochDay()) }
                editing = null
            }
        )
    }
    reporting?.let { row ->
        ReportUpcomingDialog(
            onDismiss = { reporting = null },
            onSubmit = { code ->
                onFeedback(row.message, code)
                reportedId = row.message.id
                reporting = null
            }
        )
    }
}

@Composable
private fun UpcomingRowCard(
    row: UpcomingRow,
    reportSent: Boolean,
    onOpen: () -> Unit,
    onRemind: (Boolean) -> Unit,
    onPaid: () -> Unit,
    onEdit: () -> Unit,
    onIgnore: () -> Unit,
    onReport: () -> Unit
) {
    val sender = SenderNameResolver.resolve(row.message.sender)
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.Button, onClickLabel = "Open source SMS", onClick = onOpen)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = row.merchant,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = row.amountLabel,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = "${kindLabel(row.kind)} · SMS from $sender",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Remind me",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = row.remindOn,
                    onCheckedChange = onRemind,
                    enabled = row.canRemind,
                    modifier = Modifier.semantics {
                        contentDescription = "Remind me about ${row.merchant}"
                    }
                )
            }
            if (!row.canRemind) {
                Text(
                    text = "Reminder stays off until this SMS is checked.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            Row(modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onPaid, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Already paid")
                }
                TextButton(onClick = onEdit, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Wrong amount or date")
                }
            }
            Row(modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onIgnore, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Not recurring")
                }
                TextButton(onClick = onReport, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Report a problem")
                }
            }
            if (reportSent) {
                Text(
                    text = "Report saved.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun EditUpcomingDialog(
    row: UpcomingRow,
    onDismiss: () -> Unit,
    onSave: (Long, LocalDate) -> Unit
) {
    var amountText by remember(row.message.id) { mutableStateOf(plainInr(row.amountPaise)) }
    var dateText by remember(row.message.id) { mutableStateOf(editableDate(row.dueDate)) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Correct amount or date") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "This changes the reminder on this phone only.",
                    style = MaterialTheme.typography.bodyMedium
                )
                OutlinedTextField(
                    value = amountText,
                    onValueChange = { amountText = it.take(16) },
                    label = { Text("Amount in INR") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = dateText,
                    onValueChange = { dateText = it.take(32) },
                    label = { Text("Date") },
                    placeholder = { Text("15 Dec 2026") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                error?.let {
                    Text(text = it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val amount = UpcomingNoticeParser.parseEditableAmount(amountText)
                    val date = UpcomingNoticeParser.parseEditableDate(dateText)
                    if (amount == null || date == null) {
                        error = "Use an INR amount such as 499.00 and a full date such as 15 Dec 2026."
                    } else {
                        onSave(amount, date)
                    }
                },
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    )
}

@Composable
private fun ReportUpcomingDialog(
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit
) {
    var selected by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Report a problem") },
        text = {
            Column {
                Text(
                    "Saved on this phone. Only if feedback sharing is on, a redacted copy goes to SMS Classifier. Your biller is never contacted.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                UpcomingFeedback.reportCodes.forEach { (code, label) ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { selected = code }
                    ) {
                        RadioButton(selected = selected == code, onClick = { selected = code })
                        Text(text = label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { selected?.let(onSubmit) },
                enabled = selected != null,
                modifier = Modifier.heightIn(min = 48.dp)
            ) { Text("Save report") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") }
        }
    )
}

private fun notificationsBlocked(context: android.content.Context): Boolean {
    val manager = androidx.core.app.NotificationManagerCompat.from(context)
    if (!manager.areNotificationsEnabled()) return true
    return Build.VERSION.SDK_INT >= 33 &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
}

private fun dateHeading(date: LocalDate, today: LocalDate): String {
    val full = date.format(DateTimeFormatter.ofPattern("EEE, d MMM yyyy", Locale.getDefault()))
    return when (date) {
        today -> "Today · $full"
        today.plusDays(1) -> "Tomorrow · $full"
        else -> full
    }
}

private fun kindLabel(kind: UpcomingKind): String {
    return when (kind) {
        UpcomingKind.PRE_DEBIT -> "Pre-debit"
        UpcomingKind.BILL_DUE -> "Bill due"
    }
}

private fun undoLabel(action: String): String {
    return when (action) {
        ACTION_PAID -> "Undo already paid"
        ACTION_IGNORE -> "Undo ignore"
        ACTION_EDIT -> "Undo amount and date"
        ACTION_REMIND_ON, ACTION_REMIND_OFF -> "Undo reminder"
        else -> "Undo"
    }
}
