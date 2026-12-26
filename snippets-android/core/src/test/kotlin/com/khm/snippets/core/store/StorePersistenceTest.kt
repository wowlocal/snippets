package com.khm.snippets.core.store

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.LibraryQuarantineMarker
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncStateFile
import com.khm.snippets.core.state.entriesOf
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Saving, failing to save, recovery files and quarantine:
 * `SnippetStorePersistenceTests.swift` and the store half of `SyncSnapshotDurabilityTests.swift`.
 *
 * Its two tests of a queued completion applied twice, or of a stale one replacing a newer
 * observation, have no counterpart: here one lock covers a write and what the store learns
 * from it.
 */
class StorePersistenceTest {

    /** A gate the first write of `snippets.json` waits behind. */
    private class Gate(io: ProcessIo) {
        private val started = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val writes = AtomicInteger()

        init {
            io.beforeWrite = { file ->
                if (file.name == "snippets.json" && writes.incrementAndGet() == 1) {
                    started.countDown()
                    released.await()
                }
            }
        }

        val hasStarted: Boolean get() = started.count == 0L
        fun release() = released.countDown()
    }

    @Test fun aBurstOfEditsIsOneWriteAndTypingCannotPostponeItForEver() = storeTest(
        "coalesce", StoreFixture.QUICK.copy(saveDelayMillis = 40, maximumSaveDelayMillis = 200),
    ) { f ->
        f.seed(plain(1))
        val io = ProcessIo()
        val store = f.opened(io)
        repeat(100) { store.update(plain(1).id, SnippetChanges(content = "text $it")).value() }
        eventually("the edits are saved") { !store.hasUnsavedChanges }
        assertTrue(io.libraryWrites.get() <= 3, "${io.libraryWrites.get()} writes")
        assertEquals("text 99", f.disk().single().content)

        val before = io.libraryWrites.get()
        val typing = launch {
            var index = 0
            while (true) {
                store.update(plain(1).id, SnippetChanges(content = "typing ${index++}"))
                kotlinx.coroutines.delay(5)
            }
        }
        eventually("something is saved while the user still types") { io.libraryWrites.get() > before }
        typing.cancel()
    }

    @Test fun aSlowWriteDoesNotHoldBackEditsAndTheFlushCoversThem() = storeTest("slow") { f ->
        f.seed(plain(1))
        val io = ProcessIo()
        val gate = Gate(io)
        val store = f.opened(io)
        store.update(plain(1).id, SnippetChanges(content = "request snapshot")).value()
        eventually("the write has started") { gate.hasStarted }
        store.update(plain(1).id, SnippetChanges(content = "newest")).value()
        assertEquals("newest", store.ordinary.single().content)
        assertEquals("body 1", f.disk().single().content)
        val flush = async { store.flush() }
        gate.release()
        assertEquals(StoreResult.Success(Unit), flush.await())
        assertEquals("newest", f.disk().single().content)
    }

    /** `testFlushDrainsInFlightWriteAndPreservesNewerEditForeignEditAndDelete` */
    @Test fun aStrangersWriteIsMergedWithTheNewestEdit() = storeTest("foreign") { f ->
        val first = plain(1)
        val second = plain(2)
        val deleted = plain(3)
        f.seed(first, second, deleted)
        val io = ProcessIo()
        val gate = Gate(io)
        val store = f.opened(io)
        val delegate = RecordingDelegate()
        store.update(first.id, SnippetChanges(content = "request snapshot")).value()
        eventually("the write has started") { gate.hasStarted }
        store.update(first.id, SnippetChanges(content = "newest local")).value()
        store.syncDelegate = delegate
        gate.release()
        eventually("saved") { !store.hasUnsavedChanges }

        // Something that does not know the guard. It leaves `first` as it was on disk.
        val foreign = second.copy(name = "Second from outside", updatedAt = second.updatedAt + 20)
        f.seed(f.disk().single { it.id == first.id }, foreign)
        store.update(first.id, SnippetChanges(content = "after")).value()
        store.saved()

        for (library in listOf(f.disk(), store.ordinary)) {
            assertEquals(mapOf(first.id to "after", second.id to "body 2"), library.associate { it.id to it.content })
            assertEquals("Second from outside", library.single { it.id == second.id }.name)
        }
        assertTrue("changed:EXTERNAL" in delegate.events)
        assertTrue(store.undo().value())
        assertEquals("newest local", store.snippet(first.id)?.content)
        assertEquals("Second from outside", store.snippet(second.id)?.name, "undo takes back my edit, not theirs")
    }

    @Test fun aVanishedFileIsWrittenAgainInFull() = storeTest("vanished") { f ->
        f.seed(plain(1), plain(2))
        val store = f.opened()
        Files.delete(f.sandbox.library.toPath())
        store.reloadAfterExternalWrite()
        assertEquals(2, store.ordinary.size, "a missing file does not say that everything was deleted")
        store.setPinned(plain(1).id, true).value()
        store.saved()
        assertEquals(2, f.disk().size)
    }

    /** `testBusyFailureRetriesAndEventuallyPersists` */
    @Test fun aFailedWriteIsTriedAgainUntilItWorks() = storeTest("retry") { f ->
        f.seed(plain(1))
        val io = ProcessIo()
        val attempts = AtomicInteger()
        io.beforeWrite = { if (it.name == "snippets.json" && attempts.incrementAndGet() <= 5) throw IOException("full") }
        val store = f.opened(io)
        store.update(plain(1).id, SnippetChanges(content = "after retry")).value()
        eventually("the edit is saved") { f.disk().single().content == "after retry" }
        eventually("the failure is taken back") { store.state.value.writeFailure == null }
        assertTrue(f.backups("unsaved-").isEmpty(), "nobody asked for a flush")
    }

    @Test fun aBusyLibraryIsAHiccupOnceAndAFailureTwice() = storeTest("busy", StoreFixture.PATIENT.copy(lockTimeoutMillis = 1)) { f ->
        f.seed(plain(1))
        val store = f.opened()
        val held = assertNotNull(f.sandbox.locations.guard.acquire(1_000))
        store.setPinned(plain(1).id, true).value()
        assertIs<StoreFailure.WriteFailed>(store.readForSync { }.reason())
        assertEquals(WriteFailure.Cause.BUSY, store.state.value.writeFailure?.cause)
        assertTrue(assertNotNull(store.state.value.writeFailure).consecutive >= 2)
        val revision = store.state.value.revision
        held.close()
        store.saved()
        assertNull(store.state.value.writeFailure)
        assertEquals(revision, store.state.value.revision, "the library itself did not change")
    }

    /**
     * The atomic write can fail after its rename, when the directory cannot be forced.
     * What is on disk is then this store's own text, not a stranger's.
     */
    @Test fun aWriteThatFailedAfterItLandedIsNotAConflictWithItself() = storeTest("late-failure", StoreFixture.PATIENT) { f ->
        f.seed(plain(1))
        val io = ProcessIo()
        val store = f.opened(io)
        val lateFailures = AtomicInteger()
        io.afterWrite = {
            if (it.name == "snippets.json") {
                lateFailures.incrementAndGet()
                throw IOException("the directory was not forced")
            }
        }
        store.update(plain(1).id, SnippetChanges(content = "first")).value()
        store.setPinned(plain(1).id, true).value()
        eventually("the write landed and failed") { lateFailures.get() == 1 }
        io.afterWrite = {}
        assertEquals("first", f.disk().single().content)
        assertTrue(store.hasUnsavedChanges)
        store.update(plain(1).id, SnippetChanges(content = "second")).value()
        store.saved()
        assertEquals(listOf("second"), f.disk().map { it.content })
        assertEquals(f.disk(), store.ordinary)
    }

    // Recovery files

    /** `testFlushFallsBackToRecoveryFileAfterThreeBusyAttempts`, and what Swift never does: reading it back. */
    @Test fun aFailedFlushSetsTheLibraryAsideForTheNextLaunch() = storeTest("rescue", StoreFixture.PATIENT) { f ->
        f.seed(plain(1), plain(2))
        val io = ProcessIo()
        val attempts = AtomicInteger()
        io.beforeWrite = { if (it.name == "snippets.json") { attempts.incrementAndGet(); throw IOException("full") } }
        val store = f.opened(io)
        store.update(plain(1).id, SnippetChanges(content = "recover me")).value()
        val failure = assertIs<StoreFailure.WriteFailed>(store.flush().reason()).failure
        assertEquals(3, attempts.get())
        assertTrue(failure.isSetAside)
        assertEquals(failure, store.state.value.writeFailure)
        assertEquals("recover me", store.snippet(plain(1).id)?.content, "the edit stays in memory")
        assertEquals("body 1", f.disk().first().content)

        store.delete(plain(2).id).value()
        store.flush()
        assertEquals(1, f.backups("unsaved-").size, "one file per process, replaced")
        assertTrue(store.unsavedCopies().isEmpty(), "it is not offered to the process that still has the edits")

        // The process ends; the next one finds the copy and makes it the library, deletion included.
        val next = f.opened()
        assertEquals(2, next.ordinary.size)
        val delegate = RecordingDelegate()
        next.syncDelegate = delegate
        val copy = next.unsavedCopies().single()
        assertEquals(1, copy.snippets.size)
        next.restoreUnsaved(copy).value()
        assertEquals(listOf("recover me"), next.ordinary.map { it.content })
        assertEquals(next.ordinary, f.disk())
        assertEquals(setOf(plain(2).id), delegate.deleted.toSet(), "sync learns that the user meant the deletion")
        assertTrue(f.backups("unsaved-").isEmpty())
        assertTrue(next.unsavedCopies().isEmpty())
        assertTrue(next.undo().value(), "it is one step")
        assertEquals(2, next.ordinary.size)
    }

    @Test fun aLaterWriteMakesTheRecoveryFileObsolete() = storeTest("rescue-obsolete", StoreFixture.PATIENT) { f ->
        f.seed(plain(1))
        val io = ProcessIo()
        io.beforeWrite = { if (it.name == "snippets.json") throw IOException("full") }
        val store = f.opened(io)
        store.update(plain(1).id, SnippetChanges(content = "edited")).value()
        store.flush().reason()
        assertEquals(1, f.backups("unsaved-").size)
        io.beforeWrite = {}
        store.saved()
        assertTrue(f.backups("unsaved-").isEmpty())
        assertNull(store.state.value.writeFailure)
        assertTrue(f.opened().unsavedCopies().isEmpty())
    }

    /** The library moved on without the copy: nothing is deleted, and both bodies of a snippet survive. */
    @Test fun aRecoveryFileOfAnotherLibraryIsMergedWithoutLoss() = storeTest("rescue-merge", StoreFixture.PATIENT) { f ->
        f.seed(plain(1), plain(2), plain(3))
        val io = ProcessIo()
        io.beforeWrite = { if (it.name == "snippets.json") throw IOException("full") }
        val store = f.opened(io)
        store.update(plain(1).id, SnippetChanges(content = "unsaved text")).value()
        store.delete(plain(2).id).value()
        val added = store.create(name = "unsaved snippet").value()
        store.flush().reason()

        val next = f.opened()
        next.update(plain(1).id, SnippetChanges(content = "later text")).value()
        next.saved()
        next.restoreUnsaved(next.unsavedCopies().single()).value()
        val bodies = next.ordinary.map { it.content }
        assertTrue("unsaved text" in bodies && "later text" in bodies, "$bodies")
        assertNotNull(next.snippet(added))
        assertNotNull(next.snippet(plain(2).id), "over another library a missing snippet proves nothing")
        assertEquals(next.ordinary, f.disk())
    }

    @Test fun aRecoveryFileCanBeDeclinedAndDamagedOnesStay() = storeTest("rescue-discard", StoreFixture.PATIENT) { f ->
        f.seed(plain(1))
        val backups = f.sandbox.locations.backupsFolder
        File(backups, "unsaved-20260101-000000-0123456789abcdef.json").writeBytes(SnippetLibraryCodec.encode(listOf(plain(9))))
        File(backups, "unsaved-20260101-000001-0123456789abcdef.json").writeText("damaged")
        File(backups, "unsaved-20260101-000002-0123456789abcdef.json").writeBytes(SnippetLibraryCodec.encode(listOf(plain(1))))
        val store = f.opened()
        val copy = store.unsavedCopies().single()
        assertEquals(listOf(plain(9)), copy.snippets)
        assertEquals(2, f.backups("unsaved-").size, "the one with nothing new is gone")
        store.discardUnsaved(copy)
        assertTrue(store.unsavedCopies().isEmpty())
        assertEquals(listOf("damaged"), f.backups("unsaved-").map { it.readText() })
        assertEquals(listOf(plain(1)), store.ordinary)
    }

    /** A disk that takes nothing at all: the answer says so, and the edits stay in memory. */
    @Test fun aFlushThatCannotEvenSetAsideSaysSo() = storeTest("rescue-fails", StoreFixture.PATIENT) { f ->
        f.seed(plain(1))
        val io = ProcessIo()
        val store = f.opened(io)
        io.beforeWrite = { throw IOException("full") }
        store.update(plain(1).id, SnippetChanges(content = "edited")).value()
        assertFalse(assertIs<StoreFailure.WriteFailed>(store.flush().reason()).failure.isSetAside)
        io.beforeWrite = {}
        store.saved()
        assertEquals("edited", f.disk().single().content)
    }

    // Sync may only describe what is durable: `SyncSnapshotDurabilityTests.swift`

    /** `testPendingEditIsDurableBeforeJournalOfferAndSurvivesCrashRestart`, the store's part. */
    @Test fun aPendingEditIsDurableBeforeSyncReads() = storeTest("sync-durable", StoreFixture.PATIENT) { f ->
        f.seed(plain(1, content = "disk A"))
        val store = f.opened()
        store.update(plain(1).id, SnippetChanges(content = "offered B")).value()
        assertEquals("disk A", f.disk().single().content, "the edit is still waiting")
        val (seen, onDisk) = store.readForSync { it.snippets to f.disk() }.value()
        assertEquals("offered B", onDisk.single().content)
        assertEquals(onDisk, seen)
    }

    /** `testPrimaryWriteFailureStopsBeforeJournalMetadataOrTransportAndCreatesNoRescue` */
    @Test fun syncReadsNothingWhenTheEditCannotBeSaved() = storeTest("sync-refused", StoreFixture.PATIENT) { f ->
        f.seed(plain(1, content = "disk A"))
        val io = ProcessIo()
        val attempts = AtomicInteger()
        io.beforeWrite = { if (it.name == "snippets.json") { attempts.incrementAndGet(); throw IOException("full") } }
        val store = f.opened(io)
        store.update(plain(1).id, SnippetChanges(content = "must not be offered B")).value()
        assertIs<StoreFailure.WriteFailed>(store.readForSync { error("must not run") }.reason())
        assertEquals(3, attempts.get())
        assertIs<StoreFailure.WriteFailed>(store.changeOnDisk(ChangeOrigin.REMOTE_SYNC) { error("must not run") }.reason())
        assertTrue(f.backups("unsaved-").isEmpty(), "a recovery file is not durability for sync")
        assertEquals("disk A", f.disk().single().content)
    }

    /** `testSynchronousChangeObserverCannotProjectBeforeDirtyOwnershipIsPublished` */
    @Test fun aRoundStartedFromTheChangeItselfSeesTheChange() = storeTest("observer", StoreFixture.PATIENT) { f ->
        f.seed(plain(1, content = "disk A"))
        val store = f.opened()
        val scope = this
        var round: kotlinx.coroutines.Deferred<String>? = null
        store.syncDelegate = object : StoreSyncDelegate {
            override fun libraryDidChange(origin: ChangeOrigin) {
                if (round == null) round = scope.async { store.readForSync { f.disk().single().content }.value() }
            }
            override fun userDidDeleteSnippets(ids: Set<java.util.UUID>) = Unit
            override fun userDidRestoreSnippets(ids: Set<java.util.UUID>) = Unit
        }
        store.update(plain(1).id, SnippetChanges(content = "observer B")).value()
        assertEquals("observer B", assertNotNull(round).await())
    }

    // Quarantine

    /** `testUnreadablePrimaryIsDurablyQuarantinedBeforeItCanLookEmpty` */
    @Test fun anUnreadableLibraryIsQuarantinedBeforeItCanLookEmpty() = storeTest("quarantine") { f ->
        f.damage()
        val store = f.opened()
        assertEquals(LibraryPhase.QUARANTINED, store.state.value.phase)
        assertTrue(store.ordinary.isEmpty())
        assertFalse(f.sandbox.library.exists())
        assertEquals(1, entriesOf(f.sandbox.locations.root).count { it.startsWith("snippets.json.corrupt-") })
        val halt = assertNotNull(SyncStateFile(f.sandbox.locations).load().loadedState?.halt)
        assertEquals(HaltReason.LOCAL_LIBRARY_QUARANTINED, halt.reason)
        assertEquals(RecoveryContext.LocalLibraryQuarantine, halt.recoveryContext)
        assertTrue(LibraryQuarantineMarker(f.sandbox.locations).exists())

        assertEquals(LibraryPhase.QUARANTINED, f.opened().state.value.phase, "a relaunch does not start an empty library")
        assertFalse(f.sandbox.library.exists())

        f.seed(plain(1))
        val restored = f.opened()
        assertEquals(LibraryPhase.QUARANTINED, restored.state.value.phase, "a readable candidate still needs its review")
        assertEquals(listOf(plain(1)), restored.ordinary)
        assertEquals(halt, SyncStateFile(f.sandbox.locations).load().loadedState?.halt)
    }

    /** `testIndependentQuarantineMarkerFailsClosedWhenStateIsLostOrCorrupt` */
    @Test fun theQuarantineSurvivesTheLossOfTheSyncState() = storeTest("marker") { f ->
        f.damage()
        f.opened()
        Files.delete(f.sandbox.stateFile.toPath())
        assertEquals(LibraryPhase.QUARANTINED, f.opened().state.value.phase)
        Files.write(f.sandbox.stateFile.toPath(), "{not-state".toByteArray())
        assertEquals(LibraryPhase.QUARANTINED, f.opened().state.value.phase)
        assertFalse(f.sandbox.library.exists())
    }

    /** `testIOSConfigurationDoesNotSeedStarterContentAfterCorruptFileRecovery`; a Raycast export is no library either. */
    @Test fun aRaycastExportInPlaceOfTheLibraryIsQuarantinedNotOpened() = storeTest("raycast-library") { f ->
        Files.write(f.sandbox.library.toPath(), """[{"name":"n","text":"t"}]""".toByteArray())
        val store = f.opened()
        assertEquals(LibraryPhase.QUARANTINED, store.state.value.phase)
        assertTrue(store.ordinary.isEmpty())
        val kept = entriesOf(f.sandbox.locations.root).single { it.startsWith("snippets.json.corrupt-") }
        assertTrue(File(f.sandbox.locations.root, kept).readText().contains("\"text\""))
    }

    /** `testQuarantineBlocksOrdinaryImportAndAllowsOnlyExplicitFullFileRecovery` */
    @Test fun aQuarantineAllowsOnlyTheExplicitRecovery() = storeTest("recovery") { f ->
        val original = plain(1)
        f.seed(original)
        val marker = LibraryQuarantineMarker(f.sandbox.locations)
        marker.write()
        val store = f.opened()
        assertEquals(listOf(original), store.ordinary)
        val refused: List<StoreResult<*>> = listOf(
            store.create(name = "Blocked"), store.update(original.id, SnippetChanges(content = "must not land")),
            store.delete(original.id), store.setPinned(original.id, true), store.setEnabled(original.id, false),
            store.toggleTag(original.id, "t"), store.duplicate(original.id), store.undo(), store.redo(),
            store.exportableSnippets(), store.importSnippets(listOf(plain(2))), store.previewImport(listOf(plain(2))),
            store.shareLink(original.id), store.reviewLink("snippets://new?name=x"),
            store.changeOnDisk(ChangeOrigin.REMOTE_SYNC) { error("must not run") }, store.readForSync { error("must not run") },
        )
        assertTrue(refused.all { it == StoreResult.Failure(StoreFailure.RecoveryRequired) }, "$refused")
        assertFalse(store.discardBlankDraft(original.id))
        assertEquals(listOf(original), store.readForSync(inReview = true) { it.snippets }.value(), "Check Again may read it")

        val replacement = plain(7, name = "Recovery", content = "candidate")
        assertEquals(1, store.checkRecoveryCandidate(listOf(replacement)).value())
        assertEquals(listOf(original), store.ordinary)
        assertEquals(1, store.replaceQuarantinedLibrary(listOf(replacement)).value())
        assertEquals(listOf(replacement), f.disk())
        assertEquals(StoreFailure.RecoveryRequired, store.create().reason(), "Check Again owns the unlock")
        assertTrue(entriesOf(f.sandbox.locations.root).any { it.startsWith("snippets.json.recovery-preserved-") })

        assertTrue(store.adoptRecoveredLibrary())
        assertFalse(store.finishRecovery(), "not while the marker exists")
        assertEquals(LibraryPhase.QUARANTINED, store.state.value.phase)
        marker.removeDurably()
        assertTrue(store.finishRecovery())
        store.create(name = "Editable after commit").value()
        store.saved()
        assertEquals(2, f.disk().size)
        assertEquals(StoreFailure.RecoveryNotRequired, store.replaceQuarantinedLibrary(emptyList()).reason())
        assertEquals(StoreFailure.RecoveryNotRequired, store.checkRecoveryCandidate(emptyList()).reason())
    }

    /** `testExplicitCompleteRecoveryMayAuthoritativelyRestoreAnEmptyLibrary` */
    @Test fun aRecoveryMayRestoreAnEmptyLibrary() = storeTest("recovery-empty") { f ->
        f.seed(plain(1))
        LibraryQuarantineMarker(f.sandbox.locations).write()
        val store = f.opened()
        assertEquals(0, store.checkRecoveryCandidate(emptyList()).value())
        assertEquals(0, store.replaceQuarantinedLibrary(emptyList()).value())
        assertTrue(f.sandbox.library.exists() && f.disk().isEmpty())
        assertTrue(store.ordinary.isEmpty())
        assertTrue(store.isLibraryQuarantined)
    }

    /** A library put back by hand while the app runs is found by Check Again. */
    @Test fun aRestoredFileIsAdoptedWithoutARelaunch() = storeTest("restored-file") { f ->
        f.damage()
        val store = f.opened()
        assertFalse(store.adoptRecoveredLibrary(), "there is nothing yet")
        f.damage()
        assertFalse(store.adoptRecoveredLibrary())
        f.seed(plain(1))
        assertTrue(store.adoptRecoveredLibrary())
        assertEquals(listOf(plain(1)), store.ordinary)
        assertTrue(store.isLibraryQuarantined)
    }

    private fun StoreFixture.keptAside() = entriesOf(sandbox.locations.root).filter { it.startsWith("snippets.json.") }
        .map { File(sandbox.locations.root, it).readText() }

    /** The marker without a file: the library is gone. */
    private suspend fun StoreFixture.openedWithoutItsFile(): LibraryStore {
        LibraryQuarantineMarker(sandbox.locations).write()
        Files.deleteIfExists(sandbox.library.toPath())
        return opened()
    }

    @Test fun aDamagedLibraryStartsEmptyAndIsKept() = storeTest("empty-damaged") { f ->
        f.damage()
        val store = f.opened()
        assertFalse(store.state.value.isMissing)
        assertEquals(LibraryStore.EmptyStart.STARTED, store.startEmptyLibrary().value())
        assertTrue(f.sandbox.library.exists() && f.disk().isEmpty())
        assertEquals(LibraryPhase.QUARANTINED, store.state.value.phase, "Check Again owns the unlock")
        assertTrue("{not-a-library" in f.keptAside())
        // Damaged once more before it was checked: that one is kept as well.
        Files.write(f.sandbox.library.toPath(), "{another".toByteArray())
        assertEquals(LibraryStore.EmptyStart.STARTED, store.startEmptyLibrary().value())
        assertTrue(f.keptAside().containsAll(listOf("{not-a-library", "{another")))
    }

    /** Whatever was there when the user was asked: what can be read now is never replaced. */
    @Test fun aLibraryThatCameBackIsNotReplacedByAnEmptyOne() = storeTest("empty-back") { f ->
        suspend fun check(store: LibraryStore) {
            f.seed(plain(1))
            val bytes = f.sandbox.library.readBytes()
            assertEquals(LibraryStore.EmptyStart.LIBRARY_IS_BACK, store.startEmptyLibrary().value())
            assertEquals(listOf(plain(1)), store.ordinary)
            assertTrue(bytes.contentEquals(f.sandbox.library.readBytes()))
            assertTrue(store.isLibraryQuarantined)
        }
        check(f.openedWithoutItsFile())
        f.damage()
        check(f.opened())
    }

    @Test fun aDamagedFileThatCameBackIsAskedAboutFirst() = storeTest("empty-damaged-back") { f ->
        val store = f.openedWithoutItsFile()
        assertTrue(store.state.value.isMissing)
        f.damage()
        assertEquals(LibraryStore.EmptyStart.DAMAGED_FILE_IS_BACK, store.startEmptyLibrary().value())
        assertEquals("{not-a-library", f.sandbox.library.readText())
        assertFalse(store.state.value.isMissing)
        assertEquals(LibraryStore.EmptyStart.STARTED, store.startEmptyLibrary().value(), "the user was told about that one")
        assertTrue("{not-a-library" in f.keptAside())
    }

    @Test fun startingEmptyIsRefusedWhenItCannotBeSavedOrIsNotNeeded() = storeTest("empty-refused") { f ->
        f.seed(plain(1))
        assertEquals(StoreFailure.RecoveryNotRequired, f.opened().startEmptyLibrary().reason())
        assertEquals(listOf(plain(1)), f.disk())
        f.damage()
        val io = ProcessIo()
        val store = f.opened(io)
        io.beforeWrite = { throw IOException("full") }
        assertIs<StoreFailure.WriteFailed>(store.startEmptyLibrary().reason())
        assertFalse(f.sandbox.library.exists())
        assertTrue(store.isLibraryQuarantined)
    }

    @Test fun aFailedRecoveryLeavesTheQuarantinedLibraryAlone() = storeTest("recovery-fails") { f ->
        f.damage()
        val io = ProcessIo()
        val store = f.opened(io)
        io.beforeWrite = { throw IOException("full") }
        assertIs<StoreFailure.WriteFailed>(store.replaceQuarantinedLibrary(listOf(plain(1))).reason())
        assertTrue(store.ordinary.isEmpty())
        assertFalse(f.sandbox.library.exists())
    }

    /** A file damaged while the app runs is never written over; the edits go to the recovery file. */
    @Test fun aLibraryDamagedUnderARunningStoreIsNotWrittenOver() = storeTest("damaged-live", StoreFixture.PATIENT) { f ->
        f.seed(plain(1))
        val store = f.opened()
        f.damage()
        store.update(plain(1).id, SnippetChanges(content = "edited")).value()
        assertEquals(WriteFailure.Cause.UNREADABLE, assertIs<StoreFailure.WriteFailed>(store.flush().reason()).failure.cause)
        assertEquals("{not-a-library", f.sandbox.library.readText())

        val next = f.opened()
        assertEquals(LibraryPhase.QUARANTINED, next.state.value.phase)
        val complete = next.unsavedCopies().single().snippets
        next.replaceQuarantinedLibrary(complete).value()
        assertEquals(listOf("edited"), next.ordinary.map { it.content }, "the whole library is recovered")
    }

    @Test fun aFileRepairedDuringTheLoadIsAdopted() = storeTest("repaired") { f ->
        f.damage()
        val io = ProcessIo()
        val reads = AtomicInteger()
        // The first-run copy, the store, and then the check under the guard.
        io.beforeRead = { if (it.name == "snippets.json" && reads.incrementAndGet() == 3) f.seed(plain(1)) }
        val store = f.opened(io)
        assertEquals(LibraryPhase.READY, store.state.value.phase)
        assertEquals(listOf(plain(1)), store.ordinary)
        store.setPinned(plain(1).id, true).value()
        store.saved()
        assertTrue(f.disk().single().isPinned)
    }
}
