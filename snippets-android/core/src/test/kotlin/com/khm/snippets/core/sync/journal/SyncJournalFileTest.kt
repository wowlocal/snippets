package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.state.FaultInjectingIo
import com.khm.snippets.core.state.SimulatedCrash
import com.khm.snippets.core.state.StateSandbox
import com.khm.snippets.core.state.StrictDecodeFailure
import com.khm.snippets.core.state.entriesOf
import com.khm.snippets.core.state.sandbox
import com.khm.snippets.core.state.testEnvelope
import com.khm.snippets.core.state.testId
import com.khm.snippets.core.state.utf8
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal.Entry
import com.khm.snippets.core.sync.journal.SyncJournal.Offered
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireRecord
import java.nio.file.Files
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** `SyncJournalFile` and the quarantine folder: load outcomes, durable writes, crash points, size. */
class SyncJournalFileTest {

    private fun StateSandbox.provider() =
        locations.protocolLocations("0123456789abcdef0123456789abcdef")!!.also { it.createDirectories() }

    private fun StateSandbox.journalFile(io: FaultInjectingIo? = null): SyncJournalFile =
        if (io == null) SyncJournalFile(locations, provider()) else SyncJournalFile(locations, provider(), io)

    private fun journalOf(vararg envelopes: SyncEnvelope) =
        SyncJournal(envelopes.associate { it.id to Entry(it, Offered(it, 1, version("v")), 2) })

    /** `fileLoadDistinguishesMissingCorruptAndFutureJournal`. */
    @Test
    fun fileLoadDistinguishesMissingCorruptAndFutureJournal() = sandbox("journal-load") { s ->
        val file = s.journalFile()
        assertSame(SyncJournalLoad.Missing, file.load())
        assertFalse(file.exists())

        val future = "{\"schemaVersion\":7,\"entries\":{\"future\":true}}"
        Files.write(file.file.toPath(), utf8(future))
        assertEquals(SyncJournalLoad.Unsupported(7), file.load())
        assertTrue((file.load() as SyncJournalLoad.Unsupported).isNewer)
        assertEquals(future, String(Files.readAllBytes(file.file.toPath())), "left exactly as it is")

        Files.write(file.file.toPath(), utf8("{not-json"))
        val corrupt = assertIs<SyncJournalLoad.Unreadable>(file.load()).cause
        assertEquals(StrictDecodeFailure.Kind.NOT_JSON, assertIs<SyncJournalLoad.Unreadable.Cause.Undecodable>(corrupt).failure.kind)

        Files.delete(file.file.toPath())
        file.file.mkdirs()
        assertIs<SyncJournalLoad.Unreadable.Cause.Io>(assertIs<SyncJournalLoad.Unreadable>(file.load()).cause)
        file.file.delete()

        val journal = journalOf(testEnvelope(1), testEnvelope(2))
        assertSame(journal, assertIs<SyncJournalWrite.Written>(file.write(journal, 1_000)).journal)
        assertTrue(file.exists())
        assertEquals(journal, s.journalFile().load().loadedJournal)
        assertEquals(journal, SyncJournalFile.decode(assertIs<FileRead.Bytes>(file.read())).loadedJournal)
        assertEquals(emptyList(), entriesOf(s.tmp), "a staged temporary file survived")
    }

    @Test
    fun aWriteThatIsNotDurableIsNotPublished() = sandbox("journal-failed") { s ->
        val old = journalOf(testEnvelope(1))
        s.journalFile().write(old, 1_000)
        val io = FaultInjectingIo().apply { fail = { _, _ -> true } }
        assertIs<SyncJournalWrite.Failed>(s.journalFile(io).write(journalOf(testEnvelope(2)), 1_000))
        val unencodable = SyncJournal(mapOf(testId(1) to Entry(testEnvelope(1), null, 0)))
        assertIs<SyncJournalWrite.NotEncodable>(s.journalFile().write(unencodable, 1_000))
        assertEquals(old, s.journalFile().load().loadedJournal)
    }

    @Test
    fun aWriteWaitsForTheGuardAndReportsBusy() = sandbox("journal-busy") { s ->
        val held = s.locations.guard.acquire(1_000)!!
        held.use {
            assertSame(SyncJournalWrite.Busy, s.journalFile().write(SyncJournal.EMPTY, 20))
            assertIs<SyncJournalWrite.Written>(s.journalFile().writeWhileHolding(held, SyncJournal.EMPTY))
        }
        assertFailsWith<IllegalArgumentException> { s.journalFile().writeWhileHolding(held, SyncJournal.EMPTY) }
    }

    @Test
    fun aCrashAroundTheWriteLeavesTheOldOrTheNewJournal() = sandbox("journal-crash") { s ->
        val old = journalOf(testEnvelope(1))
        val new = old.reject(listOf(testId(1)))
        for (after in listOf(false, true)) {
            s.journalFile().write(old, 1_000)
            val io = FaultInjectingIo().apply { if (after) crashAfter = 1 else crashBefore = 1 }
            assertFailsWith<SimulatedCrash> { s.journalFile(io).write(new, 1_000) }
            assertFalse(s.locations.guard.isHeld)
            assertEquals(if (after) new else old, s.journalFile().load().loadedJournal)
            assertEquals(emptyList(), entriesOf(s.tmp))
        }
    }

    /** One instance remembers encoded envelopes between writes; what it writes must not depend on that. */
    @Test
    fun successiveWritesOfOneInstanceStoreExactlyTheirJournal() = sandbox("journal-successive") { s ->
        val file = s.journalFile()
        var journal = SyncJournal.EMPTY
        for (round in 1..6) {
            journal = journal.reconcile(
                (1..round * 3).associate { testId(it) to testEnvelope(it, "round ${if (it % 2 == 0) round else 0}", 1_000L * round + it) },
                SyncBase.EMPTY, DEVICE_A, time(round.toDouble()),
            )
            if (round % 2 == 0) journal = journal.markOffered(journal.pending(SyncBase.EMPTY))
            if (round == 5) journal = journal.reject(journal.entries.keys)
            assertIs<SyncJournalWrite.Written>(file.write(journal, 1_000))
            assertContentEquals(SyncJournalCodec.encode(journal), Files.readAllBytes(file.file.toPath()))
        }
    }

    /** `rollbackCrashAfterJournalRestoreKeepsIntentAndLooksStructurallyValid` (SyncEngineJournalSafetyTests). */
    @Test
    fun rollbackCrashAfterJournalRestoreKeepsIntent() = sandbox("journal-rollback") { s ->
        val conflict = SecureConflict()
        val offered = conflict.secure(200, DEVICE_A, "offered")
        val desired = conflict.secure(300, DEVICE_A, "newer desired")
        val original = SyncJournal(mapOf(conflict.sourceId to Entry(desired, Offered(offered, 1), 2)))
        s.journalFile().write(original, 1_000)
        val restored = s.journalFile().load().loadedJournal!!
        assertEquals(original, restored)
        assertEquals(listOf(offered), restored.pending(SyncBase(journalEstablished = true)), "against a base that was already pruned")
    }

    // The quarantine folder

    @Test
    fun anUnreadableRecordIsKeptUnderItsUppercaseId() = sandbox("journal-quarantine") { s ->
        val provider = s.provider()
        val quarantine = QuarantinedRecords(s.locations, provider)
        val id = UUID.fromString("abcdef12-1212-4212-8212-abcdef121212")
        val blob = byteArrayOf(0, 1, -1, 127)
        provider.quarantineFolder.delete()
        assertNull(quarantine.store(WireRecord(id, "rev", false, blob)))
        val file = java.io.File(provider.quarantineFolder, "ABCDEF12-1212-4212-8212-ABCDEF121212.blob")
        assertEquals(listOf(file.name), entriesOf(provider.quarantineFolder))
        assertContentEquals(blob, Files.readAllBytes(file.toPath()))
        assertNull(quarantine.store(WireRecord(id, "later", true, byteArrayOf(9))))
        assertContentEquals(byteArrayOf(9), Files.readAllBytes(file.toPath()), "the latest generation")
        val failing = QuarantinedRecords(s.locations, provider, FaultInjectingIo().apply { fail = { _, _ -> true } })
        assertNotNull(failing.store(WireRecord(id, "rev", false, blob)))
    }

    // Size

    /** Prints its numbers; the bounds are generous on purpose. */
    @Test
    fun aLibraryOfTenThousandRecordsReconcilesQuickly() {
        val count = 10_000
        fun envelope(index: Int, body: String = "with some text", wall: Long = 0): SyncEnvelope = SyncEnvelope.plain(
            Snippet(
                id = UUID(0x0123_4567_89AB_4CDEL, Long.MIN_VALUE or index.toLong()), name = "Snippet number $index", keyword = "kw$index",
                content = "A realistic body for snippet $index, $body.\nSecond line ✅", tags = listOf("Work", "Tag ${index % 17}"),
                createdAt = 700_000_000.0 + index, updatedAt = 700_100_000.5 + index,
            ),
            Hlc.of(1_785_312_000_000 + index + wall, index % 3, "a1b2c3d4"), "a1b2c3d4",
        )
        fun millis(block: () -> Unit): Double {
            val times = List(7) { System.nanoTime().let { start -> block(); (System.nanoTime() - start) / 1e6 } }
            return times.sorted()[3]
        }

        val library = (0 until count).associate { index -> envelope(index).let { it.id to it } }
        val confirmed = SyncBase.EMPTY.recordingConfirmed(library.values.map { SyncBase.Confirmation(it, version("blob-${it.id}")) })
        // As a projection returns them: other instances with the same content.
        val changed = HashMap((0 until count).associate { index -> envelope(index).let { it.id to it } })
        for (index in 0 until 10) envelope(index * 1_000 + 7, "edited", 1_000_000).let { changed[it.id] = it }

        var journal = SyncJournal.EMPTY
        val reconcile = millis { journal = SyncJournal.EMPTY.reconcile(changed, confirmed, DEVICE_A, time(1.0)) }
        assertEquals(10, journal.entries.size)
        val dependencies = millis { SyncJournal.EMPTY.reconcileDependencies(changed, confirmed) }
        val pending = millis { assertEquals(10, journal.pending(confirmed).size) }
        val knowledge = millis { journal.projectionKnowledge(confirmed) }

        var everything = SyncJournal.EMPTY
        val reset = millis { everything = SyncJournal.EMPTY.prepareForAccountChange(library, confirmed, DEVICE_A, time(1.0)) }
        val offer = millis { everything.markOffered(everything.pending(SyncBase.EMPTY)) }
        everything = everything.markOffered(everything.pending(SyncBase.EMPTY))
        var bytes = ByteArray(0)
        val encode = millis { bytes = SyncJournalCodec.encode(everything) }
        val known = SyncJournalCodec.EncodedEnvelopes().also { SyncJournalCodec.encode(everything, it) }
        val encodeAgain = millis { SyncJournalCodec.encode(everything, SyncJournalCodec.EncodedEnvelopes(known)) }
        val decode = millis { SyncJournalCodec.decode(bytes) }
        val small = millis { SyncJournalCodec.encode(journal) }
        println(
            "SyncJournal, $count records with 10 changes: reconcile %.1f ms, reconcileDependencies %.1f, pending %.2f, projectionKnowledge %.1f, encode %.2f\n"
                .format(reconcile, dependencies, pending, knowledge, small) +
                "SyncJournal, $count pending offers (${bytes.size / 1024} KiB): account reset %.0f ms, pending+markOffered %.0f, encode %.0f (again %.0f), decode %.0f"
                    .format(reset, offer, encode, encodeAgain, decode),
        )
        assertTrue(reconcile < 5_000 && encode < 20_000 && decode < 20_000, "pathologically slow")
    }
}
