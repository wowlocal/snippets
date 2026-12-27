package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.ConflictCopies
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A conflict copy that is in a conflict itself, and is ordered before its source once more, because
 * the online library was replaced or the user changed the provider. It still carries its own losing
 * version then. That goes out as a record of its own first, and the copy without it.
 */
class NestedCopyTest : NestedCopyHistories(MakeUserDevice.OVER_FILES)

/** The same over whatever library a device is given. */
abstract class NestedCopyHistories internal constructor(private val makeDevice: MakeUserDevice) {

    private fun afterEveryReset(isUnlocked: Boolean = true, test: suspend EngineTestScope.(NestedCopyWorld) -> Unit) {
        for (trigger in ResetTrigger.entries) {
            try {
                engineTest(seconds = 120) {
                    val world = NestedCopyWorld(this, makeDevice)
                    world.conflictInsideACopy()
                    world.reset(trigger, isUnlocked)
                    test(world)
                }
            } catch (failure: Throwable) {
                throw AssertionError("$trigger: $failure", failure)
            }
        }
    }

    @Test fun theLosingVersionIsSentBeforeTheCopyThatCarriedIt() = afterEveryReset { world ->
        assertIdle(world.settled(world.engine))
        assertEquals(listOf(world.second, world.copy, world.source), world.order())
        world.assertEnd("third", "other", "typed there", "typed here")
    }

    private fun refusing(world: NestedCopyWorld, code: String = "quota_exceeded") {
        world.backend.refuses = { envelope -> code.takeIf { envelope.id == world.second && !envelope.deleted } }
    }

    /** Only the pair waits, the state is the one of any record the backend refuses, and nothing has to be done again after it. */
    @Test fun aLosingVersionTheBackendRefusesHoldsBackOnlyItsPair() = afterEveryReset { world ->
        refusing(world)
        val refused = SyncEngineState.NeedsAttention(SyncEngineState.NeedsAttention.Cause.BackendRefused("quota_exceeded"))
        assertEquals<SyncEngineState>(refused, world.settled(world.engine))
        assertEquals(setOf(world.other), world.held().keys)
        world.edit(world.sender, world.other, "other, edited")
        world.settled(world.engine)
        assertEquals("other, edited", contentOf(world.held()[world.other]))
        assertEquals(setOf("third", "other, edited", "typed there", "typed here"), world.sender.library.bodies().values.toSet())

        world.backend.refuses = { null }
        world.assertEnd("third", "other, edited", "typed there", "typed here", withPeer = false)
    }

    /** All three are named, also after a restart, with the reasons the app has for them. */
    @Test fun aLosingVersionThatIsTooLargeForTheBackendIsNamedWithItsPair() = afterEveryReset { world ->
        refusing(world, SyncHoldReason.RECORD_TOO_LARGE.code)
        val expected = mapOf(
            world.second to SyncHoldReason.RECORD_TOO_LARGE, world.copy to SyncHoldReason.CONFLICT_TOO_LARGE,
            world.source to SyncHoldReason.CONFLICT_TOO_LARGE,
        )
        repeat(2) {
            world.settled(world.engine)
            assertEquals(expected, world.engine.heldRecords.value)
            assertEquals(setOf(world.other), world.held().keys)
            world.engine = world.sender.relaunched(followUpRounds = 2)
        }
        world.backend.refuses = { null }
        world.assertEnd("third", "other", "typed there", "typed here")
    }

    @Test fun anEditOfTheCopyFollowsOnceItsLosingVersionIsOnline() = afterEveryReset { world ->
        refusing(world)
        world.settled(world.engine)
        world.edit(world.sender, world.copy, "typed here, edited")
        world.settled(world.engine)
        assertNull(world.held()[world.copy])
        world.backend.refuses = { null }
        world.assertEnd("third", "other", "typed there", "typed here, edited")
        assertEquals("typed here, edited", world.peer.library.body(world.copy))
    }

    @Test fun deletingTheCopyDoesNotKeepTheOtherTextHere() = afterEveryReset { world ->
        refusing(world)
        world.settled(world.engine)
        world.later()
        world.sender.library.delete(world.copy)
        world.engine.noteUserDeletions(setOf(world.copy))
        world.settled(world.engine)
        world.backend.refuses = { null }
        world.assertEnd("third", "other", "typed there", withPeer = false)
        assertTrue(assertNotNull(world.held()[world.copy]).deleted)
    }

    @Test fun deletingTheSourceDoesNotKeepTheOthersHere() = afterEveryReset { world ->
        refusing(world)
        world.settled(world.engine)
        world.later()
        world.sender.library.delete(world.source)
        world.engine.noteUserDeletions(setOf(world.source))
        world.settled(world.engine)
        world.backend.refuses = { null }
        world.assertEnd("other", "typed there", "typed here", withPeer = false)
    }

    @Test fun aDeletedLosingVersionStaysDeletedAndThePairGoesOut() = afterEveryReset { world ->
        refusing(world)
        world.settled(world.engine)
        world.later()
        world.sender.library.delete(world.second)
        world.engine.noteUserDeletions(setOf(world.second))
        world.settled(world.engine)
        world.backend.refuses = { null }
        world.assertEnd("third", "other", "typed here", withPeer = false)
    }

    /**
     * The copy of an ordinary sealed conflict, which was sealed anew after the change of the provider. The receipt in
     * the vault is of the seal before, and says nothing about its absence then; the journal has seen it there.
     */
    @Test fun aDeletedCopyOfASealedConflictStaysDeleted() {
        for (trigger in ResetTrigger.entries) engineTest(seconds = 120) {
            val world = NestedCopyWorld(this, makeDevice)
            world.conflict()
            world.reset(trigger)
            world.backend.refuses = { envelope -> "quota_exceeded".takeIf { envelope.id == world.copy && !envelope.deleted } }
            world.settled(world.engine)
            world.later()
            world.sender.library.delete(world.copy)
            world.engine.noteUserDeletions(setOf(world.copy))
            world.settled(world.engine)
            assertTrue(world.copy !in world.sender.library.liveIds, "$trigger")
            world.backend.refuses = { null }
            world.assertEnd("third", "other", withPeer = false)
        }
    }

    /** After a change of the provider its copy has to be sealed again, which takes the key. Everything else goes on. */
    @Test fun aLockedVaultHoldsBackOnlyThePair() = afterEveryReset(isUnlocked = false) { world ->
        world.settled(world.engine)
        world.edit(world.sender, world.other, "other, edited")
        world.settled(world.engine)
        assertEquals("other, edited", contentOf(world.held()[world.other]))
        world.sender.library.isUnlocked = true
        world.assertEnd("third", "other, edited", "typed there", "typed here", withPeer = false)
    }

    /**
     * The copy of a sealed losing version always fits: what a record may carry is less than what may be sent. A
     * larger one is not merged at all, so there is no pair that waits for it.
     */
    @Test fun theLargestLosingVersionACopyCanCarryIsSent() {
        for (trigger in ResetTrigger.entries) engineTest(seconds = 120) {
            val world = NestedCopyWorld(this, makeDevice)
            val large = "x".repeat(290_000)
            world.conflictInsideACopy(there = large)
            val carrier = world.sender.library.files.vault!!.record(world.copy)!!.x.values.sumOf { it.textOrNull?.length ?: 0 }
            assertTrue(carrier * 3 / 4 > ConflictCopies.MAXIMUM_CONTENT_CONFLICT_VARIANT_BYTES * 70 / 100, "only $carrier")
            world.reset(trigger)
            assertIdle(world.settled(world.engine))
            assertEquals(emptyMap(), world.engine.heldRecords.value)
            world.assertEnd("third", "other", large, "typed here")
        }
    }
}
