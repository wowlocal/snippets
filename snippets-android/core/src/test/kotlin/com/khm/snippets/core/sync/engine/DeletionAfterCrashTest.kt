package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The process dies after a fetched version was written to the library and before `base.json` says
 * so. The user opens the app, sees that version and deletes the snippet.
 */
class DeletionAfterCrashTest {
    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"
    private val id = UUID(0, 1)
    private val follows = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS

    /** Sealing the same text again gives other bytes. */
    private val versions = HashMap<Pair<String, Boolean>, SyncEnvelope>()

    private fun version(content: String, ms: Long, secure: Boolean): SyncEnvelope = versions.getOrPut(content to secure) {
        if (secure) TestVault.SHARED.envelope(id, content, ms, b) else MergeFixtures.plainEnvelope(id, ms, b, content, name = "Name")
    }

    private class World(val device: SimpleFileDevice, val backend: InMemoryTransport)

    /**
     * Version "two" of the snippet arrives, and the process dies at [step], which has not happened then.
     *
     * @param isKnown whether this device has version "one" already.
     */
    private suspend fun EngineTestScope.dyingAt(step: String, isKnown: Boolean, secure: Boolean = false): World {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend, TestVault.SHARED)
        if (isKnown) backend.seed(listOf(seal(version("one", 1_000, secure))))
        assertIdle(device.engine(follows).sync())
        backend.seed(listOf(seal(version("two", 2_000, secure))))
        var isReached = false
        device.disk.beforeStep = {
            // The base is written for other reasons, too.
            if (it == "library:apply") isReached = true
            if (it == step && isReached) throw ProcessDeath()
        }
        val death = runCatching { device.engine(follows).sync() }.exceptionOrNull()
        assertTrue(death is ProcessDeath, "$death")
        device.disk.beforeStep = {}
        device.library.restart()
        return World(device, backend)
    }

    private fun everyKind(test: suspend EngineTestScope.(isKnown: Boolean, secure: Boolean) -> Unit) {
        for (isKnown in listOf(true, false)) for (secure in listOf(false, true)) engineTest { test(isKnown, secure) }
    }

    @Test fun theDeletionOfAVersionThatHasJustArrivedStays() = everyKind { isKnown, secure ->
        for (isNoted in listOf(true, false)) {
            val world = dyingAt("write:base.json", isKnown, secure)
            assertEquals("two", world.device.library.body(id))
            world.device.library.delete(id)
            val engine = world.device.relaunched(follows)
            if (isNoted) engine.noteUserDeletions(setOf(id))
            assertIdle(engine.sync())
            assertIdle(engine.sync())
            val case = "known $isKnown, secure $secure, noted $isNoted"
            assertEquals(emptySet(), world.device.library.liveIds, "$case: it came back")
            assertTrue(world.backend.held().getValue(id).deleted, "$case: the others still have it")
            assertTrue(world.device.journal.isEmpty, case)
        }
    }

    @Test fun theDeletionStaysAfterAnEditOfTheArrivedVersion() = everyKind { isKnown, secure ->
        val world = dyingAt("write:base.json", isKnown, secure)
        world.device.library.edit(id, isPinned = true)
        // The pinned version is written down, and not sent.
        val offline = HookedTransport(world.backend).apply { beforeSubmit = { _, _ -> throw SyncTransportFailure.Unreachable("offline") } }
        world.device.disk.revive()
        world.device.engine(follows, offline).sync()
        world.device.library.delete(id)
        val engine = world.device.relaunched(follows)
        engine.noteUserDeletions(setOf(id))
        assertIdle(engine.sync())
        assertEquals(emptySet(), world.device.library.liveIds)
        assertTrue(world.backend.held().getValue(id).deleted)
    }

    @Test fun anEditOfTheArrivedVersionIsNoConflictWithIt() = everyKind { isKnown, secure ->
        // Nor with what somebody else makes of it meanwhile.
        for (isEditedElsewhere in listOf(false, true)) {
            val world = dyingAt("write:base.json", isKnown, secure)
            if (isEditedElsewhere) {
                world.device.library.edit(id, isPinned = true)
                world.backend.seed(listOf(seal(version("three", 3_000, secure))))
            } else {
                world.device.library.edit(id, body = "mine")
            }
            val engine = world.device.relaunched(follows)
            repeat(2) { assertIdle(engine.sync()) }
            assertEquals(mapOf(id to if (isEditedElsewhere) "three" else "mine"), world.device.library.bodies(), "there is a conflict copy")
            assertEquals(setOf(id), world.backend.held().keys)
            assertTrue(world.device.journal.isEmpty)
        }
    }

    @Test fun aVersionTheUserHasNotSeenBeatsTheDeletionOfTheOneBefore() = everyKind { isKnown, secure ->
        val world = dyingAt("library:apply", isKnown, secure)
        assertEquals("one".takeIf { isKnown }, world.device.library.liveIds.firstOrNull()?.let(world.device.library::body))
        if (isKnown) world.device.library.delete(id)
        val engine = world.device.relaunched(follows)
        if (isKnown) engine.noteUserDeletions(setOf(id))
        assertIdle(engine.sync())
        assertEquals("two", world.device.library.body(id))
        assertFalse(world.backend.held().getValue(id).deleted)
    }

    @Test fun anEditMadeElsewhereAfterTheDeletedVersionStillWins() = everyKind { isKnown, secure ->
        val world = dyingAt("write:base.json", isKnown, secure)
        world.device.library.delete(id)
        world.backend.seed(listOf(seal(version("three", 3_000, secure))))
        val engine = world.device.relaunched(follows)
        engine.noteUserDeletions(setOf(id))
        assertIdle(engine.sync())
        assertEquals("three", world.device.library.body(id))
        assertEquals(version("three", 3_000, secure).envelopeHash(), world.backend.held().getValue(id).envelopeHash())
    }

    @Test fun theDeletionIsOfTheVersionTheUserSaw() = everyKind { isKnown, secure ->
        val world = dyingAt("write:base.json", isKnown, secure)
        world.device.library.delete(id)
        val engine = world.device.relaunched(follows)
        engine.noteUserDeletions(setOf(id))
        assertIdle(engine.sync())
        val deletion = world.backend.held().getValue(id)
        // Another device follows a deletion that names what it has, and one with a later clock.
        assertTrue(version("two", 2_000, secure).envelopeHash() in deletion.userInitiatedDeletionAncestorHashes)
        assertTrue(deletion.hlc > version("two", 2_000, secure).hlc)
    }

    @Test fun aDeletionThatIsTakenBackLeavesTheVersionAsItWas() = everyKind { isKnown, secure ->
        val world = dyingAt("write:base.json", isKnown, secure)
        val deleted = world.device.library.delete(id)
        // The round writes the deletion down and gets no further.
        world.device.disk.revive()
        val offline = HookedTransport(world.backend).apply { beforeSubmit = { _, _ -> throw SyncTransportFailure.Unreachable("offline") } }
        world.device.engine(follows, offline).apply { noteUserDeletions(setOf(id)) }.sync()
        assertTrue(world.device.journal.entry(id)!!.desired.deleted)
        world.device.library.restore(deleted)
        assertIdle(world.device.relaunched(follows).sync())
        assertEquals(setOf(id), world.device.library.liveIds.toSet())
        assertEquals("two", world.device.library.body(id))
        assertFalse(world.backend.held().getValue(id).deleted)
    }

    /** The library was written and the sidecar was not: nothing tells what the user has seen, and nothing is lost. */
    @Test fun withoutProofTheSnippetComesBack() = everyKind { isKnown, secure ->
        val world = dyingAt("library:sidecar", isKnown, secure)
        assertEquals("two", world.device.library.body(id))
        world.device.library.delete(id)
        val engine = world.device.relaunched(follows)
        engine.noteUserDeletions(setOf(id))
        assertIdle(engine.sync())
        assertEquals("two", world.device.library.body(id))
    }
}
