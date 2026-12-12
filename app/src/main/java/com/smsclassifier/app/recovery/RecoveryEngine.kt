package com.smsclassifier.app.recovery

import com.smsclassifier.app.data.MessageEntity
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.time.DateTimeException
import java.time.LocalDate
import java.time.ZoneId
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Passphrase-sealed backup of SMS already stored in this app.
 * Restore writes only an app-private archive. It does not touch the Android
 * SMS provider, the inbox, notifications, or the send path.
 */
sealed interface RecoveryFailure {
    data object WeakPassword : RecoveryFailure
    data object MissingDevice : RecoveryFailure
    data object InvalidRange : RecoveryFailure
    data object EmptySelection : RecoveryFailure
    data object TooLarge : RecoveryFailure
    data object BadFormat : RecoveryFailure
    data object UnsupportedVersion : RecoveryFailure
    data object SwitchMismatch : RecoveryFailure
    data object AuthenticationFailed : RecoveryFailure
    data object ExistingLocked : RecoveryFailure
    data object NotConfirmed : RecoveryFailure
    data object NothingToRollBack : RecoveryFailure
    data object NoArchive : RecoveryFailure
    data object IoFailure : RecoveryFailure
}

fun RecoveryFailure.userMessage(): String = when (this) {
    RecoveryFailure.WeakPassword ->
        "Use a passphrase between ${RecoveryPolicy.STANDARD.minPasswordChars} and " +
            "${RecoveryPolicy.STANDARD.maxPasswordChars} characters."
    RecoveryFailure.MissingDevice ->
        "This phone could not provide a device id, so a same-phone file cannot be created. " +
            "You can turn same-phone off and try again."
    RecoveryFailure.InvalidRange ->
        "Use dates like 2024-01-31, with the start on or before the end."
    RecoveryFailure.EmptySelection ->
        "No plain SMS can be archived from that selection."
    RecoveryFailure.TooLarge ->
        "That is larger than the archive allows, so nothing was changed."
    RecoveryFailure.BadFormat ->
        "That file is not a recognized encrypted archive."
    RecoveryFailure.UnsupportedVersion ->
        "This file was created by a different archive version."
    RecoveryFailure.SwitchMismatch ->
        "The same-phone switch does not match this file."
    RecoveryFailure.AuthenticationFailed ->
        "Could not open this file. Check the passphrase and the same-phone switch. " +
            "A changed file will not open."
    RecoveryFailure.ExistingLocked ->
        "The archive already on this phone did not open with this passphrase and switch, " +
            "so it was left unchanged."
    RecoveryFailure.NotConfirmed ->
        "Nothing was changed. Confirmation is required."
    RecoveryFailure.NothingToRollBack ->
        "There is no earlier archive to bring back."
    RecoveryFailure.NoArchive ->
        "There is no local archive on this phone yet."
    RecoveryFailure.IoFailure ->
        "Could not read or write that file. Nothing was uploaded."
}

sealed class RecoveryOutcome<out T> {
    class Ok<T>(val value: T) : RecoveryOutcome<T>()
    class Err(val failure: RecoveryFailure) : RecoveryOutcome<Nothing>()
}

data class RecoveryPolicy(
    val maxMessages: Int = 2_000,
    val maxBodyChars: Int = 2_000,
    val maxSenderChars: Int = 64,
    val maxPlaintextBytes: Int = 1_500_000,
    val maxFileBytes: Int = 1_565_536,
    val minPasswordChars: Int = 8,
    val maxPasswordChars: Int = 128
) {
    init {
        require(maxMessages in 1..10_000)
        require(maxBodyChars in 1..4_000)
        require(maxSenderChars in 1..128)
        require(maxPlaintextBytes >= 32)
        require(maxFileBytes >= 64)
        require(minPasswordChars >= 8)
        require(maxPasswordChars >= minPasswordChars)
    }

    companion object {
        const val ITERATIONS = 100_000
        val STANDARD = RecoveryPolicy()
    }
}

data class RecoveryRecord(
    val sender: String,
    val body: String,
    val ts: Long,
    val threadId: Long,
    val type: Int,
    val read: Boolean
) {
    override fun toString(): String = "RecoveryRecord(type=$type, ts=$ts, chars=${body.length})"
}

enum class SkipReason {
    OUT_OF_RANGE,
    DRAFT,
    OUTBOX,
    FAILED_OR_QUEUED,
    UNSUPPORTED_TYPE,
    MMS,
    RCS,
    EMPTY,
    OVERSIZED,
    DUPLICATE
}

fun SkipReason.userLabel(): String = when (this) {
    SkipReason.OUT_OF_RANGE -> "outside the date range"
    SkipReason.DRAFT -> "drafts"
    SkipReason.OUTBOX -> "unsent"
    SkipReason.FAILED_OR_QUEUED -> "failed or queued"
    SkipReason.UNSUPPORTED_TYPE -> "unsupported types"
    SkipReason.MMS -> "MMS"
    SkipReason.RCS -> "RCS"
    SkipReason.EMPTY -> "empty"
    SkipReason.OVERSIZED -> "too long"
    SkipReason.DUPLICATE -> "duplicates"
}

class Selection(
    val records: List<RecoveryRecord>,
    val skipped: Map<SkipReason, Int>,
    val omittedByCap: Int
)

class BackupPackage(
    val ciphertext: ByteArray,
    val included: Int,
    val skipped: Map<SkipReason, Int>,
    val omittedByCap: Int
)

data class RestoreSummary(
    val incoming: Int,
    val added: Int,
    val skippedDuplicates: Int,
    val stored: Int,
    val earliestTs: Long?,
    val latestTs: Long?,
    val samePhone: Boolean
)

data class CommitResult(
    val stored: Int,
    val added: Int,
    val skippedDuplicates: Int,
    val wrote: Boolean
)

sealed interface DateBound {
    data object Unset : DateBound
    data class At(val epochMs: Long) : DateBound
    data object Invalid : DateBound
}

sealed interface ArchiveRead {
    data object Missing : ArchiveRead
    data object Invalid : ArchiveRead
    data object TooLarge : ArchiveRead
    class Ciphertext(val bytes: ByteArray) : ArchiveRead
}

internal enum class ArchivePut { STORED, REJECTED, IO }

internal object RecoveryFormat {
    const val HEADER_LEN = 38
    const val TAG_LEN = 16
    const val VERSION: Byte = 1
    val MAGIC = byteArrayOf('S'.code.toByte(), 'M'.code.toByte(), 'S'.code.toByte(), 'R'.code.toByte())
    val PAYLOAD_MAGIC = byteArrayOf('R'.code.toByte(), 'P'.code.toByte(), 'L'.code.toByte(), '1'.code.toByte())

    fun iterationsAt(bytes: ByteArray): Int? {
        if (bytes.size < 10) return null
        return ((bytes[6].toInt() and 0xFF) shl 24) or
            ((bytes[7].toInt() and 0xFF) shl 16) or
            ((bytes[8].toInt() and 0xFF) shl 8) or
            (bytes[9].toInt() and 0xFF)
    }
}

private const val SMS_INBOX = 1
private const val SMS_SENT = 2
private const val SMS_DRAFT = 3
private const val SMS_OUTBOX = 4
private const val SMS_FAILED = 5
private const val SMS_QUEUED = 6

private val RCS_MARKERS = listOf(
    "application/vnd.3gpp.rcs",
    "application/vnd.google.rcs",
    "message/imdn"
)
private val MMS_MARKERS = listOf(
    "application/vnd.wap.mms",
    "application/smil"
)

object RecoveryEngine {
    fun limitations(policy: RecoveryPolicy = RecoveryPolicy.STANDARD): List<String> = listOf(
        "Opt-in and local. The file is written only where you choose and is not uploaded.",
        "The passphrase is not saved. A short one is easier to guess, and a changed file will not open.",
        "Same-phone files also check this device. Turn that off only if the passphrase alone should open the file.",
        "The seal is AES-GCM. Drafts, unsent texts, MMS, and RCS are skipped. " +
            "At most ${policy.maxMessages} plain SMS messages, with a size cap.",
        "An optional date range limits which messages are included. This uses SMS already stored in this app.",
        "After you confirm, restore writes a private read-only archive in this app. " +
            "It does not change the phone inbox, notifications, or outgoing texts.",
        "Duplicates already in that archive are skipped. Rollback brings back the previous archive only and does not change the inbox.",
        "The on-phone archive is kept in app storage that Android backup does not include."
    )

    fun parseDate(text: String, endOfDay: Boolean, zone: ZoneId = ZoneId.systemDefault()): DateBound {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return DateBound.Unset
        return try {
            val date = LocalDate.parse(trimmed)
            val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
            if (!endOfDay) {
                DateBound.At(start)
            } else {
                DateBound.At(date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1)
            }
        } catch (_: DateTimeException) {
            DateBound.Invalid
        }
    }

    fun readBounded(
        input: InputStream,
        maxBytes: Int = RecoveryPolicy.STANDARD.maxFileBytes
    ): RecoveryOutcome<ByteArray> {
        if (maxBytes <= 0) return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n == 0) continue
            if (total.toLong() + n > maxBytes) return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
            out.write(buf, 0, n)
            total += n
        }
        return RecoveryOutcome.Ok(out.toByteArray())
    }

    fun buildBackup(
        messages: List<MessageEntity>,
        password: CharArray,
        fromTs: Long?,
        toTs: Long?,
        samePhone: Boolean,
        deviceId: String,
        policy: RecoveryPolicy = RecoveryPolicy.STANDARD
    ): RecoveryOutcome<BackupPackage> {
        if (password.size !in policy.minPasswordChars..policy.maxPasswordChars) {
            return RecoveryOutcome.Err(RecoveryFailure.WeakPassword)
        }
        when (val device = normalizeDevice(samePhone, deviceId)) {
            is RecoveryOutcome.Err -> return device
            is RecoveryOutcome.Ok -> Unit
        }
        if (fromTs != null && toTs != null && fromTs > toTs) {
            return RecoveryOutcome.Err(RecoveryFailure.InvalidRange)
        }
        val selection = select(messages, fromTs, toTs, policy)
        if (selection.records.isEmpty()) {
            return if (selection.omittedByCap > 0) {
                RecoveryOutcome.Err(RecoveryFailure.TooLarge)
            } else {
                RecoveryOutcome.Err(RecoveryFailure.EmptySelection)
            }
        }
        val encoded = when (val encodedOutcome = encode(selection.records, policy)) {
            is RecoveryOutcome.Ok -> encodedOutcome.value
            is RecoveryOutcome.Err -> return encodedOutcome
        }
        try {
            return when (val sealed = encrypt(encoded, password, samePhone, deviceId, policy)) {
                is RecoveryOutcome.Ok -> RecoveryOutcome.Ok(
                    BackupPackage(
                        ciphertext = sealed.value,
                        included = selection.records.size,
                        skipped = selection.skipped,
                        omittedByCap = selection.omittedByCap
                    )
                )
                is RecoveryOutcome.Err -> sealed
            }
        } finally {
            encoded.fill(0)
        }
    }

    fun preview(
        incoming: ByteArray,
        existing: ByteArray?,
        password: CharArray,
        samePhone: Boolean,
        deviceId: String,
        policy: RecoveryPolicy = RecoveryPolicy.STANDARD
    ): RecoveryOutcome<RestoreSummary> {
        val incomingRecords = when (val opened = decrypt(incoming, password, samePhone, deviceId, policy)) {
            is RecoveryOutcome.Ok -> opened.value
            is RecoveryOutcome.Err -> return opened
        }
        if (incomingRecords.isEmpty()) return RecoveryOutcome.Err(RecoveryFailure.EmptySelection)
        val existingRecords = when (val loaded = loadExisting(existing, password, samePhone, deviceId, policy)) {
            is RecoveryOutcome.Ok -> loaded.value
            is RecoveryOutcome.Err -> return loaded
        }
        val plan = when (val merged = planMerge(existingRecords, incomingRecords, policy)) {
            is RecoveryOutcome.Ok -> merged.value
            is RecoveryOutcome.Err -> return merged
        }
        val (earliest, latest) = span(incomingRecords)
        return RecoveryOutcome.Ok(
            RestoreSummary(
                incoming = incomingRecords.size,
                added = plan.added,
                skippedDuplicates = plan.skippedDuplicates,
                stored = plan.records.size,
                earliestTs = earliest,
                latestTs = latest,
                samePhone = samePhone
            )
        )
    }

    fun commit(
        archive: RecoveryArchive,
        confirmed: Boolean,
        incoming: ByteArray,
        password: CharArray,
        samePhone: Boolean,
        deviceId: String,
        policy: RecoveryPolicy = RecoveryPolicy.STANDARD
    ): RecoveryOutcome<CommitResult> {
        if (!confirmed) return RecoveryOutcome.Err(RecoveryFailure.NotConfirmed)
        val incomingRecords = when (val opened = decrypt(incoming, password, samePhone, deviceId, policy)) {
            is RecoveryOutcome.Ok -> opened.value
            is RecoveryOutcome.Err -> return opened
        }
        if (incomingRecords.isEmpty()) return RecoveryOutcome.Err(RecoveryFailure.EmptySelection)
        val existingRecords = when (val read = archive.readCurrent()) {
            ArchiveRead.Missing -> emptyList()
            is ArchiveRead.Ciphertext -> when (
                val opened = decrypt(read.bytes, password, samePhone, deviceId, policy)
            ) {
                is RecoveryOutcome.Ok -> opened.value
                is RecoveryOutcome.Err -> return RecoveryOutcome.Err(RecoveryFailure.ExistingLocked)
            }
            ArchiveRead.Invalid -> return RecoveryOutcome.Err(RecoveryFailure.ExistingLocked)
            ArchiveRead.TooLarge -> return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
        }
        val plan = when (val merged = planMerge(existingRecords, incomingRecords, policy)) {
            is RecoveryOutcome.Ok -> merged.value
            is RecoveryOutcome.Err -> return merged
        }
        if (plan.added == 0) {
            return RecoveryOutcome.Ok(
                CommitResult(
                    stored = existingRecords.size,
                    added = 0,
                    skippedDuplicates = plan.skippedDuplicates,
                    wrote = false
                )
            )
        }
        val resealed: RecoveryOutcome<ByteArray>? =
            if (existingRecords.isEmpty() && plan.skippedDuplicates == 0) {
                null
            } else {
                seal(plan.records, password, samePhone, deviceId, policy)
            }
        val toWrite = when (resealed) {
            null -> incoming
            is RecoveryOutcome.Err -> return resealed
            is RecoveryOutcome.Ok -> resealed.value
        }
        try {
            return when (archive.writeCiphertext(toWrite)) {
                ArchivePut.STORED -> RecoveryOutcome.Ok(
                    CommitResult(
                        stored = plan.records.size,
                        added = plan.added,
                        skippedDuplicates = plan.skippedDuplicates,
                        wrote = true
                    )
                )
                ArchivePut.REJECTED -> RecoveryOutcome.Err(RecoveryFailure.BadFormat)
                ArchivePut.IO -> RecoveryOutcome.Err(RecoveryFailure.IoFailure)
            }
        } finally {
            if (resealed is RecoveryOutcome.Ok) resealed.value.fill(0)
        }
    }

    fun browse(
        archive: RecoveryArchive,
        password: CharArray,
        samePhone: Boolean,
        deviceId: String,
        policy: RecoveryPolicy = RecoveryPolicy.STANDARD
    ): RecoveryOutcome<List<RecoveryRecord>> {
        val bytes = when (val read = archive.readCurrent()) {
            ArchiveRead.Missing -> return RecoveryOutcome.Err(RecoveryFailure.NoArchive)
            ArchiveRead.Invalid -> return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            ArchiveRead.TooLarge -> return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
            is ArchiveRead.Ciphertext -> read.bytes
        }
        return when (val opened = decrypt(bytes, password, samePhone, deviceId, policy)) {
            is RecoveryOutcome.Err -> opened
            is RecoveryOutcome.Ok -> RecoveryOutcome.Ok(
                opened.value.sortedWith(
                    compareByDescending<RecoveryRecord> { it.ts }.thenBy { it.sender }
                )
            )
        }
    }

    fun rollback(archive: RecoveryArchive, confirmed: Boolean): RecoveryOutcome<Unit> {
        if (!confirmed) return RecoveryOutcome.Err(RecoveryFailure.NotConfirmed)
        return try {
            if (archive.restorePrevious()) {
                RecoveryOutcome.Ok(Unit)
            } else {
                RecoveryOutcome.Err(RecoveryFailure.NothingToRollBack)
            }
        } catch (_: IOException) {
            RecoveryOutcome.Err(RecoveryFailure.IoFailure)
        }
    }

    internal fun select(
        messages: List<MessageEntity>,
        fromTs: Long?,
        toTs: Long?,
        policy: RecoveryPolicy = RecoveryPolicy.STANDARD
    ): Selection {
        val skipped = linkedMapOf<SkipReason, Int>()
        fun skip(reason: SkipReason) {
            skipped[reason] = (skipped[reason] ?: 0) + 1
        }
        val seen = HashSet<String>()
        val eligible = ArrayList<RecoveryRecord>()
        val ordered = messages.sortedWith(
            compareByDescending<MessageEntity> { it.ts }.thenByDescending { it.id }
        )
        for (message in ordered) {
            if (fromTs != null && message.ts < fromTs) {
                skip(SkipReason.OUT_OF_RANGE)
                continue
            }
            if (toTs != null && message.ts > toTs) {
                skip(SkipReason.OUT_OF_RANGE)
                continue
            }
            when (message.type) {
                SMS_DRAFT -> {
                    skip(SkipReason.DRAFT)
                    continue
                }
                SMS_OUTBOX -> {
                    skip(SkipReason.OUTBOX)
                    continue
                }
                SMS_FAILED, SMS_QUEUED -> {
                    skip(SkipReason.FAILED_OR_QUEUED)
                    continue
                }
                SMS_INBOX, SMS_SENT -> Unit
                else -> {
                    skip(SkipReason.UNSUPPORTED_TYPE)
                    continue
                }
            }
            val record = RecoveryRecord(
                sender = message.sender.trim(),
                body = message.body,
                ts = message.ts,
                threadId = message.threadId,
                type = message.type,
                read = message.read
            )
            val reason = contentRejection(record, policy)
            if (reason != null) {
                skip(reason)
                continue
            }
            if (!seen.add(dedupeKey(record))) {
                skip(SkipReason.DUPLICATE)
                continue
            }
            eligible.add(record)
        }
        var used = 8
        val kept = ArrayList<RecoveryRecord>()
        var omitted = 0
        for (record in eligible) {
            val wire = wireSize(record)
            if (kept.size >= policy.maxMessages || used.toLong() + wire > policy.maxPlaintextBytes) {
                omitted++
                continue
            }
            kept.add(record)
            used += wire
        }
        return Selection(kept, skipped, omitted)
    }

    internal fun encode(
        records: List<RecoveryRecord>,
        policy: RecoveryPolicy = RecoveryPolicy.STANDARD
    ): RecoveryOutcome<ByteArray> {
        if (records.size > policy.maxMessages) return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
        var total = 8L
        val senderBytes = ArrayList<ByteArray>(records.size)
        val bodyBytes = ArrayList<ByteArray>(records.size)
        for (record in records) {
            if (record.type != SMS_INBOX && record.type != SMS_SENT) {
                return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            }
            if (contentRejection(record, policy) != null) {
                return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            }
            val sender = record.sender.encodeToByteArray()
            val body = record.body.encodeToByteArray()
            val wire = 2 + sender.size + 2 + body.size + 18
            total += wire
            if (total > policy.maxPlaintextBytes) return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
            senderBytes.add(sender)
            bodyBytes.add(body)
        }
        if (total > Int.MAX_VALUE) return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
        val out = ByteArray(total.toInt())
        RecoveryFormat.PAYLOAD_MAGIC.copyInto(out)
        out.putU32(4, records.size)
        var at = 8
        for (i in records.indices) {
            val record = records[i]
            val sender = senderBytes[i]
            val body = bodyBytes[i]
            out.putU16(at, sender.size)
            at += 2
            sender.copyInto(out, at)
            at += sender.size
            out.putU16(at, body.size)
            at += 2
            body.copyInto(out, at)
            at += body.size
            out.putI64(at, record.ts)
            at += 8
            out.putI64(at, record.threadId)
            at += 8
            out[at++] = record.type.toByte()
            out[at++] = if (record.read) 1 else 0
        }
        senderBytes.forEach { it.fill(0) }
        bodyBytes.forEach { it.fill(0) }
        if (at != out.size) {
            out.fill(0)
            return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        }
        return RecoveryOutcome.Ok(out)
    }

    internal fun decode(
        bytes: ByteArray,
        policy: RecoveryPolicy = RecoveryPolicy.STANDARD
    ): RecoveryOutcome<List<RecoveryRecord>> {
        val reader = Reader(bytes)
        if (!reader.expect(RecoveryFormat.PAYLOAD_MAGIC)) {
            return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        }
        val count = reader.u32() ?: return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        if (count < 0 || count > policy.maxMessages) {
            return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        }
        val records = ArrayList<RecoveryRecord>(count)
        repeat(count) {
            val senderLen = reader.u16() ?: return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            val senderBytes = reader.bytes(senderLen) ?: return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            val bodyLen = reader.u16() ?: return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            val bodyBytes = reader.bytes(bodyLen) ?: return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            val ts = reader.i64() ?: return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            val threadId = reader.i64() ?: return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            val type = reader.u8() ?: return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            val readFlag = reader.u8() ?: return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            val sender = senderBytes.toString(Charsets.UTF_8)
            val body = bodyBytes.toString(Charsets.UTF_8)
            senderBytes.fill(0)
            bodyBytes.fill(0)
            if (readFlag > 1) return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            val record = RecoveryRecord(
                sender = sender,
                body = body,
                ts = ts,
                threadId = threadId,
                type = type,
                read = readFlag == 1
            )
            if (record.type != SMS_INBOX && record.type != SMS_SENT) {
                return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            }
            if (contentRejection(record, policy) != null) {
                return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
            }
            records.add(record)
        }
        if (!reader.finished()) return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        return RecoveryOutcome.Ok(records)
    }

    internal fun encrypt(
        plaintext: ByteArray,
        password: CharArray,
        samePhone: Boolean,
        deviceId: String,
        policy: RecoveryPolicy = RecoveryPolicy.STANDARD
    ): RecoveryOutcome<ByteArray> {
        if (password.size !in policy.minPasswordChars..policy.maxPasswordChars) {
            return RecoveryOutcome.Err(RecoveryFailure.WeakPassword)
        }
        if (plaintext.isEmpty() || plaintext.size > policy.maxPlaintextBytes) {
            return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
        }
        val device = when (val normalized = normalizeDevice(samePhone, deviceId)) {
            is RecoveryOutcome.Ok -> normalized.value
            is RecoveryOutcome.Err -> return normalized
        }
        val salt = ByteArray(16)
        val iv = ByteArray(12)
        SecureRandom().nextBytes(salt)
        SecureRandom().nextBytes(iv)
        val header = ByteArray(RecoveryFormat.HEADER_LEN)
        RecoveryFormat.MAGIC.copyInto(header)
        header[4] = RecoveryFormat.VERSION
        header[5] = if (samePhone) 1 else 0
        header.putU32(6, RecoveryPolicy.ITERATIONS)
        salt.copyInto(header, 10)
        iv.copyInto(header, 26)
        val key = deriveKey(password, salt) ?: return RecoveryOutcome.Err(RecoveryFailure.IoFailure)
        val aad = aadBytes(header, samePhone, device)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, iv)
            )
            cipher.updateAAD(aad)
            val ct = cipher.doFinal(plaintext)
            try {
                if (header.size.toLong() + ct.size > policy.maxFileBytes) {
                    return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
                }
                val out = ByteArray(header.size + ct.size)
                header.copyInto(out)
                ct.copyInto(out, header.size)
                return RecoveryOutcome.Ok(out)
            } finally {
                ct.fill(0)
            }
        } catch (_: GeneralSecurityException) {
            return RecoveryOutcome.Err(RecoveryFailure.IoFailure)
        } finally {
            key.fill(0)
            aad.fill(0)
        }
    }

    internal fun decrypt(
        fileBytes: ByteArray,
        password: CharArray,
        samePhone: Boolean,
        deviceId: String,
        policy: RecoveryPolicy = RecoveryPolicy.STANDARD
    ): RecoveryOutcome<List<RecoveryRecord>> {
        if (password.size !in policy.minPasswordChars..policy.maxPasswordChars) {
            return RecoveryOutcome.Err(RecoveryFailure.WeakPassword)
        }
        if (fileBytes.size < RecoveryFormat.HEADER_LEN + RecoveryFormat.TAG_LEN) {
            return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        }
        if (fileBytes.size > policy.maxFileBytes) {
            return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
        }
        if (!fileBytes.copyOfRange(0, 4).contentEquals(RecoveryFormat.MAGIC)) {
            return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        }
        if (fileBytes[4] != RecoveryFormat.VERSION) {
            return RecoveryOutcome.Err(RecoveryFailure.UnsupportedVersion)
        }
        if (RecoveryFormat.iterationsAt(fileBytes) != RecoveryPolicy.ITERATIONS) {
            return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        }
        val flag = fileBytes[5]
        if (flag != 0.toByte() && flag != 1.toByte()) {
            return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        }
        val fileSamePhone = flag == 1.toByte()
        if (fileSamePhone != samePhone) return RecoveryOutcome.Err(RecoveryFailure.SwitchMismatch)
        val device = when (val normalized = normalizeDevice(samePhone, deviceId)) {
            is RecoveryOutcome.Ok -> normalized.value
            is RecoveryOutcome.Err -> return normalized
        }
        val salt = fileBytes.copyOfRange(10, 26)
        val iv = fileBytes.copyOfRange(26, 38)
        val key = deriveKey(password, salt) ?: return RecoveryOutcome.Err(RecoveryFailure.IoFailure)
        val aad = aadBytes(fileBytes.copyOfRange(0, RecoveryFormat.HEADER_LEN), samePhone, device)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, iv)
            )
            cipher.updateAAD(aad)
            val plain = try {
                cipher.doFinal(fileBytes, RecoveryFormat.HEADER_LEN, fileBytes.size - RecoveryFormat.HEADER_LEN)
            } catch (_: GeneralSecurityException) {
                return RecoveryOutcome.Err(RecoveryFailure.AuthenticationFailed)
            }
            try {
                return decode(plain, policy)
            } finally {
                plain.fill(0)
            }
        } catch (_: GeneralSecurityException) {
            return RecoveryOutcome.Err(RecoveryFailure.AuthenticationFailed)
        } finally {
            key.fill(0)
            aad.fill(0)
            salt.fill(0)
            iv.fill(0)
        }
    }
}

class RecoveryArchive(
    private val directory: File,
    private val maxFileBytes: Int = RecoveryPolicy.STANDARD.maxFileBytes
) {
    private val gate = Any()
    private val current = File(directory, "archive.smsr")
    private val previous = File(directory, "archive.prev.smsr")

    fun hasCurrent(): Boolean = synchronized(gate) {
        current.isFile && current.length() > 0L
    }

    fun hasRollback(): Boolean = synchronized(gate) {
        previous.isFile && previous.length() > 0L
    }

    fun readCurrent(): ArchiveRead = synchronized(gate) {
        if (!current.exists()) return ArchiveRead.Missing
        if (!current.isFile) return ArchiveRead.Invalid
        val len = current.length()
        if (len <= 0L) return ArchiveRead.Invalid
        if (len > maxFileBytes.toLong()) return ArchiveRead.TooLarge
        val bytes = try {
            current.readBytes()
        } catch (_: IOException) {
            return ArchiveRead.Invalid
        }
        if (!acceptable(bytes)) ArchiveRead.Invalid else ArchiveRead.Ciphertext(bytes)
    }

    internal fun writeCiphertext(ciphertext: ByteArray): ArchivePut = synchronized(gate) {
        if (!acceptable(ciphertext)) return ArchivePut.REJECTED
        val tmp = File(directory, "archive.writing.smsr")
        val prevTmp = File(directory, "archive.prev.writing.smsr")
        try {
            if (!directory.isDirectory && !directory.mkdirs()) return ArchivePut.IO
            writeSynced(tmp, ciphertext)
            if (current.isFile) {
                writeSynced(prevTmp, current.readBytes())
                moveReplace(prevTmp, previous)
            }
            moveReplace(tmp, current)
            ArchivePut.STORED
        } catch (_: IOException) {
            tmp.delete()
            prevTmp.delete()
            ArchivePut.IO
        }
    }

    internal fun restorePrevious(): Boolean = synchronized(gate) {
        if (!previous.isFile || previous.length() <= 0L) return false
        val tmp = File(directory, "archive.writing.smsr")
        try {
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException("archive dir")
            writeSynced(tmp, previous.readBytes())
            moveReplace(tmp, current)
            previous.delete()
            true
        } catch (io: IOException) {
            tmp.delete()
            throw io
        }
    }

    private fun acceptable(bytes: ByteArray): Boolean {
        if (bytes.size < RecoveryFormat.HEADER_LEN + RecoveryFormat.TAG_LEN) return false
        if (bytes.size > maxFileBytes) return false
        if (!bytes.copyOfRange(0, 4).contentEquals(RecoveryFormat.MAGIC)) return false
        if (bytes[4] != RecoveryFormat.VERSION) return false
        if (bytes[5] != 0.toByte() && bytes[5] != 1.toByte()) return false
        return RecoveryFormat.iterationsAt(bytes) == RecoveryPolicy.ITERATIONS
    }
}

private class MergePlan(
    val records: List<RecoveryRecord>,
    val added: Int,
    val skippedDuplicates: Int
)

private fun loadExisting(
    existing: ByteArray?,
    password: CharArray,
    samePhone: Boolean,
    deviceId: String,
    policy: RecoveryPolicy
): RecoveryOutcome<List<RecoveryRecord>> {
    if (existing == null) return RecoveryOutcome.Ok(emptyList())
    return when (val opened = RecoveryEngine.decrypt(existing, password, samePhone, deviceId, policy)) {
        is RecoveryOutcome.Ok -> opened
        is RecoveryOutcome.Err -> RecoveryOutcome.Err(RecoveryFailure.ExistingLocked)
    }
}

private fun planMerge(
    existing: List<RecoveryRecord>,
    incoming: List<RecoveryRecord>,
    policy: RecoveryPolicy
): RecoveryOutcome<MergePlan> {
    val seen = HashSet<String>()
    val keptExisting = ArrayList<RecoveryRecord>()
    for (record in existing) {
        if (!storable(record, policy)) return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        if (seen.add(dedupeKey(record))) keptExisting.add(record)
    }
    var added = 0
    var dupes = 0
    val novel = ArrayList<RecoveryRecord>()
    for (record in incoming) {
        if (!storable(record, policy)) return RecoveryOutcome.Err(RecoveryFailure.BadFormat)
        if (!seen.add(dedupeKey(record))) {
            dupes++
        } else {
            novel.add(record)
            added++
        }
    }
    val merged = ArrayList<RecoveryRecord>(keptExisting.size + novel.size)
    merged.addAll(keptExisting)
    merged.addAll(novel)
    if (merged.size > policy.maxMessages) return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
    var total = 8L
    for (record in merged) {
        total += wireSize(record)
        if (total > policy.maxPlaintextBytes) return RecoveryOutcome.Err(RecoveryFailure.TooLarge)
    }
    return RecoveryOutcome.Ok(MergePlan(merged, added, dupes))
}

private fun seal(
    records: List<RecoveryRecord>,
    password: CharArray,
    samePhone: Boolean,
    deviceId: String,
    policy: RecoveryPolicy
): RecoveryOutcome<ByteArray> {
    val encoded = when (val encodedOutcome = RecoveryEngine.encode(records, policy)) {
        is RecoveryOutcome.Ok -> encodedOutcome.value
        is RecoveryOutcome.Err -> return encodedOutcome
    }
    try {
        return RecoveryEngine.encrypt(encoded, password, samePhone, deviceId, policy)
    } finally {
        encoded.fill(0)
    }
}

private fun storable(record: RecoveryRecord, policy: RecoveryPolicy): Boolean {
    if (record.type != SMS_INBOX && record.type != SMS_SENT) return false
    return contentRejection(record, policy) == null
}

private fun contentRejection(record: RecoveryRecord, policy: RecoveryPolicy): SkipReason? {
    if (record.sender.isBlank() || record.body.isBlank()) return SkipReason.EMPTY
    if (record.sender.length > policy.maxSenderChars || record.body.length > policy.maxBodyChars) {
        return SkipReason.OVERSIZED
    }
    val senderBytes = record.sender.encodeToByteArray().size
    val bodyBytes = record.body.encodeToByteArray().size
    if (senderBytes > 65_535 || bodyBytes > 65_535) return SkipReason.OVERSIZED
    return channelOf(record.sender, record.body)
}

private fun channelOf(sender: String, body: String): SkipReason? {
    if ('\u0000' in sender || '\u0000' in body) return SkipReason.MMS
    val senderLower = sender.lowercase()
    val bodyLower = body.lowercase()
    if (senderLower.startsWith("rcs:")) return SkipReason.RCS
    if (RCS_MARKERS.any { it in senderLower || it in bodyLower }) return SkipReason.RCS
    if (MMS_MARKERS.any { it in senderLower || it in bodyLower }) return SkipReason.MMS
    return null
}

private fun wireSize(record: RecoveryRecord): Int {
    return 2 + record.sender.encodeToByteArray().size + 2 + record.body.encodeToByteArray().size + 18
}

private fun dedupeKey(record: RecoveryRecord): String {
    return "${record.type}\u0000${record.ts}\u0000${record.sender}\u0000${record.body}"
}

private fun span(records: List<RecoveryRecord>): Pair<Long?, Long?> {
    if (records.isEmpty()) return null to null
    var earliest = Long.MAX_VALUE
    var latest = Long.MIN_VALUE
    for (record in records) {
        if (record.ts < earliest) earliest = record.ts
        if (record.ts > latest) latest = record.ts
    }
    return earliest to latest
}

private fun normalizeDevice(samePhone: Boolean, deviceId: String): RecoveryOutcome<String> {
    if (!samePhone) return RecoveryOutcome.Ok("")
    val id = deviceId.trim()
    if (id.isEmpty() || id.length > 64 || id.any { it.isISOControl() }) {
        return RecoveryOutcome.Err(RecoveryFailure.MissingDevice)
    }
    return RecoveryOutcome.Ok(id)
}

private fun aadBytes(header: ByteArray, samePhone: Boolean, normalizedDeviceId: String): ByteArray {
    val id = if (samePhone) normalizedDeviceId.encodeToByteArray() else ByteArray(0)
    val out = ByteArray(header.size + 1 + id.size)
    header.copyInto(out)
    out[header.size] = if (samePhone) 1 else 0
    if (id.isNotEmpty()) id.copyInto(out, header.size + 1)
    return out
}

private fun deriveKey(password: CharArray, salt: ByteArray): ByteArray? {
    val spec = PBEKeySpec(password, salt, RecoveryPolicy.ITERATIONS, 256)
    return try {
        val encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        if (encoded == null || encoded.size != 32) {
            encoded?.fill(0)
            null
        } else {
            encoded
        }
    } catch (_: GeneralSecurityException) {
        null
    } finally {
        spec.clearPassword()
    }
}

private fun writeSynced(file: File, bytes: ByteArray) {
    FileOutputStream(file).use { out ->
        out.write(bytes)
        out.flush()
        try {
            out.fd.sync()
        } catch (_: IOException) {
            // The bytes are already flushed. Some temp volumes cannot sync.
        }
    }
}

private fun moveReplace(from: File, to: File) {
    try {
        Files.move(
            from.toPath(),
            to.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
    } catch (first: IOException) {
        if (first !is AtomicMoveNotSupportedException && !from.exists()) throw first
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun ByteArray.putU16(at: Int, value: Int) {
    this[at] = (value ushr 8).toByte()
    this[at + 1] = value.toByte()
}

private fun ByteArray.putU32(at: Int, value: Int) {
    this[at] = (value ushr 24).toByte()
    this[at + 1] = (value ushr 16).toByte()
    this[at + 2] = (value ushr 8).toByte()
    this[at + 3] = value.toByte()
}

private fun ByteArray.putI64(at: Int, value: Long) {
    for (shift in 7 downTo 0) {
        this[at + (7 - shift)] = (value ushr (shift * 8)).toByte()
    }
}

private class Reader(private val data: ByteArray) {
    private var pos = 0

    fun finished(): Boolean = pos == data.size

    fun expect(magic: ByteArray): Boolean {
        val got = bytes(magic.size) ?: return false
        return got.contentEquals(magic)
    }

    fun u8(): Int? {
        if (!need(1)) return null
        return data[pos++].toInt() and 0xFF
    }

    fun u16(): Int? {
        val hi = u8() ?: return null
        val lo = u8() ?: return null
        return (hi shl 8) or lo
    }

    fun u32(): Int? {
        if (!need(4)) return null
        var value = 0
        repeat(4) {
            value = (value shl 8) or (data[pos++].toInt() and 0xFF)
        }
        return value
    }

    fun i64(): Long? {
        if (!need(8)) return null
        var value = 0L
        repeat(8) {
            value = (value shl 8) or (data[pos++].toLong() and 0xFF)
        }
        return value
    }

    fun bytes(n: Int): ByteArray? {
        if (!need(n)) return null
        val out = data.copyOfRange(pos, pos + n)
        pos += n
        return out
    }

    private fun need(n: Int): Boolean = n >= 0 && pos.toLong() + n <= data.size
}
