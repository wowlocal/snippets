package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireCodec
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * What arrived stays known under another transport key, and an edge without a source goes. Neither
 * may cost a text nobody else has, or delete what nobody has deleted.
 */
class LettingGoReviewTest {
    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"
    private val id = UUID(0, 1)
    private val follows = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS

    private fun theirs(content: String, ms: Long) = MergeFixtures.plainEnvelope(id, ms, b, content, name = "Name")

    // Another transport key

    private enum class Here { NOTHING, EDIT, PIN, DELETION }
    private enum class There { NOTHING, EDIT, DELETION }

    /**
     * "two" arrives and the process dies before the base has it. The user does something with it or
     * not, then the key changes, and the other device does something. The first round under the new key
     * dies as well, at every step.
     */
    @Test fun anArrivalUnderAnotherKeyCostsNoText() {
        val wrong = ArrayList<String>()
        var deaths = 0
        for (isKnown in listOf(true, false)) for (here in Here.entries) for (there in There.entries) {
            var step = 0
            var isOver = false
            while (!isOver) {
                step += 1
                engineTest {
                    val backend = InMemoryTransport()
                    val device = fileDevice(a, backend, TestVault.SHARED)
                    if (isKnown) backend.seed(listOf(seal(theirs("one", 1_000))))
                    assertIdle(device.engine(follows).sync())
                    val two = theirs("two", 1_800_000_000_000)
                    backend.seed(listOf(seal(two)))
                    var isReached = false
                    device.disk.beforeStep = {
                        if (it == "library:apply") isReached = true
                        if (it == "write:base.json" && isReached) throw ProcessDeath()
                    }
                    assertTrue(runCatching { device.engine(follows).sync() }.exceptionOrNull() is ProcessDeath)
                    device.disk.beforeStep = {}
                    device.disk.revive()
                    device.library.restart()
                    assertEquals(setOf(id), device.journal.arrivals.keys)

                    var deleted = emptySet<UUID>()
                    when (here) {
                        Here.NOTHING -> Unit
                        Here.EDIT -> device.library.edit(id, body = "mine")
                        Here.PIN -> device.library.edit(id, isPinned = true)
                        Here.DELETION -> deleted = setOf(id).also { device.library.delete(id) }
                    }
                    val next = testSealer(0x51)
                    device.changeKey(next)
                    val remote = when (there) {
                        There.NOTHING -> two
                        There.EDIT -> theirs("later", 1_800_000_001_000)
                        There.DELETION -> tombstone(id, 1_800_000_001_000, b, deletes = two)
                    }
                    backend.seed(listOf(WireCodec.seal(remote, next)))

                    val steps = ArrayList<String>()
                    device.disk.beforeStep = { steps.add(it) }
                    device.disk.dieAt(step, false)
                    val death = runCatching { device.engine(follows).apply { noteUserDeletions(deleted) }.sync() }.exceptionOrNull()
                    if (death == null) isOver = true else deaths += 1
                    device.disk.beforeStep = {}
                    device.disk.revive()
                    device.library.restart()
                    val engine = device.relaunched(follows)
                    engine.noteUserDeletions(deleted)
                    repeat(3) { engine.sync(bypassingBackoff = true) }

                    val expected = when (there) {
                        There.EDIT -> setOfNotNull("later", "mine".takeIf { here == Here.EDIT })
                        There.NOTHING -> when (here) {
                            Here.DELETION -> emptySet()
                            Here.EDIT -> setOf("mine")
                            else -> setOf("two")
                        }
                        There.DELETION -> when (here) {
                            Here.EDIT -> setOf("mine")
                            Here.PIN -> setOf("two")
                            else -> emptySet()
                        }
                    }
                    val shown = device.library.bodies().values.toSet()
                    val held = backend.held(next).values.filter { !it.deleted }.mapNotNull(::contentOf).toSet()
                    val place = "known $isKnown, $here, $there, step $step"
                    // A second copy of "two", which both devices have, costs nobody anything.
                    if (!shown.containsAll(expected) || shown != held) wrong.add("$place: here $shown, there $held")
                    // Known: the sidecar has the reading already, and the journal does not. Then nothing is left of the deletion.
                    val isBetween = steps.takeLast(2) == listOf("library:sidecar", "write:journal.json")
                    if (expected.isEmpty() && shown.isNotEmpty() && !isBetween) wrong.add("$place: undone, after ${steps.takeLast(4)}")
                    if (engine.state.value !is SyncEngineState.Idle || !device.journal.isEmpty) wrong.add("$place: ${engine.state.value}, ${device.journal}")
                }
            }
        }
        assertEquals(emptyList(), wrong)
        assertTrue(deaths > 200, "$deaths")
    }

    // Another library file in the middle of a conflict

    private enum class Sent { NOTHING, COPY, COPY_WITHOUT_ANSWER, DIED_BEFORE_THE_LIBRARY }

    /**
     * "mine" and "theirs" were both made of "one", and the survivor is a third version: it has the
     * name from here. Whatever takes the place of the library, both texts stay, and only what the
     * journal never saw may be gone.
     */
    @Test fun noFileInThePlaceOfTheLibraryCostsATextOfTheConflict() = engineTest(120) {
        val wrong = ArrayList<String>()
        val files = mapOf<String, (List<Snippet>, List<Snippet>) -> List<Snippet>>(
            "nothing" to { _, _ -> emptyList() },
            "the source" to { now, _ -> now.filter { it.id == id } },
            "the copy" to { now, _ -> now.filter { it.id != id } },
            "the older file" to { _, older -> older },
            "the same" to { now, _ -> now },
        )
        for (sent in Sent.entries) for ((name, file) in files) {
            val backend = InMemoryTransport()
            val device = fileDevice(a, backend)
            backend.seed(listOf(seal(theirs("one", 1_000))))
            assertIdle(device.engine(follows).sync())
            val older = device.library.ordinary
            device.library.edit(id, body = "mine", name = "My name")
            backend.seed(listOf(seal(theirs("theirs", 1_800_000_000_000))))
            val connection = HookedTransport(backend)
            connection.beforeSubmit = { records, _ -> if (records.none { it.id == id }) throw SyncTransportFailure.Unreachable("offline") }
            if (sent == Sent.DIED_BEFORE_THE_LIBRARY) device.disk.beforeStep = { if (it == "library:apply") throw ProcessDeath() }
            val engine = device.engine(follows, connection)
            runCatching { engine.sync() }
            device.disk.beforeStep = {}
            device.disk.revive()
            if (sent == Sent.COPY || sent == Sent.COPY_WITHOUT_ANSWER) {
                connection.beforeSubmit = { records, _ -> if (records.any { it.id == id }) throw SyncTransportFailure.Unreachable("offline") }
                if (sent == Sent.COPY_WITHOUT_ANSWER) connection.loseNextReply { SyncTransportFailure.Unreachable("no reply") }
                engine.sync(bypassingBackoff = true)
                assertEquals(setOf("mine", "theirs"), backend.held().values.mapNotNull(::contentOf).toSet())
            }
            assertEquals(1, device.journal.conflictDependencies.size, "$sent")

            device.library.replaceSnippets(file(device.library.ordinary, older))
            device.marker.write()
            device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 1.0, RecoveryContext.LocalLibraryQuarantine)
            val restarted = device.relaunched(4)
            restarted.sync()
            assertNotNull(restarted.recoveryAction)
            restarted.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
            repeat(3) { restarted.sync(bypassingBackoff = true) }
            val shown = device.library.bodies().values.toSet()
            val held = backend.held().values.filter { !it.deleted }.mapNotNull(::contentOf).toSet()
            val place = "$sent, $name"
            if (!shown.containsAll(setOf("mine", "theirs")) || shown != held) wrong.add("$place: here $shown, there $held")
            if (restarted.state.value !is SyncEngineState.Idle || !device.journal.isEmpty) wrong.add("$place: ${restarted.state.value}, ${device.journal}")
        }
        assertEquals(emptyList(), wrong)
    }

    /**
     * A sealed conflict copy that was not sent has been made ordinary, and then `snippets.json` is lost.
     * The vault still has the receipt that the copy was installed, and that is no proof of a deletion.
     */
    @Test fun aSealedCopyThatWasMadeOrdinaryOutlivesTheLibraryFile() = engineTest {
        for (isNoted in listOf(false, true)) {
            val backend = InMemoryTransport()
            val conflict = SecureConflict()
            val copy = conflict.variant.copyId
            val device = fileDevice(a, backend, TestVault.SHARED)
            backend.seed(listOf(seal(conflict.survivor)))
            val offline = HookedTransport(backend).apply { beforeSubmit = { _, _ -> throw SyncTransportFailure.Unreachable("offline") } }
            val engine = device.engine(0, offline)
            engine.sync()
            assertTrue(copy in device.library.liveIds && copy !in backend.held())
            val text = device.library.body(copy)
            device.library.demote(copy)
            if (isNoted) engine.sync(bypassingBackoff = true)
            assertEquals(listOf(copy), device.library.ordinary.map { it.id })
            assertTrue(copy in device.library.snapshot(device.base).installedConflictPrerequisiteHashes, "there is nothing to test")

            device.library.replaceSnippets(emptyList())
            device.marker.write()
            device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 1.0, RecoveryContext.LocalLibraryQuarantine)
            val restarted = device.relaunched(4)
            restarted.sync()
            restarted.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
            repeat(3) { restarted.sync(bypassingBackoff = true) }
            assertIdle(restarted.state.value)
            assertTrue(copy in device.library.liveIds, "noted $isNoted: it is gone here")
            assertEquals(text, device.library.body(copy))
            assertEquals(false, backend.held().getValue(copy).deleted)
        }
    }
}
