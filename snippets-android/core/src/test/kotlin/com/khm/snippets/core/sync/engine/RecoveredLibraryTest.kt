package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.SyncJournalCodec
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The library file is lost, and another one takes its place: an older one, or none (Start Empty).
 * What it lacks was not deleted, and what it has is no change to anything newer.
 */
class RecoveredLibraryTest {
    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"
    private val id = UUID(0, 1)
    private val follows = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS

    /** Later than what [FileLibrary] stamps, so that the fetched version wins as it is. */
    private val theirs = MergeFixtures.plainEnvelope(id, 1_800_000_000_000, b, "theirs", name = "Name")

    private fun EngineTestScope.texts(backend: InMemoryTransport): Set<String> = backend.held().values.filter { !it.deleted }.mapNotNull(::contentOf).toSet()

    private fun texts(device: SimpleFileDevice) = device.library.bodies().values.toSet()

    /** [library] takes the place of the file, and the user has it reviewed. */
    private suspend fun EngineTestScope.recover(device: SimpleFileDevice, library: List<Snippet>) {
        device.library.replaceSnippets(library)
        device.marker.write()
        device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 1.0, RecoveryContext.LocalLibraryQuarantine)
        val engine = device.relaunched(4)
        assertHalted(engine.sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED)
        engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        repeat(2) { assertIdle(engine.sync()) }
        assertFalse(engine.hasUnsentChanges())
    }

    /** A conflict of "old" here with "theirs" there. Only what [arrives] lets through gets to the backend. */
    private suspend fun EngineTestScope.conflict(
        device: SimpleFileDevice,
        backend: InMemoryTransport,
        arrives: (Set<UUID>) -> Boolean = { id in it },
    ): Pair<HookedTransport, SyncEngine> {
        device.library.add(id, "old", name = "Name")
        backend.seed(listOf(seal(theirs)))
        val connection = HookedTransport(backend)
        connection.beforeSubmit = { records, _ ->
            if (!arrives(records.mapTo(HashSet()) { it.id })) throw SyncTransportFailure.Unreachable("offline")
        }
        val engine = device.engine(follows, connection)
        engine.sync()
        assertEquals(setOf("old", "theirs"), texts(device))
        return connection to engine
    }

    /**
     * The copy of a conflict and a change of its survivor, and neither was sent. The round after the
     * change has to run: then the journal has the change, and not only the file that is lost.
     */
    @Test fun startingEmptyKeepsWhatAnUnfinishedConflictHasNotSent() = engineTest {
        for (copies in listOf<(List<Snippet>) -> List<Snippet>>({ emptyList() }, { all -> all.filter { it.id != id } })) {
            val backend = InMemoryTransport()
            val device = fileDevice(a, backend)
            val (_, engine) = conflict(device, backend)
            device.library.edit(id, body = "mine")
            engine.sync(bypassingBackoff = true)
            assertEquals("mine", device.journal.entry(id)?.desired?.let(::contentOf))
            assertEquals(setOf("theirs"), texts(backend))

            recover(device, copies(device.library.ordinary))
            assertEquals(setOf("old", "mine", "theirs"), texts(device))
            assertEquals(setOf("old", "mine", "theirs"), texts(backend))
        }
    }

    /**
     * The backend has the copy of a conflict, whether this device knows or not, and the conflict is not
     * finished. The sidecar remembers the copy, and the library that was put back is from before it: that
     * is no deletion.
     */
    @Test fun aConflictCopyTheRecoveredLibraryLacksIsNotDeleted() = engineTest {
        for (keepsSource in listOf(false, true)) for (isAnswered in listOf(false, true)) {
            val backend = InMemoryTransport()
            val device = fileDevice(a, backend)
            val (connection, engine) = conflict(device, backend)
            connection.beforeSubmit = { records, _ -> if (records.any { it.id == id }) throw SyncTransportFailure.Unreachable("offline") }
            if (!isAnswered) connection.loseNextReply { SyncTransportFailure.Unreachable("no reply") }
            engine.sync(bypassingBackoff = true)
            val place = "keeps the source: $keepsSource, answered: $isAnswered"
            assertEquals(setOf("old", "theirs"), texts(backend), place)
            assertEquals(1, device.journal.conflictDependencies.size, place)

            recover(device, if (keepsSource) device.library.ordinary.filter { it.id == id } else emptyList())
            assertEquals(setOf("old", "theirs"), texts(device), place)
            assertEquals(setOf("old", "theirs"), texts(backend), place)
        }
    }

    /**
     * A finished conflict is ordered again because its source has changed, with the copy as it is now.
     * The library that is put back has the copy as it was before.
     */
    @Test fun anOlderConflictCopyDoesNotBeatWhatItHasBecome() = engineTest {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend)
        val (connection, engine) = conflict(device, backend)
        connection.beforeSubmit = { _, _ -> }
        repeat(2) { assertIdle(engine.sync(bypassingBackoff = true)) }
        val older = device.library.ordinary
        val copy = device.library.liveIds.single { it != id }
        device.library.edit(copy, body = "later")
        assertIdle(engine.sync())
        connection.beforeSubmit = { _, _ -> throw SyncTransportFailure.Unreachable("offline") }
        device.library.edit(id, isPinned = true)
        engine.sync()
        assertEquals("later", device.journal.dependency(id)?.requirements?.values?.single()?.snapshot?.let(::contentOf))

        recover(device, older)
        assertEquals(setOf("old", "later", "theirs"), texts(device))
        assertEquals(setOf("old", "later", "theirs"), texts(backend))
    }

    /**
     * A snippet still carries the sealed losing version of a conflict, and only the journal has it: it
     * was made ordinary, and the library file is lost. It comes back with the copy of that version, also
     * when the journal has nothing of the conflict but the snippet. The library refuses it otherwise, and
     * sync stops for good.
     */
    @Test fun aSnippetWithASealedLosingVersionComesBackWithItsCopy() = engineTest {
        for (hasEdge in listOf(true, false)) {
            val backend = InMemoryTransport()
            val conflict = SecureConflict()
            val device = fileDevice(a, backend, TestVault.SHARED)
            backend.seed(listOf(seal(conflict.survivor)))
            val offline = HookedTransport(backend).apply { beforeSubmit = { _, _ -> throw SyncTransportFailure.Unreachable("offline") } }
            val engine = device.engine(0, offline)
            engine.sync()
            val source = conflict.survivor.id
            val copy = conflict.variant.copyId
            val expected = setOf(device.library.body(source), device.library.body(copy))
            device.library.demote(source)
            engine.sync(bypassingBackoff = true)
            if (!hasEdge) {
                device.library.delete(copy)
                val alone = SyncJournal(mapOf(source to device.journal.entry(source)!!))
                device.disk.put(device.provider.journalFile, SyncJournalCodec.encode(alone))
            }
            assertTrue(ConflictCopies.hasUnresolvedContentConflict(device.journal.entry(source)!!.desired), "there is nothing to test")
            assertEquals(hasEdge, device.journal.dependency(source) != null)

            recover(device, emptyList())
            // Without a known ancestor the backend's version of the source stays as well, with the same text.
            assertTrue(device.library.liveIds.containsAll(setOf(source, copy)), "edge $hasEdge")
            assertEquals(expected, device.library.liveIds.mapTo(HashSet()) { device.library.body(it) }, "edge $hasEdge")
            assertEquals(device.library.liveIds, backend.held().values.filter { !it.deleted }.mapTo(HashSet()) { it.id }, "edge $hasEdge")
        }
    }

    /**
     * The same for the copy of a sealed losing version that is not online yet. The journal has seen it in the
     * library, so that its absence would be a deletion in any other round.
     */
    @Test fun theSealedCopyTheRecoveredLibraryLacksIsNotDeleted() = engineTest {
        val world = NestedCopyWorld(this, MakeUserDevice.OVER_FILES)
        world.conflict()
        val device = world.sender as SimpleFileDevice
        assertTrue(device.journal.hasSeenCopyInLibrary(world.copy))
        val vault = device.library.files.vault!!
        device.library.open(
            device.library.files.copy(vault = vault.copy(records = vault.records.filter { it.id != world.copy })), device.library.sidecar!!,
        )
        assertEquals(setOf("third", "other"), texts(device))
        device.marker.write()
        device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 1.0, RecoveryContext.LocalLibraryQuarantine)
        world.backend.submitsLeft = Int.MAX_VALUE
        world.engine = device.relaunched(4)
        assertHalted(world.engine.sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED)
        world.assertEnd("second", "third", "other")
    }

    /** Once it is there again, a copy that goes is a deletion like any other. */
    @Test fun aConflictCopyThatCameBackCanBeDeleted() = engineTest {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend)
        conflict(device, backend)
        recover(device, emptyList())
        val copy = device.library.liveIds.single { it != id }
        device.library.delete(copy)
        val engine = device.relaunched(follows)
        engine.noteUserDeletions(setOf(copy))
        repeat(2) { assertIdle(engine.sync()) }
        assertEquals(setOf("theirs"), texts(device))
        assertEquals(setOf("theirs"), texts(backend))
    }

    /** The backend took "mine", and this device does not know it. "old" in the file that was put back is no change to it. */
    @Test fun anOlderCopyDoesNotBeatAnOfferWithoutAnswer() = engineTest {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend)
        device.library.add(id, "old", name = "Name")
        val connection = HookedTransport(backend)
        val engine = device.engine(follows, connection)
        assertIdle(engine.sync())
        val older = device.library.ordinary
        device.library.edit(id, body = "mine")
        connection.loseNextReply { SyncTransportFailure.Unreachable("no reply") }
        engine.sync()
        assertEquals("mine", device.journal.entry(id)?.offered?.envelope?.let(::contentOf))
        assertEquals(setOf("mine"), texts(backend))

        recover(device, older)
        assertEquals(setOf("old", "mine"), texts(device))
        assertEquals(setOf("old", "mine"), texts(backend))
    }

    /**
     * The process dies once "theirs" is in the library and before that is on record, and then the file is
     * lost. The one in its place has "theirs" as well, and the user pins it after the review. Meanwhile
     * the other device has written "later" over it, and there is no conflict between the two.
     */
    @Test fun whatHadArrivedIsStillKnownAfterTheReview() = engineTest {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend)
        device.library.add(id, "old", name = "Name")
        assertIdle(device.engine(follows).sync())
        backend.seed(listOf(seal(theirs)))
        var isReached = false
        device.disk.beforeStep = {
            if (it == "library:apply") isReached = true
            if (it == "write:base.json" && isReached) throw ProcessDeath()
        }
        assertNotNull(runCatching { device.engine(follows).sync() }.exceptionOrNull())
        device.disk.beforeStep = {}
        device.disk.revive()
        device.library.restart()
        assertEquals("theirs", device.library.body(id))
        assertEquals(setOf(id), device.journal.arrivals.keys)

        device.library.replaceSnippets(device.library.ordinary)
        device.marker.write()
        device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 1.0, RecoveryContext.LocalLibraryQuarantine)
        val engine = device.relaunched(4)
        assertHalted(engine.sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED)
        engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        device.library.edit(id, isPinned = true)
        backend.seed(listOf(seal(MergeFixtures.plainEnvelope(id, theirs.hlc.wallMs + 1_000, b, "later", name = "Name"))))
        repeat(2) { assertIdle(engine.sync()) }
        assertEquals(setOf("later"), texts(device))
        assertEquals(setOf("later"), texts(backend))
        assertTrue(device.library.snippet(id).isPinned)
    }
}
