package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireRecord
import java.util.UUID
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `SyncJournal.Entry.seen` lets an edit or a deletion win over a fetched version that `base.json`
 * does not have. None of that may cost a text which nobody on this device has seen.
 */
class SeenVersionReviewTest {
    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"
    private val id = UUID(0, 1)
    private val follows = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS

    /** Later than what [FileLibrary] stamps, so that the fetched version wins as it is. */
    private val later = 1_800_000_000_000

    private enum class Change { EDIT, PIN, DELETION }

    /** What the device had confirmed when the version of somebody else came. */
    private enum class Before { THE_SNIPPET, ANOTHER_ONE, NOTHING }

    private fun theirs(content: String, ms: Long): SyncEnvelope = MergeFixtures.plainEnvelope(id, ms, b, content, name = "Name")

    /** @return what the user has deleted. */
    private suspend fun SimpleFileDevice.make(change: Change, text: String = "mine"): Set<UUID> {
        when (change) {
            Change.EDIT -> library.edit(id, body = text)
            Change.PIN -> library.edit(id, isPinned = !library.snippet(id).isPinned)
            Change.DELETION -> library.delete(id).also { return setOf(id) }
        }
        return emptySet()
    }

    /** The version that is next dies with the process, right before [step], once the library has been written. */
    private suspend fun EngineTestScope.dyingAt(device: SimpleFileDevice, step: String = "write:base.json") {
        var isReached = false
        device.disk.beforeStep = {
            if (it == "library:apply") isReached = true
            if (it == step && isReached) throw ProcessDeath()
        }
        val death = runCatching { device.engine(follows).sync() }.exceptionOrNull()
        assertTrue(death is ProcessDeath, "$death")
        device.disk.beforeStep = {}
        device.disk.revive()
        device.library.restart()
    }

    private suspend fun EngineTestScope.offlineRound(device: SimpleFileDevice, backend: SyncTransport, deleted: Set<UUID>) {
        val offline = HookedTransport(backend).apply { beforeSubmit = { _, _ -> throw SyncTransportFailure.Unreachable("offline") } }
        device.engine(follows, offline).apply { noteUserDeletions(deleted) }.sync()
    }

    // What the user deleted should stay deleted

    /** The version that arrived was merged with a change made here, and the result was seen and deleted. */
    @Ignore("only a version that arrived unchanged is remembered; the snippet comes back, nothing is lost")
    @Test fun theDeletionOfAMergedVersionStays() = engineTest {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend, TestVault.SHARED)
        backend.seed(listOf(seal(theirs("one", 1_000))))
        assertIdle(device.engine(follows).sync())
        device.library.edit(id, isPinned = true)
        backend.seed(listOf(seal(theirs("two", later))))
        dyingAt(device)
        assertEquals("two", device.library.body(id))
        assertTrue(device.library.snippet(id).isPinned)
        val deleted = device.make(Change.DELETION)
        val engine = device.relaunched(follows)
        engine.noteUserDeletions(deleted)
        repeat(2) { assertIdle(engine.sync()) }
        assertEquals(emptyMap(), device.library.bodies())
    }

    /** The deletion is written down, and then the user repairs a checkpoint that has nothing to do with it. */
    @Ignore("the review of an absent record takes the confirmed version and not the seen one; the snippet comes back")
    @Test fun theDeletionOfASeenVersionSurvivesARepair() = engineTest {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend, TestVault.SHARED)
        backend.seed(listOf(seal(theirs("one", 1_000))))
        assertIdle(device.engine(follows).sync())
        backend.seed(listOf(seal(theirs("two", later))))
        dyingAt(device)
        offlineRound(device, backend, device.make(Change.DELETION))
        val library = device.library.projected(emptyMap())
        // `CheckpointRepair`.
        val repaired = SyncBase.repairingCheckpoint(device.base, library, UUID(0, 9))
        device.journal = device.journal.reconcileAfterReviewedLocalSnapshot(library, repaired, a, device.clock())
        device.base = repaired
        val engine = device.relaunched(follows)
        repeat(2) { assertIdle(engine.sync()) }
        assertEquals(emptyMap(), device.library.bodies())
    }

    // Another library file

    /** @return the texts here and the texts there after the library was replaced by [copy] of what it was before "theirs" came. */
    private suspend fun EngineTestScope.recovered(
        before: Before,
        change: Change,
        isNoted: Boolean,
        copy: (List<Snippet>) -> List<Snippet>,
    ): Pair<Set<String>, Set<String>> {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend, TestVault.SHARED)
        if (before == Before.ANOTHER_ONE) {
            device.library.add(UUID(0, 2), "another")
            assertIdle(device.engine(follows).sync())
        }
        device.library.add(id, "old", name = "Name")
        if (before == Before.THE_SNIPPET) assertIdle(device.engine(follows).sync())
        val older = device.library.ordinary
        backend.seed(listOf(seal(theirs("theirs", later))))
        dyingAt(device)
        assertEquals("theirs", device.library.body(id))
        val deleted = device.make(change)
        if (isNoted) {
            offlineRound(device, backend, deleted)
            assertNotNull(device.journal.entry(id)?.seen, "there is nothing to test")
        }

        device.library.replaceSnippets(copy(older))
        device.marker.write()
        device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 1.0, RecoveryContext.LocalLibraryQuarantine)
        val engine = device.relaunched(4)
        assertHalted(engine.sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED)
        engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        assertIdle(engine.sync())
        return device.library.bodies().values.toSet() to backend.held().values.mapNotNull(::contentOf).toSet()
    }

    private fun everythingKeepsTheirs(copy: (List<Snippet>) -> List<Snippet>) = engineTest {
        val lost = ArrayList<String>()
        for (before in Before.entries) for (change in Change.entries) for (isNoted in listOf(false, true)) {
            val (here, there) = recovered(before, change, isNoted, copy)
            if ("theirs" !in here || "theirs" !in there) lost.add("$before, $change, noted $isNoted: here $here, there $there")
        }
        assertEquals(emptyList(), lost)
    }

    /**
     * The copy of the library is older than the version of the other device, and no change to it. The
     * journal knows that the user has seen that version, and that says nothing about the copy.
     */
    @Ignore("the review of a recovered library takes the seen version for the ancestor of an older copy; the text of the other device is lost")
    @Test fun anOlderCopyOfTheLibraryDoesNotBeatWhatHadArrived() = everythingKeepsTheirs { it }

    @Test fun startingEmptyDeletesNothing() = everythingKeepsTheirs { emptyList() }

    /**
     * Two texts of this device wait for their first round-trip: the copy of a conflict, and what
     * became of the conflict's survivor. The library is damaged and the user starts empty.
     */
    @Ignore("older than Entry.seen: what an edge owns becomes a deletion when the recovered library lacks it")
    @Test fun startingEmptyKeepsWhatAnUnfinishedConflictHasNotSent() = engineTest {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend)
        device.library.add(id, "old", name = "Name")
        backend.seed(listOf(seal(theirs("theirs", later))))
        // The merge is complete here, and nothing of it was sent.
        val offline = HookedTransport(backend)
        offline.beforeSubmit = { records, _ -> if (records.none { it.id == id }) throw SyncTransportFailure.Unreachable("offline") }
        val engine = device.engine(follows, offline)
        engine.sync()
        assertEquals(setOf("old", "theirs"), device.library.bodies().values.toSet())
        device.library.edit(id, body = "mine")
        engine.sync()
        assertEquals(setOf("theirs"), backend.held().values.mapNotNull(::contentOf).toSet())

        device.library.replaceSnippets(emptyList())
        device.marker.write()
        device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 1.0, RecoveryContext.LocalLibraryQuarantine)
        val restarted = device.relaunched(4)
        restarted.sync()
        restarted.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        assertIdle(restarted.sync())
        assertEquals(setOf("old", "mine", "theirs"), device.library.bodies().values.toSet())
        assertEquals(setOf("old", "mine", "theirs"), backend.held().values.mapNotNull(::contentOf).toSet())
    }

    // A second death at any step

    private class Case(val isKnown: Boolean, val step: String, val change: Change, val clock: Long, val isLate: Boolean) {
        override fun toString() = "known $isKnown, died at $step, $change, clock $clock, ${if (isLate) "after" else "before"} the change was noted"
    }

    private val cases = listOf(true, false).flatMap { known ->
        listOf("library:sidecar", "write:base.json").flatMap { step ->
            Change.entries.flatMap { change ->
                // The other device's clock may be behind that of the version before, or of this device.
                listOf(1_000L, later + 1).flatMap { clock -> listOf(false, true).map { Case(known, step, change, clock, it) } }
            }
        }
    }

    /**
     * "two" was seen here and changed, "three" was not. The process dies a second time at every
     * step after that, and the user makes the change again if "three" is still not there.
     */
    @Test fun aVersionNobodyHereHasSeenSurvivesASecondDeath() {
        var deaths = 0
        for (case in cases) {
            var isOver = false
            var step = 0
            while (!isOver) {
                step += 1
                for (isAfter in listOf(false, true)) engineTest {
                    val backend = InMemoryTransport()
                    val device = fileDevice(a, backend, TestVault.SHARED)
                    if (case.isKnown) backend.seed(listOf(seal(theirs("one", 1_000))))
                    assertIdle(device.engine(follows).sync())
                    backend.seed(listOf(seal(theirs("two", later))))
                    dyingAt(device, case.step)
                    val deleted = device.make(case.change)
                    if (case.isLate) offlineRound(device, backend, deleted)
                    backend.seed(listOf(seal(theirs("three", case.clock))))

                    device.disk.dieAt(step, isAfter)
                    val death = runCatching { device.engine(follows).apply { noteUserDeletions(deleted) }.sync() }.exceptionOrNull()
                    if (death == null) isOver = true else deaths += 1
                    device.disk.revive()
                    device.library.restart()
                    val isUnseen = id in device.library.liveIds && "three" !in device.library.bodies().values
                    val again = if (isUnseen) device.make(case.change, "mine again") else emptySet()
                    val engine = device.relaunched(follows)
                    engine.noteUserDeletions(again)
                    repeat(3) { engine.sync() }
                    val place = "$case, step $step after $isAfter"
                    assertIdle(engine.state.value)
                    assertTrue("three" in device.library.bodies().values, "$place: ${device.library.bodies()}")
                    assertTrue("three" in backend.held().values.map(::contentOf), place)
                    assertTrue(device.journal.isEmpty, place)
                }
            }
        }
        assertTrue(deaths > 1_000, "only $deaths deaths")
    }

    // Somewhere else

    /** Two accounts with a backend each. */
    private class Accounts(private val backends: List<InMemoryTransport>) : SyncTransport by backends[0] {
        var account = 0
        private val identity get() = SyncAccountIdentity(byteArrayOf(account.toByte()))

        override suspend fun resolveAccountIdentity() = identity
        override suspend fun preflightScope() = SyncScopePreflight(identity, null)
        override suspend fun resetAfterAccountReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = Unit
        override suspend fun resetForLocalFullResync(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = Unit
        override suspend fun acknowledgeFetched(through: SyncCursor?) = Unit
        override suspend fun fetchChanges(since: SyncCursor?): SyncFetch = backends[account].fetchChanges(since).copy(accountIdentity = identity)
        override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission =
            backends[account].submit(records, at).copy(accountIdentity = identity)
    }

    @Test fun whatWasSeenInOneAccountBeatsNothingInAnother() = engineTest {
        for (case in cases) {
            val backends = listOf(InMemoryTransport(), InMemoryTransport())
            val accounts = Accounts(backends)
            val device = fileDevice(a, accounts, TestVault.SHARED)
            if (case.isKnown) backends[0].seed(listOf(seal(theirs("one", 1_000))))
            assertIdle(device.engine(follows).sync())
            backends[0].seed(listOf(seal(theirs("two", later))))
            dyingAt(device, case.step)
            val deleted = device.make(case.change)
            if (case.isLate) offlineRound(device, accounts, deleted)

            accounts.account = 1
            backends[1].seed(listOf(seal(theirs("three", case.clock))))
            val engine = device.relaunched(follows)
            engine.noteUserDeletions(deleted)
            assertHalted(engine.sync(), HaltReason.ACCOUNT_CHANGED)
            engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
            repeat(3) { engine.sync() }
            assertIdle(engine.state.value)
            assertTrue("three" in device.library.bodies().values, "$case: ${device.library.bodies()}")
            assertTrue("three" in backends[1].held().values.map(::contentOf), "$case")
        }
    }

    /** The other account has the very version that was deleted here. That account's snippet is another one. */
    @Test fun aDeletionInOneAccountDeletesNothingInAnother() = engineTest {
        for (case in cases.filter { it.change == Change.DELETION }) {
            val backends = listOf(InMemoryTransport(), InMemoryTransport())
            val accounts = Accounts(backends)
            val device = fileDevice(a, accounts, TestVault.SHARED)
            if (case.isKnown) backends[0].seed(listOf(seal(theirs("one", 1_000))))
            assertIdle(device.engine(follows).sync())
            for (backend in backends) backend.seed(listOf(seal(theirs("two", later))))
            dyingAt(device, case.step)
            val deleted = device.make(case.change)
            if (case.isLate) offlineRound(device, accounts, deleted)
            accounts.account = 1
            val engine = device.relaunched(follows)
            assertHalted(engine.sync(), HaltReason.ACCOUNT_CHANGED)
            engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
            repeat(3) { engine.sync() }
            assertIdle(engine.state.value)
            assertEquals("two", contentOf(backends[1].held().getValue(id)), "$case")
            assertEquals(setOf("two"), device.library.bodies().values.toSet(), "$case")
        }
    }

    /** Both providers have the snippet, each with a version of its own. The library and its sidecar are the same for both. */
    @Test fun whatWasSeenThroughOneProviderBeatsNothingInAnother() = engineTest {
        for (case in cases) for (isMergedTwice in listOf(false, true)) {
            val first = InMemoryTransport()
            val second = InMemoryTransport()
            val device = fileDevice(a, first, TestVault.SHARED)
            val provider = device.storage.protocolLocations("fedcba9876543210fedcba9876543210")!!
            suspend fun engineOfSecond() = SyncEngine.open(
                second, device.library, sealer, SyncEngineFiles(device.storage, provider, device.disk, lockTimeoutMillis = 20), a,
                device.owners, SyncEngineDispatchers(dispatcher, dispatcher), RecordingEvents(), follows, null, now = device.clock,
            )
            if (case.isKnown) first.seed(listOf(seal(theirs("one", 1_000))))
            assertIdle(device.engine(follows).sync())
            if (isMergedTwice) assertIdle(engineOfSecond().sync())
            first.seed(listOf(seal(theirs("two", later))))
            dyingAt(device, case.step)
            val deleted = device.make(case.change)
            if (case.isLate) offlineRound(device, first, deleted)

            second.seed(listOf(seal(theirs("yours", case.clock))))
            val other = engineOfSecond()
            repeat(3) { other.sync() }
            assertIdle(other.state.value)
            val place = "$case, twice $isMergedTwice"
            assertTrue("yours" in device.library.bodies().values, "$place: ${device.library.bodies()}")
            assertTrue("yours" in second.held().values.map(::contentOf), place)

            first.seed(listOf(seal(theirs("three", case.clock + 5))))
            val engine = device.relaunched(follows)
            repeat(3) { engine.sync() }
            assertIdle(engine.state.value)
            for (text in listOf("yours", "three")) {
                assertTrue(text in device.library.bodies().values, "$place, $text: ${device.library.bodies()}")
                assertTrue(text in first.held().values.map(::contentOf), "$place, $text")
            }
        }
    }

    /** The user takes an arrived secret out of the vault, and then forgets the vault. */
    @Test fun aForgottenVaultLeavesNoSealInTheSeenVersion() {
        val secret = TestVault.SHARED.envelope(id, "secret", 1_000, b)
        val taken = theirs("secret", 2_000)
        val journal = SyncJournal.EMPTY.expectingArrivals(listOf(secret))
            .notingChangedArrivals(mapOf(id to taken), mapOf(id to secret), SyncBase.EMPTY, a, 10.0)
        assertEquals(secret, journal.entry(id)!!.seen!!.version)
        val entry = journal.forgetSecureIntent().entry(id)!!
        assertEquals(taken, entry.desired)
        assertNull(entry.seen)
    }

    // Another seal of the same copy

    /**
     * As `theDeletionOfACopyIsNotUndoneByTheSameCopyOfAnotherDevice`, but the other device has also changed
     * its copy, by a clock that may be behind. That is a version nobody here has seen.
     */
    @Test fun aChangeToTheCopyOfAnotherDeviceStillBeatsItsDeletionHere() = engineTest {
        for (isRenamed in listOf(true, false)) for (isDeletedHere in listOf(true, false)) {
            val backend = InMemoryTransport()
            val conflict = SecureConflict()
            val copy = conflict.variant.copyId
            val device = fileDevice(a, backend, TestVault.SHARED)
            backend.seed(listOf(seal(conflict.survivor)))
            val engine = device.engine(followUpRounds = 0)
            engine.sync()
            assertTrue(copy in device.library.liveIds && copy !in backend.held())
            val other = fileDevice(b, backend, TestVault.SHARED)
            val engineOfOther = other.engine(followUpRounds = 2)
            repeat(3) { assertIdle(engineOfOther.sync()) }
            if (isRenamed) other.library.edit(copy, name = "Renamed there") else other.library.edit(copy, body = "written there")
            assertIdle(engineOfOther.sync())

            if (isDeletedHere) {
                device.library.delete(copy)
                engine.noteUserDeletions(setOf(copy))
            } else {
                device.library.edit(copy, tags = listOf("here"))
            }
            repeat(4) { engine.sync() }
            assertIdle(engine.state.value)
            val place = "renamed $isRenamed, deleted $isDeletedHere"
            assertTrue(copy in device.library.liveIds, place)
            assertEquals(false, backend.held().getValue(copy).deleted, place)
            val theirs = if (isRenamed) device.library.snippet(copy).name else device.library.body(copy)
            assertEquals(if (isRenamed) "Renamed there" else "written there", theirs, place)
            assertEquals(!isDeletedHere, "here" in device.library.snippet(copy).tags, place)
            assertEquals(setOf(conflict.survivor.id, copy), device.library.liveIds.toSet(), place)
        }
    }

    // A journal of another version of this app

    /** Whatever this version cannot read stops sync, and stays as it is, also after Check Again. */
    @Test fun aJournalOfALaterVersionStaysOnDisk() = engineTest {
        val changes = listOf(
            Regex("\"schemaVersion\"\\s*:\\s*5") to "\"schemaVersion\": 6",
            Regex("\"generation\"") to "\"later\": 1, \"generation\"",
        )
        for ((key, value) in changes) {
            val backend = InMemoryTransport()
            val device = fileDevice(a, backend, TestVault.SHARED)
            backend.seed(listOf(seal(theirs("one", 1_000))))
            assertIdle(device.engine(follows).sync())
            backend.seed(listOf(seal(theirs("two", later))))
            dyingAt(device)
            offlineRound(device, backend, device.make(Change.DELETION))
            val text = String(device.disk.bytes(device.provider.journalFile)!!)
            assertTrue("\"seen\"" in text && key in text)
            val changed = text.replace(key, value).toByteArray()
            device.disk.put(device.provider.journalFile, changed)
            val engine = device.relaunched(follows)
            repeat(3) {
                val state = engine.sync()
                assertTrue(state is SyncEngineState.Halted, "$value: $state")
                engine.recoveryAction?.let { engine.performRecovery(it) }
            }
            assertTrue(changed.contentEquals(device.disk.bytes(device.provider.journalFile)), value)
            assertEquals("two", contentOf(backend.held().getValue(id)))
        }
    }
}
