package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncCursor
import org.junit.Test
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `SyncEngineJournalSafetyTests.swift`: the pair `base.json` and `journal.json` at start and in
 * a recovery. (Its decoding tests are `SyncBaseCodecTest` and `SyncJournalCodecTest`.)
 */
class SyncJournalSafetyTest {

    private class Launch(val transport: InMemoryTransport, val device: TestDevice<ValueLibrary>) {
        fun assertNoTransportCalls() {
            assertTrue(transport.submittedBatches.isEmpty())
            assertEquals(0, transport.fetchAttempts)
        }
    }

    private fun EngineTestScope.launch(journal: ByteArray? = null, base: ByteArray? = null): Launch {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        journal?.let { device.disk.put(device.provider.journalFile, it) }
        base?.let { device.disk.put(device.provider.baseFile, it) }
        return Launch(transport, device)
    }

    @Test fun firstFreshEngineRoundDurablyEstablishesJournalMarker() = engineTest {
        val h = launch()
        assertIdle(h.device.engine().sync())
        assertTrue(h.device.base.journalEstablished)
        assertTrue(h.device.hasJournal)
        assertEquals(listOf("write:base.json", "write:journal.json", "write:base.json"), h.device.disk.log.take(3))
    }

    /** The process died between the two files of the very first round. */
    @Test fun aBaseThatNeverSawAJournalIsAFirstRun() = engineTest {
        val h = launch()
        h.device.base = SyncBase.EMPTY
        val engine = h.device.engine()
        assertEquals(SyncEngineState.Disabled, engine.state.value)
        assertIdle(engine.sync())
        assertTrue(h.device.base.journalEstablished)
    }

    @Test fun markedBaseWithMissingJournalHaltsUntilExplicitRecovery() {
        for (restoresJournal in listOf(true, false)) engineTest {
            val h = launch()
            h.device.base = SyncBase(journalEstablished = true)
            val engine = h.device.engine()
            assertHalted(engine.state.value, HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.JOURNAL_MISSING)
            engine.sync()
            assertTrue(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted, "looking again does not invent a journal")
            h.assertNoTransportCalls()
            assertNull(h.device.halt, "the files say it themselves at every launch")

            if (restoresJournal) h.device.journal = SyncJournal.EMPTY else h.device.disk.remove(h.device.provider.baseFile)
            assertFalse(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted)
            engine.sync()
            assertEquals(1, h.transport.fetchAttempts)
        }
    }

    @Test fun repairedBaseCannotMakeResumeForgetThatJournalIsMissing() = engineTest {
        val h = launch(base = "{\"schemaVersion\":7}".toByteArray())
        val engine = h.device.engine()
        assertHalted(engine.state.value, HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.BASE_UNREADABLE)
        h.device.base = SyncBase(cursor = SyncCursor("19"), journalEstablished = true)
        assertHalted(
            engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN), HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.JOURNAL_MISSING,
        )
        assertFalse(h.device.hasJournal)
        engine.sync()
        h.assertNoTransportCalls()
    }

    @Test fun existingCorruptJournalHaltsAndOnlyItsRemovalAllowsSync() = engineTest {
        val damaged = "{not-json".toByteArray()
        val h = launch(journal = damaged)
        val engine = h.device.engine()
        assertHalted(engine.state.value, HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.JOURNAL_UNREADABLE)
        assertTrue(engine.sync().isHalted)
        assertTrue(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted)
        assertContentEquals(damaged, h.device.disk.bytes(h.device.provider.journalFile))
        h.assertNoTransportCalls()

        h.device.disk.remove(h.device.provider.journalFile)
        assertFalse(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted)
        engine.sync()
        assertEquals(1, h.transport.fetchAttempts)
    }

    @Test fun resumeCannotBypassOrOverwriteFutureJournal() = engineTest {
        val future = "{\"schemaVersion\":6,\"entries\":{\"future\":true}}".toByteArray()
        val h = launch(journal = future)
        val engine = h.device.engine()
        assertHalted(engine.state.value, HaltReason.SCHEMA_TOO_NEW, SyncHaltCode.JOURNAL_SCHEMA_UNSUPPORTED)
        assertNull(engine.recoveryAction)
        assertTrue(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted)
        engine.sync()
        h.assertNoTransportCalls()
        assertContentEquals(future, h.device.disk.bytes(h.device.provider.journalFile))
    }

    @Test fun existingJournalWithUnavailableBaseHaltsBeforeTransport() {
        for (isMissing in listOf(true, false)) engineTest {
            val first = valueDevice()
            first.library.put(envelope(UUID.randomUUID(), "fixed"))
            assertIdle(first.engine().sync())
            val journal = first.disk.bytes(first.provider.journalFile)!!

            val h = launch(journal, if (isMissing) null else "{}".toByteArray())
            val engine = h.device.engine()
            assertHalted(
                engine.state.value, HaltReason.LOCAL_LIBRARY_QUARANTINED, if (isMissing) SyncHaltCode.BASE_MISSING else SyncHaltCode.BASE_UNREADABLE,
            )
            engine.sync()
            h.assertNoTransportCalls()
            assertContentEquals(journal, h.device.disk.bytes(h.device.provider.journalFile))
        }
    }

    @Test fun rollbackCrashAfterJournalRestoreKeepsIntentAndLooksStructurallyValid() = engineTest {
        val h = launch()
        val id = UUID.randomUUID()
        val offered = envelope(id, "offered", ms = 200)
        val desired = envelope(id, "newer desired", ms = 300)
        h.device.base = SyncBase(journalEstablished = true)
        h.device.journal = SyncJournal(mapOf(id to SyncJournal.Entry(desired, SyncJournal.Offered(offered, 1), 2)))
        h.device.library.put(desired)
        val engine = h.device.engine()
        assertFalse(engine.state.value.isHalted)
        assertNull(engine.confirmedBase.envelope(id))
        repeat(2) { assertIdle(engine.sync()) }
        assertEquals(listOf(offered, desired), h.transport.submitted().flatten())
    }
}
