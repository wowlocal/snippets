package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Something is sent without an answer and taken back, and another device writes over what was sent. Then
 * the checkpoint is damaged and the user has it reviewed. What was taken back is a change of this device,
 * although it looks like the last version that both agreed on. (Simulation, seed 719214.)
 */
class UndoneDeletionTest {
    private val id = UUID(0, 1)

    /** Of the transport's checkpoint, of `base.json` beside a journal that still counts, and of an unreadable `base.json`. */
    private enum class Review { OF_THE_TRANSPORT, OF_THE_FILES, WITHOUT_A_BASE }

    private inner class World(private val scope: EngineTestScope, private val review: Review, isPeerLater: Boolean) {
        val backend = InMemoryTransport()
        val connection = HookedTransport(backend)
        val device = scope.fileDevice("bbbbbbb2", connection)
        private val peer = scope.fileDevice("aaaaaaa1", backend) { AppleTime.fromUnixMillis(if (isPeerLater) 1_790_000_060_000 else 1_790_000_000_000) }

        /** "mine" is on both devices. */
        suspend fun begin() {
            device.library.add(id, "mine", name = "Name")
            assertIdle(device.engine(2).sync())
            assertIdle(peer.engine(2).sync())
        }

        /** One round that sends without getting an answer, or does not get through at all. */
        suspend fun sendWithoutAnswer(arrives: Boolean = true) {
            if (arrives) {
                connection.loseNextReply { SyncTransportFailure.Unreachable("no reply") }
            } else {
                connection.beforeSubmit = { _, _ -> throw SyncTransportFailure.Unreachable("offline") }
            }
            val engine = device.relaunched(2)
            if (id !in device.library.liveIds) engine.noteUserDeletions(setOf(id))
            engine.sync()
            connection.beforeSubmit = { _, _ -> }
            assertNotNull(device.journal.entry(id)?.offered, "there is nothing to test")
        }

        suspend fun deleteAndUndo(arrives: Boolean = true) {
            val deleted = device.library.delete(id)!!
            sendWithoutAnswer(arrives)
            device.library.restore(deleted)
        }

        /** The other device takes what was sent. What it writes next is a change to that. */
        suspend fun peerFetches() = assertIdle(peer.engine(2).sync())

        suspend fun peerWrites(body: String) {
            peer.library.edit(id, body = body)
            repeat(2) { assertIdle(peer.engine(2).sync()) }
        }

        /** @param times how often the transport's checkpoint is found damaged, each time after the round has sent something. */
        suspend fun review(times: Int = 1) {
            var engine = device.relaunched(2)
            when (review) {
                Review.OF_THE_TRANSPORT -> {
                    connection.beforeFetch = { throw SyncTransportFailure.CheckpointUnreadable("damaged") }
                    repeat(times) {
                        assertHalted(engine.sync(bypassingBackoff = true), HaltReason.CHECKPOINT_UNREADABLE)
                        engine.performRecovery(engine.recoveryAction!!)
                    }
                    connection.beforeFetch = {}
                }
                // `CheckpointRepair`.
                Review.OF_THE_FILES, Review.WITHOUT_A_BASE -> {
                    val prior = device.base.takeIf { review == Review.OF_THE_FILES }
                    val library = device.library.projected(prior?.envelopes.orEmpty())
                    val repaired = SyncBase.repairingCheckpoint(prior, library, UUID(0, 9))
                    device.journal = device.journal.reconcileAfterReviewedLocalSnapshot(library, repaired, device.name, device.clock())
                    device.base = repaired
                    engine = device.relaunched(2)
                }
            }
            repeat(3) { assertIdle(engine.sync(bypassingBackoff = true)) }
        }

        suspend fun assertEnd(vararg texts: String) {
            assertIdle(peer.engine(2).sync())
            for (each in listOf(device, peer)) assertEquals(texts.sorted(), each.library.bodies().values.sorted(), each.name)
            assertEquals(texts.sorted(), with(scope) { backend.held() }.values.filter { !it.deleted }.mapNotNull(::contentOf).sorted())
        }
    }

    private fun afterEachReview(reviews: List<Review> = Review.entries, isPeerLater: Boolean = true, test: suspend World.() -> Unit) {
        for (review in reviews) {
            try {
                engineTest { World(this, review, isPeerLater).run { begin(); test() } }
            } catch (failure: Throwable) {
                throw AssertionError("$review: $failure", failure)
            }
        }
    }

    @Test fun anUndoneDeletionIsKeptBesideTheVersionOfAnotherDevice() = afterEachReview {
        deleteAndUndo()
        peerWrites("theirs")
        review()
        assertEnd("mine", "theirs")
    }

    /** The restored text goes out itself after the first review, and that does not hide the deletion. */
    @Test fun alsoWhenTheCheckpointIsDamagedAgain() = afterEachReview(listOf(Review.OF_THE_TRANSPORT)) {
        deleteAndUndo()
        peerWrites("theirs")
        review(times = 3)
        assertEnd("mine", "theirs")
    }

    @Test fun soIsAnUndoneEdit() = afterEachReview {
        device.library.edit(id, body = "typed and undone")
        sendWithoutAnswer()
        device.library.edit(id, body = "mine")
        peerFetches()
        peerWrites("theirs")
        review()
        assertEnd("mine", "theirs")
    }

    @Test fun anUndoneDeletionMakesNoCopyWhenNobodyElseWrote() = afterEachReview {
        deleteAndUndo()
        review()
        assertEnd("mine")
    }

    @Test fun norWhenTheDeletionNeverArrived() = afterEachReview {
        deleteAndUndo(arrives = false)
        review()
        assertEnd("mine")
    }

    /** Without a base nobody knows that "mine" was agreed on, and both stay, as in Swift. */
    @Test fun aReviewWithNothingUndoneMakesNoCopy() = afterEachReview(Review.entries - Review.WITHOUT_A_BASE) {
        peerWrites("theirs")
        review()
        assertEnd("theirs")
    }

    @Test fun aDeletionThatWasNotUndoneStays() = afterEachReview {
        device.library.delete(id)
        sendWithoutAnswer()
        review()
        assertEnd()
    }

    @Test fun norDoesTheOwnVersionComeBackBesideAnEditThatBeatsTheDeletion() = afterEachReview {
        device.library.delete(id)
        sendWithoutAnswer()
        peerWrites("theirs")
        review()
        assertEnd("theirs")
    }

    private suspend fun World.refused(diesAt: (List<String>) -> Boolean) {
        val before = device.library.ordinary
        device.library.edit(id, isPinned = true)
        sendWithoutAnswer(arrives = false)
        device.library.replaceSnippets(before)
        peerWrites("theirs")
        val steps = ArrayList<String>()
        device.disk.beforeStep = {
            steps.add(it)
            if (diesAt(steps)) throw ProcessDeath()
        }
        runCatching { device.relaunched(2).sync() }
        device.disk.beforeStep = {}
        device.disk.revive()
        assertEquals("theirs", device.library.body(id))
        assertNotNull(device.journal.entry(id)?.offered, "there is nothing to test")
        peerWrites("theirs, later")
        review()
        assertEnd("theirs, later")
    }

    /**
     * The offer was refused, and the version that was there instead is in the library, but not in the base.
     * The process died in between. What follows that version cannot have replaced the offer.
     */
    @Test fun anOfferThatWasRefusedMakesNoCopy() = afterEachReview(Review.entries - Review.WITHOUT_A_BASE) {
        refused { steps -> "library:apply" in steps && steps.last() == "write:base.json" }
    }

    /**
     * The same, once it is in the base, and with a clock of its own from the merge, so that nobody takes it for
     * what was fetched. A repair of the files does not have the generations to tell, and would keep both.
     */
    @Test fun norWhenTheBaseKnowsAlready() = afterEachReview(listOf(Review.OF_THE_TRANSPORT), isPeerLater = false) {
        refused { steps -> "write:base.json" in steps && steps.last() == "write:journal.json" }
    }
}
