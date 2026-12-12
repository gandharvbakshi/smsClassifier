package com.smsclassifier.app.recovery

import com.smsclassifier.app.data.MessageEntity
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryEngineTest {
    @Test
    fun selectionSkipsUnsupportedKeepsPlainSmsAndOmitsClassificationFields() {
        val messages = listOf(
            entity("synthetic-old", ts = 1, id = 1),
            entity("synthetic-mid", ts = 2, id = 2),
            entity("synthetic-new", ts = 3, id = 3),
            entity("synthetic-new", ts = 3, id = 4),
            entity("synthetic-draft-should-skip", ts = 4, type = 3, id = 5),
            entity("synthetic-outbox", ts = 4, type = 4, id = 6),
            entity("synthetic-failed", ts = 4, type = 5, id = 7),
            entity("synthetic-queued", ts = 4, type = 6, id = 8),
            entity("synthetic-other", ts = 4, type = 9, id = 9),
            entity("   ", ts = 4, id = 10),
            entity("", ts = 4, id = 11),
            entity("x".repeat(2001), ts = 4, id = 12),
            entity("has\u0000nul", ts = 4, id = 13),
            entity("application/vnd.wap.mms-message", ts = 4, id = 14),
            entity("application/vnd.3gpp.rcs", ts = 4, id = 15),
            entity("hello", ts = 4, sender = "rcs:bot", id = 16),
            entity("rcs is cool", ts = 4, id = 17),
            entity("a draft note", ts = 4, id = 18),
            entity("features-carrier", ts = 4, id = 19).copy(
                featuresJson = "synthetic-features-json-sentinel",
                reasonsJson = "synthetic-reasons-sentinel",
                linkVerdictsJson = "synthetic-links-sentinel"
            ),
            entity("synthetic-sent", ts = 4, type = 2, id = 20),
            entity("synthetic-nobody", ts = 4, sender = "   ", id = 21)
        )
        val selection = RecoveryEngine.select(messages, null, null)
        assertEquals(
            setOf(
                "synthetic-old",
                "synthetic-mid",
                "synthetic-new",
                "rcs is cool",
                "a draft note",
                "features-carrier",
                "synthetic-sent"
            ),
            selection.records.map { it.body }.toSet()
        )
        assertEquals(7, selection.records.size)
        assertEquals(0, selection.omittedByCap)
        assertEquals(1, selection.skipped[SkipReason.DRAFT])
        assertEquals(1, selection.skipped[SkipReason.OUTBOX])
        assertEquals(2, selection.skipped[SkipReason.FAILED_OR_QUEUED])
        assertEquals(1, selection.skipped[SkipReason.UNSUPPORTED_TYPE])
        assertEquals(3, selection.skipped[SkipReason.EMPTY])
        assertEquals(1, selection.skipped[SkipReason.OVERSIZED])
        assertEquals(2, selection.skipped[SkipReason.MMS])
        assertEquals(2, selection.skipped[SkipReason.RCS])
        assertEquals(1, selection.skipped[SkipReason.DUPLICATE])
        assertEquals(messages.size, selection.records.size + selection.skipped.values.sum())
        val payload = RecoveryEngine.encode(selection.records).requireOk()
        try {
            assertFalse(payload.containsSlice("synthetic-features-json-sentinel".toByteArray()))
            assertFalse(payload.containsSlice("synthetic-reasons-sentinel".toByteArray()))
            assertFalse(payload.containsSlice("synthetic-links-sentinel".toByteArray()))
            assertTrue(payload.containsSlice("features-carrier".toByteArray()))
            assertFalse(payload.containsSlice("synthetic-draft-should-skip".toByteArray()))
        } finally {
            payload.fill(0)
        }
    }

    @Test
    fun trimsSenderBeforeDuplicateCheck() {
        val selected = RecoveryEngine.select(
            listOf(
                entity("synthetic-trim", ts = 1, id = 1, sender = " +15550001000 "),
                entity("synthetic-trim", ts = 1, id = 2, sender = "+15550001000")
            ),
            null,
            null
        )
        assertEquals("+15550001000", selected.records.single().sender)
        assertEquals(1, selected.skipped[SkipReason.DUPLICATE])
    }

    @Test
    fun rangeIsInclusive() {
        val selected = RecoveryEngine.select(
            listOf(
                entity("low", ts = 99),
                entity("start", ts = 100),
                entity("end", ts = 200),
                entity("high", ts = 201)
            ),
            100,
            200
        )
        assertEquals(setOf("start", "end"), selected.records.map { it.body }.toSet())
        assertEquals(2, selected.skipped[SkipReason.OUT_OF_RANGE])
    }

    @Test
    fun capKeepsNewestMessages() {
        val selected = RecoveryEngine.select(
            listOf(
                entity("old", ts = 1, id = 1),
                entity("mid", ts = 2, id = 2),
                entity("new", ts = 3, id = 3)
            ),
            null,
            null,
            RecoveryPolicy.STANDARD.copy(maxMessages = 2)
        )
        assertEquals(listOf("new", "mid"), selected.records.map { it.body })
        assertEquals(1, selected.omittedByCap)
        val sameTime = RecoveryEngine.select(
            listOf(
                entity("low", ts = 5, id = 1),
                entity("high", ts = 5, id = 9)
            ),
            null,
            null,
            RecoveryPolicy.STANDARD.copy(maxMessages = 1)
        )
        assertEquals("high", sameTime.records.single().body)
    }

    @Test
    fun plaintextBudgetStopsBeforeTheCapIsExceeded() {
        val selected = RecoveryEngine.select(
            listOf(
                entity("a", ts = 1),
                entity("b", ts = 2),
                entity("c", ts = 3)
            ),
            null,
            null,
            RecoveryPolicy.STANDARD.copy(maxPlaintextBytes = 100)
        )
        assertEquals(listOf("c", "b"), selected.records.map { it.body })
        assertEquals(1, selected.omittedByCap)
    }

    @Test
    fun rejectsWeakPasswordsEmptySelectionsAndInvertedRangesWithoutSealing() {
        assertEquals(
            RecoveryFailure.WeakPassword,
            withPassword("short") {
                RecoveryEngine.buildBackup(emptyList(), it, null, null, false, "")
            }.requireFailure()
        )
        assertEquals(
            RecoveryFailure.InvalidRange,
            withPassword {
                RecoveryEngine.buildBackup(emptyList(), it, 20, 10, false, "")
            }.requireFailure()
        )
        assertEquals(
            RecoveryFailure.EmptySelection,
            withPassword {
                RecoveryEngine.buildBackup(emptyList(), it, null, null, false, "")
            }.requireFailure()
        )
        assertEquals(
            RecoveryFailure.EmptySelection,
            withPassword {
                RecoveryEngine.buildBackup(
                    listOf(entity("synthetic-draft-should-skip", ts = 1, type = 3)),
                    it,
                    null,
                    null,
                    false,
                    ""
                )
            }.requireFailure()
        )
        assertEquals(
            RecoveryFailure.MissingDevice,
            withPassword {
                RecoveryEngine.buildBackup(emptyList(), it, null, null, true, "  ")
            }.requireFailure()
        )
        assertEquals(
            RecoveryFailure.TooLarge,
            withPassword {
                RecoveryEngine.buildBackup(
                    listOf(entity("hi", ts = 1)),
                    it,
                    null,
                    null,
                    false,
                    "",
                    RecoveryPolicy.STANDARD.copy(maxPlaintextBytes = 32)
                )
            }.requireFailure()
        )
        val plain = "synthetic".toByteArray()
        try {
            assertEquals(
                RecoveryFailure.WeakPassword,
                withPassword("short") { RecoveryEngine.encrypt(plain, it, false, "") }.requireFailure()
            )
            assertEquals(
                RecoveryFailure.MissingDevice,
                withPassword { RecoveryEngine.encrypt(plain, it, true, " ") }.requireFailure()
            )
        } finally {
            plain.fill(0)
        }
    }

    @Test
    fun datesAndLimitsStayExplicit() {
        assertTrue(RecoveryEngine.parseDate("  ", false, ZoneOffset.UTC) is DateBound.Unset)
        assertTrue(RecoveryEngine.parseDate("2024/01/02", false, ZoneOffset.UTC) is DateBound.Invalid)
        val start = RecoveryEngine.parseDate("2024-01-02", false, ZoneOffset.UTC) as DateBound.At
        val end = RecoveryEngine.parseDate("2024-01-02", true, ZoneOffset.UTC) as DateBound.At
        assertEquals(1704153600000L, start.epochMs)
        assertEquals(1704239999999L, end.epochMs)
        val text = RecoveryEngine.limitations().joinToString(" ")
        assertTrue(text.contains("inbox"))
        assertTrue(text.contains("MMS"))
        assertTrue(text.contains("Rollback"))
        assertTrue(text.contains("passphrase"))
        assertTrue(text.contains("AES-GCM"))
        listOf(
            RecoveryFailure.WeakPassword,
            RecoveryFailure.MissingDevice,
            RecoveryFailure.InvalidRange,
            RecoveryFailure.EmptySelection,
            RecoveryFailure.TooLarge,
            RecoveryFailure.BadFormat,
            RecoveryFailure.UnsupportedVersion,
            RecoveryFailure.SwitchMismatch,
            RecoveryFailure.AuthenticationFailed,
            RecoveryFailure.ExistingLocked,
            RecoveryFailure.NotConfirmed,
            RecoveryFailure.NothingToRollBack,
            RecoveryFailure.NoArchive,
            RecoveryFailure.IoFailure
        ).forEach { failure ->
            val message = failure.userMessage()
            assertTrue(message.isNotBlank())
            assertFalse(message.contains("synthetic"))
        }
        assertTrue(RecoveryFailure.AuthenticationFailed.userMessage().contains("changed file"))
        assertTrue(RecoveryFailure.NotConfirmed.userMessage().contains("Confirmation"))
    }

    @Test
    fun codecRoundTripRejectsDraftsTamperingAndTrailingBytes() {
        val original = RecoveryRecord(
            sender = "+15550001999",
            body = "synthetic naïve 测试\nline",
            ts = -1L,
            threadId = Long.MIN_VALUE,
            type = 2,
            read = true
        )
        val payload = RecoveryEngine.encode(listOf(original)).requireOk()
        try {
            assertEquals(original, RecoveryEngine.decode(payload).requireOk().single())
            assertFalse(original.toString().contains("naïve"))
            val extra = payload + byteArrayOf(0)
            assertEquals(RecoveryFailure.BadFormat, RecoveryEngine.decode(extra).requireFailure())
            assertEquals(
                RecoveryFailure.BadFormat,
                RecoveryEngine.decode(payload.copyOf(payload.size - 1)).requireFailure()
            )
        } finally {
            payload.fill(0)
        }
        val small = RecoveryRecord("A", "B", 0L, 0L, 2, false)
        val encoded = RecoveryEngine.encode(listOf(small)).requireOk()
        try {
            assertEquals(32, encoded.size)
            assertEquals(2, encoded[30].toInt())
            assertEquals(small, RecoveryEngine.decode(encoded.copyOf()).requireOk().single())
            encoded[30] = 3
            assertEquals(RecoveryFailure.BadFormat, RecoveryEngine.decode(encoded).requireFailure())
            encoded[30] = 2
            encoded[31] = 2
            assertEquals(RecoveryFailure.BadFormat, RecoveryEngine.decode(encoded).requireFailure())
        } finally {
            encoded.fill(0)
        }
        assertEquals(
            RecoveryFailure.BadFormat,
            RecoveryEngine.encode(listOf(RecoveryRecord("A", "B", 0L, 0L, 3, false))).requireFailure()
        )
    }

    @Test
    fun readBoundedHonorsTheCap() {
        val ten = ByteArray(10) { 1 }
        assertTrue(
            ten.contentEquals(
                RecoveryEngine.readBounded(ByteArrayInputStream(ten), 10).requireOk()
            )
        )
        assertEquals(
            RecoveryFailure.TooLarge,
            RecoveryEngine.readBounded(ByteArrayInputStream(ByteArray(11)), 10).requireFailure()
        )
    }

    @Test
    fun archiveRejectsPlaintextAndWeakHeadersAndRollsBack() {
        tempArchive { dir, archive ->
            val plain = "RPL1 synthetic-body-not-stored".toByteArray()
            assertEquals(ArchivePut.REJECTED, archive.writeCiphertext(plain))
            val weak = fakeSealed(4)
            weak[9] = 1
            assertEquals(ArchivePut.REJECTED, archive.writeCiphertext(weak))
            withPassword { pass ->
                assertEquals(
                    RecoveryFailure.BadFormat,
                    RecoveryEngine.commit(archive, true, weak, pass, false, "").requireFailure()
                )
                assertEquals(
                    RecoveryFailure.BadFormat,
                    RecoveryEngine.commit(archive, true, plain, pass, false, "").requireFailure()
                )
                val sealed = fakeSealed(5)
                assertEquals(
                    RecoveryFailure.NotConfirmed,
                    RecoveryEngine.commit(archive, false, sealed, pass, false, "").requireFailure()
                )
            }
            assertTrue(dir.listFiles().orEmpty().isEmpty())
            val older = fakeSealed(3)
            val newer = fakeSealed(9)
            assertEquals(ArchivePut.STORED, archive.writeCiphertext(older))
            assertEquals(ArchivePut.STORED, archive.writeCiphertext(newer))
            assertTrue(archive.hasRollback())
            assertEquals(
                RecoveryFailure.NotConfirmed,
                RecoveryEngine.rollback(archive, confirmed = false).requireFailure()
            )
            assertTrue((archive.readCurrent() as ArchiveRead.Ciphertext).bytes.contentEquals(newer))
            RecoveryEngine.rollback(archive, confirmed = true).requireOk()
            assertTrue((archive.readCurrent() as ArchiveRead.Ciphertext).bytes.contentEquals(older))
            assertFalse(archive.hasRollback())
            assertTrue(dir.listFiles().orEmpty().none { it.name.contains("writing") })
            assertFalse(dir.listFiles().orEmpty().any { String(it.readBytes(), Charsets.ISO_8859_1).contains("synthetic-body") })
        }
    }

    @Test
    fun sealRejectsWrongPasswordTamperingAndWrongDevice() {
        val record = RecoveryRecord(
            sender = "+15550001999",
            body = "synthetic naïve 测试\nline",
            ts = -1L,
            threadId = Long.MIN_VALUE,
            type = 2,
            read = true
        )
        val device = "synthetic-device"
        val plain = RecoveryEngine.encode(listOf(record)).requireOk()
        try {
            val sealed = withPassword { pass ->
                val first = RecoveryEngine.encrypt(plain, pass, true, device).requireOk()
                val second = RecoveryEngine.encrypt(plain, pass, true, device).requireOk()
                assertFalse(first.contentEquals(second))
                second.fill(0)
                first
            }
            try {
                assertEquals(plain.size + RecoveryFormat.HEADER_LEN + RecoveryFormat.TAG_LEN, sealed.size)
                assertTrue(sealed.copyOfRange(0, 4).contentEquals(RecoveryFormat.MAGIC))
                assertEquals(1, sealed[5].toInt())
                assertEquals(RecoveryPolicy.ITERATIONS, RecoveryFormat.iterationsAt(sealed))
                assertFalse(sealed.containsSlice(record.body.toByteArray()))
                val opened = withPassword { pass ->
                    RecoveryEngine.decrypt(sealed, pass, true, device).requireOk()
                }
                assertEquals(record, opened.single())
                assertEquals(
                    RecoveryFailure.AuthenticationFailed,
                    withPassword("wrong-passphrase-value") { pass ->
                        RecoveryEngine.decrypt(sealed, pass, true, device)
                    }.requireFailure()
                )
                assertFalse(
                    RecoveryFailure.AuthenticationFailed.userMessage().contains("wrong-passphrase-value")
                )
                val flipped = sealed.copyOf()
                flipped[flipped.lastIndex] = (flipped[flipped.lastIndex].toInt() xor 0xFF).toByte()
                assertEquals(
                    RecoveryFailure.AuthenticationFailed,
                    withPassword { pass -> RecoveryEngine.decrypt(flipped, pass, true, device) }.requireFailure()
                )
                val salted = sealed.copyOf()
                salted[10] = (salted[10].toInt() xor 0xFF).toByte()
                assertEquals(
                    RecoveryFailure.AuthenticationFailed,
                    withPassword { pass -> RecoveryEngine.decrypt(salted, pass, true, device) }.requireFailure()
                )
                assertEquals(
                    RecoveryFailure.SwitchMismatch,
                    withPassword { pass -> RecoveryEngine.decrypt(sealed, pass, false, device) }.requireFailure()
                )
                assertEquals(
                    RecoveryFailure.AuthenticationFailed,
                    withPassword { pass ->
                        RecoveryEngine.decrypt(sealed, pass, true, "synthetic-device-other")
                    }.requireFailure()
                )
                val version = sealed.copyOf()
                version[4] = 9
                assertEquals(
                    RecoveryFailure.UnsupportedVersion,
                    withPassword { pass -> RecoveryEngine.decrypt(version, pass, true, device) }.requireFailure()
                )
                val iterations = sealed.copyOf()
                iterations[9] = 1
                assertEquals(
                    RecoveryFailure.BadFormat,
                    withPassword { pass -> RecoveryEngine.decrypt(iterations, pass, true, device) }.requireFailure()
                )
                val truncated = sealed.copyOf(40)
                assertEquals(
                    RecoveryFailure.BadFormat,
                    withPassword { pass -> RecoveryEngine.decrypt(truncated, pass, true, device) }.requireFailure()
                )
                val unboundFlag = sealed.copyOf()
                unboundFlag[5] = 0
                assertEquals(
                    RecoveryFailure.AuthenticationFailed,
                    withPassword { pass ->
                        RecoveryEngine.decrypt(unboundFlag, pass, false, "synthetic-device-other")
                    }.requireFailure()
                )
                val portable = withPassword { pass ->
                    RecoveryEngine.encrypt(plain, pass, false, device).requireOk()
                }
                try {
                    assertEquals(0, portable[5].toInt())
                    assertFalse(portable.containsSlice(record.body.toByteArray()))
                    val openedPortable = withPassword { pass ->
                        RecoveryEngine.decrypt(portable, pass, false, "synthetic-device-other").requireOk()
                    }
                    assertEquals(record, openedPortable.single())
                } finally {
                    portable.fill(0)
                }
            } finally {
                sealed.fill(0)
            }
        } finally {
            plain.fill(0)
        }
    }

    @Test
    fun confirmedRestoreMergesSkipsDuplicatesAndRollsBack() {
        val alpha = entity("synthetic-alpha", ts = 10, id = 1, sender = "+15550001001", read = true)
        val beta = entity("synthetic-beta", ts = 11, id = 2, sender = "+15550001002")
        withPassword { pass ->
            val first = RecoveryEngine.buildBackup(listOf(alpha), pass, null, null, false, "").requireOk()
            val pair = RecoveryEngine.buildBackup(listOf(alpha, beta), pass, null, null, false, "").requireOk()
            try {
                tempArchive { dir, archive ->
                    assertEquals(
                        RecoveryFailure.SwitchMismatch,
                        RecoveryEngine.commit(
                            archive, true, first.ciphertext, pass, true, "synthetic-device"
                        ).requireFailure()
                    )
                    assertFalse(archive.hasCurrent())
                    assertEquals(
                        RecoveryFailure.NotConfirmed,
                        RecoveryEngine.commit(archive, false, first.ciphertext, pass, false, "").requireFailure()
                    )
                    val wrote = RecoveryEngine.commit(
                        archive, true, first.ciphertext, pass, false, ""
                    ).requireOk()
                    assertTrue(wrote.wrote)
                    assertEquals(1, wrote.stored)
                    assertFalse(archive.hasRollback())
                    val stored = (archive.readCurrent() as ArchiveRead.Ciphertext).bytes
                    assertTrue(stored.contentEquals(first.ciphertext))
                    assertFalse(stored.containsSlice("synthetic-alpha".toByteArray()))
                    val beforeBrowse = stored.copyOf()
                    val browsed = RecoveryEngine.browse(archive, pass, false, "").requireOk()
                    assertEquals(listOf("synthetic-alpha"), browsed.map { it.body })
                    assertTrue(browsed.single().read)
                    assertEquals(42L, browsed.single().threadId)
                    assertTrue(
                        (archive.readCurrent() as ArchiveRead.Ciphertext).bytes.contentEquals(beforeBrowse)
                    )
                    val again = RecoveryEngine.commit(
                        archive, true, first.ciphertext, pass, false, ""
                    ).requireOk()
                    assertFalse(again.wrote)
                    assertEquals(1, again.skippedDuplicates)
                    assertFalse(archive.hasRollback())
                    val merged = RecoveryEngine.commit(
                        archive, true, pair.ciphertext, pass, false, ""
                    ).requireOk()
                    assertTrue(merged.wrote)
                    assertEquals(1, merged.added)
                    assertEquals(1, merged.skippedDuplicates)
                    assertEquals(2, merged.stored)
                    assertTrue(archive.hasRollback())
                    val mergedBytes = (archive.readCurrent() as ArchiveRead.Ciphertext).bytes
                    assertFalse(mergedBytes.containsSlice("synthetic-alpha".toByteArray()))
                    assertFalse(mergedBytes.containsSlice("synthetic-beta".toByteArray()))
                    val seen = RecoveryEngine.browse(archive, pass, false, "").requireOk()
                    assertEquals(setOf("synthetic-alpha", "synthetic-beta"), seen.map { it.body }.toSet())
                    assertEquals(2, seen.size)
                    val held = mergedBytes.copyOf()
                    assertEquals(
                        RecoveryFailure.NotConfirmed,
                        RecoveryEngine.rollback(archive, confirmed = false).requireFailure()
                    )
                    assertTrue((archive.readCurrent() as ArchiveRead.Ciphertext).bytes.contentEquals(held))
                    RecoveryEngine.rollback(archive, confirmed = true).requireOk()
                    assertTrue(
                        (archive.readCurrent() as ArchiveRead.Ciphertext).bytes.contentEquals(beforeBrowse)
                    )
                    assertFalse(archive.hasRollback())
                    assertEquals(
                        listOf("synthetic-alpha"),
                        RecoveryEngine.browse(archive, pass, false, "").requireOk().map { it.body }
                    )
                    withPassword("synthetic-other-passphrase") { other ->
                        val foreign = RecoveryEngine.buildBackup(
                            listOf(beta), other, null, null, false, ""
                        ).requireOk()
                        try {
                            assertEquals(
                                RecoveryFailure.ExistingLocked,
                                RecoveryEngine.commit(
                                    archive, true, foreign.ciphertext, other, false, ""
                                ).requireFailure()
                            )
                            assertFalse(archive.hasRollback())
                            assertTrue(
                                (archive.readCurrent() as ArchiveRead.Ciphertext).bytes.contentEquals(beforeBrowse)
                            )
                        } finally {
                            foreign.ciphertext.fill(0)
                        }
                    }
                    assertNoPlainBodies(dir, listOf("synthetic-alpha", "synthetic-beta"))
                }
            } finally {
                first.ciphertext.fill(0)
                pair.ciphertext.fill(0)
            }
        }
    }

    @Test
    fun commitDropsDuplicateRecordsInsideTheFile() {
        val record = RecoveryRecord("+15550001003", "synthetic-dupe", 15L, 1L, 1, false)
        val plain = RecoveryEngine.encode(listOf(record, record)).requireOk()
        try {
            val sealed = withPassword { pass ->
                RecoveryEngine.encrypt(plain, pass, false, "").requireOk()
            }
            try {
                tempArchive { _, archive ->
                    val preview = withPassword { pass ->
                        RecoveryEngine.preview(sealed, null, pass, false, "").requireOk()
                    }
                    assertEquals(2, preview.incoming)
                    assertEquals(1, preview.added)
                    assertEquals(1, preview.skippedDuplicates)
                    assertEquals(1, preview.stored)
                    val commit = withPassword { pass ->
                        RecoveryEngine.commit(archive, true, sealed, pass, false, "").requireOk()
                    }
                    assertTrue(commit.wrote)
                    assertEquals(1, commit.added)
                    assertEquals(1, commit.stored)
                    assertEquals(1, commit.skippedDuplicates)
                    val browsed = withPassword { pass ->
                        RecoveryEngine.browse(archive, pass, false, "").requireOk()
                    }
                    assertEquals(listOf("synthetic-dupe"), browsed.map { it.body })
                    assertEquals(
                        RecoveryFailure.NotConfirmed,
                        withPassword { pass ->
                            RecoveryEngine.commit(archive, false, sealed, pass, false, "")
                        }.requireFailure()
                    )
                    val empty = Files.createTempDirectory("synthetic-sms-missing").toFile()
                    try {
                        assertEquals(
                            RecoveryFailure.NoArchive,
                            withPassword { pass ->
                                RecoveryEngine.browse(RecoveryArchive(empty), pass, false, "")
                            }.requireFailure()
                        )
                    } finally {
                        empty.deleteRecursively()
                    }
                }
            } finally {
                sealed.fill(0)
            }
        } finally {
            plain.fill(0)
        }
    }
}

private fun entity(
    body: String,
    ts: Long,
    type: Int = 1,
    sender: String = "+15550001000",
    id: Long = ts,
    read: Boolean = false
) = MessageEntity(
    id = id,
    sender = sender,
    body = body,
    ts = ts,
    threadId = 42L,
    type = type,
    read = read
)

private fun <T> withPassword(value: String = "synthetic-passphrase", block: (CharArray) -> T): T {
    val chars = value.toCharArray()
    try {
        return block(chars)
    } finally {
        chars.fill('\u0000')
    }
}

private fun <T> RecoveryOutcome<T>.requireOk(): T = when (this) {
    is RecoveryOutcome.Ok -> value
    is RecoveryOutcome.Err -> error("expected success, got $failure")
}

private fun RecoveryOutcome<*>.requireFailure(): RecoveryFailure = when (this) {
    is RecoveryOutcome.Ok -> error("expected failure")
    is RecoveryOutcome.Err -> failure
}

private fun tempArchive(block: (File, RecoveryArchive) -> Unit) {
    val dir = Files.createTempDirectory("synthetic-sms-archive").toFile()
    try {
        block(dir, RecoveryArchive(dir))
    } finally {
        dir.deleteRecursively()
    }
}

private fun fakeSealed(fill: Byte): ByteArray {
    val bytes = ByteArray(64) { fill }
    RecoveryFormat.MAGIC.copyInto(bytes)
    bytes[4] = RecoveryFormat.VERSION
    bytes[5] = 0
    bytes[6] = 0
    bytes[7] = 1
    bytes[8] = 0x86.toByte()
    bytes[9] = 0xA0.toByte()
    return bytes
}

private fun ByteArray.containsSlice(needle: ByteArray): Boolean {
    if (needle.isEmpty() || size < needle.size) return false
    val last = size - needle.size
    for (index in 0..last) {
        var match = true
        for (offset in needle.indices) {
            if (this[index + offset] != needle[offset]) {
                match = false
                break
            }
        }
        if (match) return true
    }
    return false
}

private fun assertNoPlainBodies(dir: File, bodies: List<String>) {
    val files = dir.listFiles().orEmpty()
    assertTrue(files.none { it.name.contains("writing") })
    for (file in files) {
        if (!file.isFile) continue
        val bytes = file.readBytes()
        for (body in bodies) {
            assertFalse(bytes.containsSlice(body.toByteArray()))
        }
    }
}
