package com.khm.snippets.core.store

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.clock.HlcGenerator
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.LibrarySnapshot
import com.khm.snippets.core.projection.PrimaryState
import com.khm.snippets.core.projection.ProjectedLibrary
import com.khm.snippets.core.projection.ProjectionSidecar
import com.khm.snippets.core.projection.RemoteApplication
import com.khm.snippets.core.projection.VaultKey
import com.khm.snippets.core.library.LibraryTransaction
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import org.junit.Test
import java.util.Random
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the sync bridge will do with the store, and whether two devices that do it come to rest. */
class StoreSyncTest {

    private fun StoreFixture.transaction() = LibraryTransaction(sandbox.locations, ProcessIo())

    private suspend fun LibraryStore.applyRemote(f: StoreFixture, change: (List<Snippet>) -> List<Snippet>) =
        changeOnDisk(ChangeOrigin.REMOTE_SYNC) {
            f.transaction().perform(2_000) { it.change(snippets = change(it.snippets)) }.snippets
        }

    @Test fun anAppliedRoundIsOneRemoteChangeAndNothingToSave() = storeTest("apply", StoreFixture.PATIENT) { f ->
        f.seed(plain(1), plain(2))
        val store = f.opened()
        val delegate = RecordingDelegate(store)
        store.syncDelegate = delegate
        store.update(plain(1).id, SnippetChanges(content = "pending")).value()
        val seen = store.applyRemote(f) { listOf(plain(3)) + it.filter { snippet -> snippet.id != plain(2).id } }.value()
        assertEquals("pending", seen.last().content, "the round works on the latest edit")
        assertEquals(seen, store.ordinary, "in the order of the file")
        assertFalse(store.hasUnsavedChanges)
        assertEquals(listOf("changed:LOCAL", "changed:REMOTE_SYNC"), delegate.events.toList())

        val revision = store.state.value.revision
        store.applyRemote(f) { it }.value()
        assertEquals(revision, store.state.value.revision, "a round that changes nothing announces nothing")
    }

    @Test fun undoTakesBackMyEditAndNotWhatSyncBrought() = storeTest("undo-sync") { f ->
        f.seed(plain(1), plain(2))
        val store = f.opened()
        store.update(plain(1).id, SnippetChanges(content = "mine")).value()
        store.applyRemote(f) { listOf(plain(3)) + it.map { snippet -> if (snippet.id == plain(2).id) snippet.copy(content = "theirs") else snippet } }
        assertTrue(store.undo().value())
        assertEquals(mapOf(1 to "body 1", 2 to "theirs", 3 to "body 3").mapKeys { plain(it.key).id }, store.ordinary.associate { it.id to it.content })
    }

    @Test fun aLongHistoryIsClearedRatherThanRebasedForSeconds() = storeTest("undo-budget") { f ->
        f.seed((1..2_000).map { plain(it) })
        val store = f.opened()
        repeat(11) { store.setPinned(plain(1).id, it % 2 == 0).value() }
        store.applyRemote(f) { listOf(plain(9_999)) + it }.value()
        assertFalse(store.undo().value())
        assertEquals(2_001, store.ordinary.size)
    }

    /** A keyword two devices gave to two snippets: the older one is switched off, and that is a local edit to push. */
    @Test fun aKeywordTakenTwiceDisablesTheOlderSnippet() = storeTest("collision", StoreFixture.PATIENT) { f ->
        val older = plain(1, keyword = "sig", updatedAt = 100.0)
        f.seed(older)
        val store = f.opened()
        val arriving = plain(2, keyword = "SIG", updatedAt = 200.0)
        val generation = store.readForSync { it.generation }.value()
        store.applyRemote(f) { listOf(arriving) + it }.value()
        assertEquals(older.copy(isEnabled = false), store.snippet(older.id), "without a new date")
        assertEquals(arriving, store.snippet(arriving.id))
        val read = store.readForSync { it }.value()
        assertEquals(store.ordinary, read.snippets)
        assertEquals(f.disk(), read.snippets, "the round's next read has it on disk")
        assertTrue(read.generation > generation)

        // The same record again, enabled by nobody but an older peer: switched off again, and saved again.
        store.applyRemote(f) { it.map { snippet -> if (snippet.id == older.id) older else snippet } }.value()
        assertFalse(assertNotNull(store.snippet(older.id)).isEnabled)
        store.saved()
        assertFalse(f.disk().single { it.id == older.id }.isEnabled)
    }

    /** Two enabled snippets that the user gave one keyword are the editor's warning, not sync's business. */
    @Test fun aCollisionTheUserMadeIsLeftAlone() = storeTest("collision-local") { f ->
        f.seed(plain(1, keyword = "sig"), plain(2, keyword = "sig"), plain(3))
        val store = f.opened()
        store.applyRemote(f) { it.map { snippet -> if (snippet.id == plain(3).id) snippet.copy(content = "remote") else snippet } }.value()
        assertTrue(store.ordinary.all { it.isEnabled })
    }

    @Test fun aChangeThatThrowsIsStillReadBack() = storeTest("throws") { f ->
        f.seed(plain(1))
        val store = f.opened()
        class Broken : Exception()
        assertFailsWith<Broken> {
            store.changeOnDisk(ChangeOrigin.REMOTE_SYNC) {
                f.transaction().perform(2_000) { it.change(snippets = it.snippets + plain(2)) }
                throw Broken()
            }
        }
        assertEquals(2, store.ordinary.size)
        store.create(name = "still works").value()
        store.saved()
        assertEquals(3, f.disk().size)
    }

    /** Neither the files nor the intents can move while sync reads, so a deletion always comes with its intent. */
    @Test fun aReadIsOneInstantOfTheFilesAndTheIntents() = storeTest("instant") { f ->
        f.seed((1..200).map { plain(it) })
        val store = f.opened()
        val delegate = RecordingDelegate()
        store.syncDelegate = delegate
        val deleting = (0 until 4).map { worker ->
            async { for (index in 1..200) if (index % 4 == worker) store.delete(plain(index).id).value() }
        }
        repeat(60) {
            val (missing, intents, onDisk) = store.readForSync { library ->
                Triple((1..200).map { plain(it).id }.toSet() - library.snippets.map { it.id }.toSet(), delegate.deleted.toSet(), f.disk() == library.snippets)
            }.value()
            assertEquals(missing, intents)
            assertTrue(onDisk)
        }
        deleting.awaitAll()
    }

    /** Edits made while rounds are applied land in the round before or after, never in neither. */
    @Test fun editsDuringRoundsAreNotLost() = storeTest("rounds") { f ->
        f.seed((1..20).map { plain(it, content = "0") })
        val store = f.opened()
        val rounds = launch {
            var next = 1_000
            while (true) store.applyRemote(f) { listOf(plain(next++)) + it }
        }
        (1..20).map { index ->
            launch { for (count in 1..25) store.update(plain(index).id, SnippetChanges(content = "$count")).value() }
        }.forEach { it.join() }
        rounds.cancel()
        rounds.join()
        store.saved()
        val disk = f.disk().associateBy { it.id }
        assertTrue((1..20).all { disk[plain(it).id]?.content == "25" })
        assertTrue(f.disk().none { it.name.contains("conflict") })
        assertEquals(store.ordinary, f.disk())
    }

    // Two devices

    /** Records with a generation each, replaced only by whoever knows it. */
    private class Backend {
        val records = LinkedHashMap<UUID, Pair<SyncEnvelope, Int>>()
        private var generation = 0

        fun push(envelope: SyncEnvelope, known: Int?): Int? {
            if (records[envelope.id]?.second != known) return null
            return (++generation).also { records[envelope.id] = envelope to it }
        }
    }

    /** One device: the store, and a round as the engine and the bridge will make it, for ordinary snippets. */
    private class Device(private val f: StoreFixture, val store: LibraryStore) {
        private val transaction = LibraryTransaction(f.sandbox.locations, ProcessIo())
        private val clock = HlcGenerator(store.deviceId)
        private val agreed = HashMap<UUID, SyncEnvelope>()
        private val generations = HashMap<UUID, Int>()
        private var sidecar: ProjectionSidecar? = null

        private suspend fun project(): ProjectedLibrary {
            val snippets = store.readForSync { it.snippets }.value()
            return ProjectedLibrary.project(LibrarySnapshot(snippets, null), false, sidecar, agreed, store.deviceId)
                .also { sidecar = it.sidecar }
        }

        /** @return how many records were pushed. */
        suspend fun sync(backend: Backend): Int {
            val before = project()
            val fetched = backend.records.values.filter { (envelope, _) -> envelope.envelopeHash() != agreed[envelope.id]?.envelopeHash() }
            val merged = LinkedHashMap<UUID, SyncEnvelope>()
            for ((remote, _) in fetched) {
                val base = agreed[remote.id]
                val outcome = EnvelopeMerge.merge(base, before.envelopes[remote.id] ?: base?.takeIf { !it.deleted }?.let(::deletion), remote)
                for (envelope in listOfNotNull(outcome.survivor) + outcome.conflictCopies) merged[envelope.id] = envelope
            }
            val expected = merged.keys.associateWith { before.primaryState(it) }
            val applied = store.changeOnDisk(ChangeOrigin.REMOTE_SYNC) {
                transaction.perform(2_000) { contents ->
                    val result = RemoteApplication.apply(
                        merged.values.toList(), LibrarySnapshot(contents.snippets, null), VaultKey.Locked, expected,
                    )
                    contents.change(result, snippets = result.library.snippets)
                }.value
            }.value()
            if (applied.retryIds.isNotEmpty()) return 1
            sidecar = before.sidecar.afterApplying(applied.appliedEnvelopes)
            for ((remote, generation) in backend.records.values) {
                agreed[remote.id] = remote
                generations[remote.id] = generation
            }

            val current = project().envelopes
            val pending = current.values.filter { it.envelopeHash() != agreed[it.id]?.envelopeHash() } +
                agreed.values.filter { !it.deleted && it.id !in current }.map(::deletion)
            for (envelope in pending) {
                generations[envelope.id] = backend.push(envelope, generations[envelope.id]) ?: continue
                agreed[envelope.id] = envelope
            }
            return pending.size
        }

        private fun deletion(live: SyncEnvelope): SyncEnvelope =
            live.tombstoned(clock.stamp(AppleTime.now(), live.hlc), store.deviceId)
                .withExtension(SyncEnvelope.USER_INITIATED_DELETION_EXTENSION_KEY, JsonValue.array(JsonValue.of(live.envelopeHash())))
    }

    private suspend fun settle(what: String, backend: Backend, devices: List<Device>) {
        repeat(12) { if (devices.sumOf { it.sync(backend) } == 0) return }
        error("the devices never settle: $what")
    }

    private fun devicesTest(label: String, count: Int, block: suspend (Backend, List<Device>) -> Unit) {
        val fixtures = (0 until count).map { StoreFixture("$label-$it") }
        try {
            kotlinx.coroutines.runBlocking {
                val now = AppleTime::now
                block(Backend(), fixtures.map { f -> Device(f, f.process(now = now).also { it.load() }) })
            }
        } finally {
            fixtures.forEach { it.destroy() }
        }
    }

    /**
     * Both devices see the collision, and both answer it with an edit. The rule reads only
     * what both have, so they switch off the same snippet and then agree.
     */
    @Test fun twoDevicesThatChoseOneKeywordComeToRest() = devicesTest("two", 2) { backend, devices ->
        val (a, b) = devices
        val first = a.store.create(name = "on A").value()
        a.store.update(first, SnippetChanges(keyword = "sig")).value()
        val second = b.store.create(name = "on B").value()
        b.store.update(second, SnippetChanges(keyword = "sig")).value()
        settle("one keyword", backend, devices)
        for (device in devices) {
            assertEquals(mapOf(first to false, second to true), device.store.ordinary.associate { it.id to it.isEnabled })
        }
        // The user decides otherwise on one device: that is newer, so the other one goes off, once.
        a.store.setEnabled(first, true).value()
        settle("enabled again", backend, devices)
        assertEquals(a.store.ordinary.associateBy { it.id }, b.store.ordinary.associateBy { it.id })
        assertTrue(assertNotNull(b.store.snippet(first)).isEnabled)
        assertFalse(assertNotNull(b.store.snippet(second)).isEnabled)
    }

    /** Keywords, switches, bodies and deletions in any order on three devices. Tags are left out: PLAN.md has their loop. */
    @Test fun devicesThatFightOverKeywordsAlwaysComeToRest() {
        for (seed in 0L until 60L) devicesTest("fight", 3) { backend, devices ->
            val random = Random(seed)
            repeat(40) {
                val store = devices[random.nextInt(3)].store
                val id = store.ordinary.takeIf { it.isNotEmpty() }?.let { it[random.nextInt(it.size)].id }
                val keyword = listOf("", "a", "A", "b")[random.nextInt(4)]
                when (random.nextInt(if (id == null) 1 else 9)) {
                    0 -> store.update(store.create(name = "s$it").value(), SnippetChanges(keyword = keyword)).value()
                    1, 2 -> store.update(id!!, SnippetChanges(keyword = keyword)).value()
                    3, 4 -> store.setEnabled(id!!, true).value()
                    5 -> store.setEnabled(id!!, false).value()
                    6 -> store.update(id!!, SnippetChanges(content = "body $it")).value()
                    7 -> if (random.nextInt(3) == 0) store.delete(id!!).value() else store.undo().value()
                    8 -> devices[random.nextInt(3)].sync(backend)
                }
            }
            settle("seed $seed", backend, devices)
            val libraries = devices.map { device -> device.store.ordinary.associateBy { it.id } }
            assertEquals(libraries[0], libraries[1], "seed $seed")
            assertEquals(libraries[0], libraries[2], "seed $seed")
        }
    }

    /** An editor's typing waits for a pause, and sync does not wait for the editor. */
    @Test fun anEditMadeOverAnOlderVersionLosesNoBody() = storeTest("edit-base", StoreFixture.PATIENT) { f ->
        f.seed(plain(1, keyword = "one"), plain(2))
        val store = f.opened()
        val (id, base) = plain(1).id to store.ordinary.first()
        store.applyRemote(f) { it.map { s -> if (s.id == id) s.copy(name = "Theirs", content = "theirs", updatedAt = 900_000_000.0) else s } }.value()

        store.update(id, SnippetChanges(content = "typed"), base).value()
        assertEquals(listOf("Theirs", "typed", "one"), store.snippet(id)!!.let { listOf(it.name, it.content, it.keyword) }, "the typing wins, whatever the clocks say")
        val copy = store.ordinary.single { it.id != id && it.id != plain(2).id }
        assertEquals(listOf("theirs", "", false, listOf("conflict")), listOf(copy.content, copy.keyword, copy.isEnabled, copy.tags))

        store.update(id, SnippetChanges(content = "typed more"), base.copy(content = "typed")).value()
        assertEquals(3, store.ordinary.size, "the next save is over a version it has seen")
        assertTrue(store.undo().value() && store.undo().value())
        assertEquals("theirs", store.snippet(id)?.content)
    }

    @Test fun anEditMadeOverAnOlderVersionBringsADeletedSnippetBack() = storeTest("edit-deleted", StoreFixture.PATIENT) { f ->
        f.seed(plain(1), plain(2))
        val store = f.opened()
        val base = store.ordinary.first()
        store.applyRemote(f) { it.filter { s -> s.id != base.id } }.value()
        assertEquals(StoreFailure.NotFound, store.update(base.id, SnippetChanges(content = "typed")).reason())
        assertEquals(StoreFailure.NotFound, store.update(base.id, SnippetChanges(content = base.content), base).reason())
        store.update(base.id, SnippetChanges(content = "typed"), base).value()
        assertEquals(listOf(base.name, "typed"), store.snippet(base.id)!!.let { listOf(it.name, it.content) })
    }
}
