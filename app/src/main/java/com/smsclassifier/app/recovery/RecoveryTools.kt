package com.smsclassifier.app.recovery

import android.content.Context
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.smsclassifier.app.data.AppDatabase
import java.io.File
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val BROWSE_CAP = 300
private val stamp: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/**
 * Settings block for an opt-in encrypted SMS file and a private read-only archive.
 * Call this inside the settings list. It never writes the system SMS provider.
 */
@Composable
fun RecoveryTools(database: AppDatabase) {
    val context = LocalContext.current
    val contextState = rememberUpdatedState(context)
    val databaseState = rememberUpdatedState(database)
    val archive = remember(context.applicationContext) {
        RecoveryArchive(File(context.applicationContext.noBackupFilesDir, "sms-recovery"))
    }
    val pendingSave = remember { PendingSave() }
    val pendingRestore = remember { PendingRestoreHold() }
    val scope = rememberCoroutineScope()
    var samePhone by remember { mutableStateOf(true) }
    var password by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var fromText by remember { mutableStateOf("") }
    var toText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var statusError by remember { mutableStateOf(false) }
    var revision by remember { mutableStateOf(0) }
    var askRestore by remember { mutableStateOf(false) }
    var askRollback by remember { mutableStateOf(false) }
    var browsing by remember { mutableStateOf<List<RecoveryRecord>?>(null) }
    val passwordState = rememberUpdatedState(password)
    val samePhoneState = rememberUpdatedState(samePhone)
    val canRollBack = remember(revision) { archive.hasRollback() }

    fun show(message: String, error: Boolean) {
        status = message
        statusError = error
    }

    fun dismissRestore() {
        askRestore = false
        pendingRestore.clear()
    }

    DisposableEffect(pendingSave, pendingRestore) {
        onDispose {
            pendingSave.clear()
            pendingRestore.clear()
        }
    }

    val createDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val pkg = pendingSave.take()
        if (uri == null || pkg == null) {
            pkg?.ciphertext?.fill(0)
            busy = false
            if (uri == null) {
                show("Save cancelled. No file was written.", error = false)
            } else {
                show(RecoveryFailure.IoFailure.userMessage(), error = true)
            }
        } else {
            val bytes = pkg.ciphertext
            val ctx = contextState.value
            busy = true
            scope.launch {
                val wrote = try {
                    withContext(Dispatchers.IO) { writeSaf(ctx, uri, bytes) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    RecoveryOutcome.Err(RecoveryFailure.IoFailure)
                } finally {
                    bytes.fill(0)
                    busy = false
                }
                when (wrote) {
                    is RecoveryOutcome.Ok -> {
                        password = ""
                        confirmPassword = ""
                        show(
                            "Sealed ${pkg.included} messages into the file you chose." +
                                skipText(pkg.skipped, pkg.omittedByCap),
                            error = false
                        )
                    }
                    is RecoveryOutcome.Err -> show(wrote.failure.userMessage(), error = true)
                }
            }
        }
    }

    val openDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) {
            busy = false
            show("No file selected.", error = false)
        } else {
            val ctx = contextState.value
            val pass = passwordState.value.toCharArray()
            val phone = samePhoneState.value
            busy = true
            scope.launch {
                val step = try {
                    withContext(Dispatchers.IO) { loadPreview(ctx, archive, uri, pass, phone) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    PreviewStep.Failed(RecoveryFailure.IoFailure)
                } finally {
                    pass.fill('\u0000')
                    busy = false
                }
                when (step) {
                    is PreviewStep.Failed -> show(step.failure.userMessage(), error = true)
                    is PreviewStep.AlreadyThere -> show(
                        "Nothing new to add (${step.summary.skippedDuplicates} duplicates). The archive was left unchanged.",
                        error = false
                    )
                    is PreviewStep.Ready -> {
                        pendingRestore.store(step.ciphertext, step.summary)
                        askRestore = true
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Local encrypted archive",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp))
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            RecoveryEngine.limitations().forEach { line ->
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Same phone only", style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = "On: this file also checks this device. Off: the passphrase alone opens it. Restore still stays inside this app.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = samePhone,
                onCheckedChange = {
                    samePhone = it
                    dismissRestore()
                },
                enabled = !busy
            )
        }
        OutlinedTextField(
            value = password,
            onValueChange = {
                password = it
                dismissRestore()
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Passphrase") },
            singleLine = true,
            enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
        )
        OutlinedTextField(
            value = confirmPassword,
            onValueChange = { confirmPassword = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Confirm passphrase for a new backup") },
            singleLine = true,
            enabled = !busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password)
        )
        OutlinedTextField(
            value = fromText,
            onValueChange = { fromText = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("From date") },
            placeholder = { Text("2024-01-31") },
            singleLine = true,
            enabled = !busy
        )
        OutlinedTextField(
            value = toText,
            onValueChange = { toText = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("To date") },
            placeholder = { Text("2024-12-31") },
            singleLine = true,
            enabled = !busy
        )
        Text(
            text = "Dates are optional. Leave both blank to include every plain SMS already stored in this app.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(
            onClick = {
                if (busy) return@Button
                val fromBound = RecoveryEngine.parseDate(fromText, endOfDay = false)
                val toBound = RecoveryEngine.parseDate(toText, endOfDay = true)
                if (fromBound is DateBound.Invalid || toBound is DateBound.Invalid) {
                    show(RecoveryFailure.InvalidRange.userMessage(), error = true)
                    return@Button
                }
                val policy = RecoveryPolicy.STANDARD
                if (password.length !in policy.minPasswordChars..policy.maxPasswordChars) {
                    show(RecoveryFailure.WeakPassword.userMessage(), error = true)
                    return@Button
                }
                if (password != confirmPassword) {
                    show("The passphrases do not match.", error = true)
                    return@Button
                }
                val device = deviceIdOf(context)
                if (samePhone && device.trim().isEmpty()) {
                    show(RecoveryFailure.MissingDevice.userMessage(), error = true)
                    return@Button
                }
                val fromTs = (fromBound as? DateBound.At)?.epochMs
                val toTs = (toBound as? DateBound.At)?.epochMs
                val pass = password.toCharArray()
                val phone = samePhone
                val db = databaseState.value
                busy = true
                scope.launch {
                    val outcome = try {
                        buildSealed(db, pass, fromTs, toTs, phone, device)
                    } catch (cancelled: CancellationException) {
                        busy = false
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    } finally {
                        pass.fill('\u0000')
                    }
                    if (outcome == null) {
                        busy = false
                        show("Could not read messages already stored in this app.", error = true)
                    } else {
                        when (outcome) {
                            is RecoveryOutcome.Ok -> {
                                pendingSave.store(outcome.value)
                                try {
                                    createDoc.launch("sms-local-archive.smsr")
                                } catch (cancelled: CancellationException) {
                                    pendingSave.clear()
                                    busy = false
                                    throw cancelled
                                } catch (_: Exception) {
                                    pendingSave.clear()
                                    busy = false
                                    show(RecoveryFailure.IoFailure.userMessage(), error = true)
                                }
                            }
                            is RecoveryOutcome.Err -> {
                                busy = false
                                show(outcome.failure.userMessage(), error = true)
                            }
                        }
                    }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Save encrypted backup") }
        Button(
            onClick = {
                if (busy) return@Button
                val policy = RecoveryPolicy.STANDARD
                if (password.length !in policy.minPasswordChars..policy.maxPasswordChars) {
                    show(RecoveryFailure.WeakPassword.userMessage(), error = true)
                    return@Button
                }
                busy = true
                try {
                    openDoc.launch(arrayOf("*/*"))
                } catch (cancelled: CancellationException) {
                    busy = false
                    throw cancelled
                } catch (_: Exception) {
                    busy = false
                    show(RecoveryFailure.IoFailure.userMessage(), error = true)
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Preview a backup file") }
        Button(
            onClick = {
                if (busy) return@Button
                val policy = RecoveryPolicy.STANDARD
                if (password.length !in policy.minPasswordChars..policy.maxPasswordChars) {
                    show(RecoveryFailure.WeakPassword.userMessage(), error = true)
                    return@Button
                }
                val pass = password.toCharArray()
                val phone = samePhone
                val ctx = context
                busy = true
                scope.launch {
                    val outcome = try {
                        withContext(Dispatchers.IO) {
                            RecoveryEngine.browse(archive, pass, phone, deviceIdOf(ctx))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        RecoveryOutcome.Err(RecoveryFailure.IoFailure)
                    } finally {
                        pass.fill('\u0000')
                        busy = false
                    }
                    when (outcome) {
                        is RecoveryOutcome.Ok -> browsing = outcome.value
                        is RecoveryOutcome.Err -> show(outcome.failure.userMessage(), error = true)
                    }
                }
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Browse local archive") }
        Button(
            onClick = {
                if (!busy && canRollBack) askRollback = true
            },
            enabled = !busy && canRollBack,
            modifier = Modifier.fillMaxWidth()
        ) { Text("Roll back previous archive") }
        if (status.isNotEmpty()) {
            Text(
                text = status,
                style = MaterialTheme.typography.bodyMedium,
                color = if (statusError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
    }

    val restoreSummary = pendingRestore.summary
    if (askRestore && restoreSummary != null) {
        AlertDialog(
            onDismissRequest = { if (!busy) dismissRestore() },
            title = { Text("Restore into local archive?") },
            text = {
                Text(
                    "This keeps ${restoreSummary.stored} messages in a private read-only archive on this phone " +
                        "(${restoreSummary.added} new, ${restoreSummary.skippedDuplicates} duplicates skipped)." +
                        dateSpan(restoreSummary) +
                        " It will not add them to the inbox, send them, or raise notifications."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && restoreSummary.added > 0,
                    onClick = {
                        if (busy) return@TextButton
                        val bytes = pendingRestore.ciphertext ?: return@TextButton
                        val pass = password.toCharArray()
                        val phone = samePhone
                        val ctx = context
                        busy = true
                        scope.launch {
                            val outcome = try {
                                withContext(Dispatchers.IO) {
                                    RecoveryEngine.commit(
                                        archive = archive,
                                        confirmed = true,
                                        incoming = bytes,
                                        password = pass,
                                        samePhone = phone,
                                        deviceId = deviceIdOf(ctx)
                                    )
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                RecoveryOutcome.Err(RecoveryFailure.IoFailure)
                            } finally {
                                pass.fill('\u0000')
                                busy = false
                            }
                            when (outcome) {
                                is RecoveryOutcome.Ok -> {
                                    val note = if (outcome.value.wrote) {
                                        "Local archive now holds ${outcome.value.stored} messages. Nothing was added to the inbox."
                                    } else {
                                        "Those messages are already in the local archive. Nothing was written."
                                    }
                                    dismissRestore()
                                    password = ""
                                    confirmPassword = ""
                                    revision += 1
                                    show(note, error = false)
                                }
                                is RecoveryOutcome.Err -> show(outcome.failure.userMessage(), error = true)
                            }
                        }
                    }
                ) { Text("Restore archive") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { dismissRestore() }) { Text("Cancel") }
            }
        )
    }

    if (askRollback) {
        AlertDialog(
            onDismissRequest = { if (!busy) askRollback = false },
            title = { Text("Bring back the previous archive?") },
            text = {
                Text(
                    "This returns the private archive to the previous restore. " +
                        "It does not change the phone inbox, notifications, or outgoing texts."
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (busy) return@TextButton
                        busy = true
                        scope.launch {
                            val outcome = try {
                                withContext(Dispatchers.IO) {
                                    RecoveryEngine.rollback(archive, confirmed = true)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                RecoveryOutcome.Err(RecoveryFailure.IoFailure)
                            } finally {
                                busy = false
                            }
                            askRollback = false
                            when (outcome) {
                                is RecoveryOutcome.Ok -> {
                                    revision += 1
                                    show("Previous archive restored. The inbox was not changed.", error = false)
                                }
                                is RecoveryOutcome.Err -> show(outcome.failure.userMessage(), error = true)
                            }
                        }
                    }
                ) { Text("Roll back") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { askRollback = false }) { Text("Cancel") }
            }
        )
    }

    val openArchive = browsing
    if (openArchive != null) {
        AlertDialog(
            onDismissRequest = { browsing = null },
            title = { Text("Read-only archive") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Read-only. These messages stay in this app. They were not added to the inbox and will not be sent.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val shown = openArchive.take(BROWSE_CAP)
                    if (openArchive.size > shown.size) {
                        Text(
                            text = "Showing the newest ${shown.size} of ${openArchive.size}.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    shown.forEach { record ->
                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                            Text(record.sender, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "${directionLabel(record.type)} · ${formatTs(record.ts)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(record.body, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { browsing = null }) { Text("Close") }
            }
        )
    }
}

private class PendingSave {
    var ciphertext: ByteArray? = null
    var included: Int = 0
    var omittedByCap: Int = 0
    var skipped: Map<SkipReason, Int> = emptyMap()

    fun store(pkg: BackupPackage) {
        ciphertext?.fill(0)
        ciphertext = pkg.ciphertext
        included = pkg.included
        omittedByCap = pkg.omittedByCap
        skipped = pkg.skipped
    }

    fun take(): BackupPackage? {
        val bytes = ciphertext ?: return null
        ciphertext = null
        return BackupPackage(bytes, included, skipped, omittedByCap)
    }

    fun clear() {
        ciphertext?.fill(0)
        ciphertext = null
    }
}

private class PendingRestoreHold {
    var ciphertext: ByteArray? = null
    var summary: RestoreSummary? = null

    fun store(bytes: ByteArray, value: RestoreSummary) {
        ciphertext?.fill(0)
        ciphertext = bytes
        summary = value
    }

    fun clear() {
        ciphertext?.fill(0)
        ciphertext = null
        summary = null
    }
}

private sealed interface PreviewStep {
    class Ready(val summary: RestoreSummary, val ciphertext: ByteArray) : PreviewStep
    class AlreadyThere(val summary: RestoreSummary) : PreviewStep
    class Failed(val failure: RecoveryFailure) : PreviewStep
}

private suspend fun buildSealed(
    database: AppDatabase,
    password: CharArray,
    fromTs: Long?,
    toTs: Long?,
    samePhone: Boolean,
    deviceId: String
): RecoveryOutcome<BackupPackage> = withContext(Dispatchers.IO) {
    val messages = database.messageDao().getAllMessages()
    RecoveryEngine.buildBackup(messages, password, fromTs, toTs, samePhone, deviceId)
}

private fun loadPreview(
    context: Context,
    archive: RecoveryArchive,
    uri: Uri,
    password: CharArray,
    samePhone: Boolean
): PreviewStep {
    val bytes = when (val read = readSaf(context, uri)) {
        is RecoveryOutcome.Ok -> read.value
        is RecoveryOutcome.Err -> return PreviewStep.Failed(read.failure)
    }
    var handOff = false
    var existing: ByteArray? = null
    try {
        existing = when (val current = archive.readCurrent()) {
            ArchiveRead.Missing -> null
            is ArchiveRead.Ciphertext -> current.bytes
            ArchiveRead.Invalid -> return PreviewStep.Failed(RecoveryFailure.ExistingLocked)
            ArchiveRead.TooLarge -> return PreviewStep.Failed(RecoveryFailure.TooLarge)
        }
        return when (
            val preview = RecoveryEngine.preview(bytes, existing, password, samePhone, deviceIdOf(context))
        ) {
            is RecoveryOutcome.Err -> PreviewStep.Failed(preview.failure)
            is RecoveryOutcome.Ok -> {
                if (preview.value.added <= 0) {
                    PreviewStep.AlreadyThere(preview.value)
                } else {
                    handOff = true
                    PreviewStep.Ready(preview.value, bytes)
                }
            }
        }
    } finally {
        existing?.fill(0)
        if (!handOff) bytes.fill(0)
    }
}

private fun readSaf(context: Context, uri: Uri): RecoveryOutcome<ByteArray> {
    return try {
        val stream = context.contentResolver.openInputStream(uri)
            ?: return RecoveryOutcome.Err(RecoveryFailure.IoFailure)
        stream.use { RecoveryEngine.readBounded(it) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        RecoveryOutcome.Err(RecoveryFailure.IoFailure)
    }
}

private fun writeSaf(context: Context, uri: Uri, bytes: ByteArray): RecoveryOutcome<Unit> {
    return try {
        val stream = context.contentResolver.openOutputStream(uri, "wt")
            ?: return RecoveryOutcome.Err(RecoveryFailure.IoFailure)
        stream.use {
            it.write(bytes)
            it.flush()
        }
        RecoveryOutcome.Ok(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        RecoveryOutcome.Err(RecoveryFailure.IoFailure)
    }
}

private fun deviceIdOf(context: Context): String {
    return Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID).orEmpty()
}

private fun skipText(skipped: Map<SkipReason, Int>, omitted: Int): String {
    val parts = skipped.entries.filter { it.value > 0 }.map { "${it.key.userLabel()}: ${it.value}" }
    val all = if (omitted > 0) parts + listOf("over the size limit: $omitted") else parts
    if (all.isEmpty()) return ""
    return " Left out ${all.joinToString(", ")}."
}

private fun dateSpan(summary: RestoreSummary): String {
    val start = summary.earliestTs ?: return ""
    val end = summary.latestTs ?: return ""
    return " Dates ${formatTs(start)} to ${formatTs(end)}."
}

private fun formatTs(ts: Long): String {
    return try {
        Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).format(stamp)
    } catch (_: DateTimeException) {
        ts.toString()
    }
}

private fun directionLabel(type: Int): String {
    return if (type == 2) "Sent, kept as history" else "Received"
}
