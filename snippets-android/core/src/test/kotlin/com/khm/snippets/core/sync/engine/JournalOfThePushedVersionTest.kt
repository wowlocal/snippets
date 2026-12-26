package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.sync.base.SyncBaseCodec
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.VaultFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The app is updated in the middle of a conflict, and `journal.json` is of schema 5, from before
 * `seen` and `missingFromRecovery`. The new version finishes what the old one began.
 */
class JournalOfThePushedVersionTest {
    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"
    private val id = UUID(0, 1)
    private val follows = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS

    internal enum class Stage(val texts: Set<String>) {
        /** Neither the copy nor its source was sent. */
        NOTHING_SENT(setOf("old", "theirs")),

        /** The same, and the user has edited both since. */
        EDITED(setOf("old, edited", "mine")),
        COPY_WITHOUT_ANSWER(setOf("old", "theirs")),
        COPY_ACCEPTED(setOf("old", "theirs")),
        SOURCE_WITHOUT_ANSWER(setOf("old", "theirs")),

        /** The copy was accepted, and the user has deleted it since. */
        COPY_DELETED(setOf("theirs")),

        /** The process died after "theirs" had reached the library and before the base had it. */
        ARRIVED(setOf("theirs")),

        /** Both versions are sealed, and the sealed copy was not sent. */
        SEALED(emptySet()),
    }

    private suspend fun EngineTestScope.updatedAt(stage: Stage): Pair<SimpleFileDevice, InMemoryTransport> {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend, TestVault.SHARED)
        if (stage == Stage.SEALED) {
            backend.seed(listOf(seal(SecureConflict().survivor)))
            device.engine(followUpRounds = 0).sync()
            return device to backend
        }
        val theirs = MergeFixtures.plainEnvelope(id, 1_800_000_000_000, b, "theirs", name = "Name")
        if (stage == Stage.ARRIVED) {
            backend.seed(listOf(seal(theirs)))
            var isReached = false
            device.disk.beforeStep = {
                if (it == "library:apply") isReached = true
                if (it == "write:base.json" && isReached) throw ProcessDeath()
            }
            runCatching { device.engine(follows).sync() }
            device.disk.beforeStep = {}
            device.disk.revive()
            device.library.restart()
            return device to backend
        }
        device.library.add(id, "old", name = "Name")
        backend.seed(listOf(seal(theirs)))
        val connection = HookedTransport(backend)
        connection.beforeSubmit = { records, _ -> if (records.none { it.id == id }) throw SyncTransportFailure.Unreachable("offline") }
        val engine = device.engine(follows, connection)
        engine.sync()
        val copy = device.library.liveIds.single { it != id }
        when (stage) {
            Stage.NOTHING_SENT -> Unit
            Stage.EDITED -> {
                device.library.edit(id, body = "mine")
                device.library.edit(copy, body = "old, edited")
                engine.sync(bypassingBackoff = true)
            }
            Stage.COPY_WITHOUT_ANSWER, Stage.COPY_ACCEPTED, Stage.COPY_DELETED -> {
                connection.beforeSubmit = { records, _ -> if (records.any { it.id == id }) throw SyncTransportFailure.Unreachable("offline") }
                if (stage == Stage.COPY_WITHOUT_ANSWER) connection.loseNextReply { SyncTransportFailure.Unreachable("no reply") }
                engine.sync(bypassingBackoff = true)
                if (stage == Stage.COPY_DELETED) {
                    device.library.delete(copy)
                    engine.noteUserDeletions(setOf(copy))
                    engine.sync(bypassingBackoff = true)
                }
            }
            else -> {
                var isLost = false
                connection.beforeSubmit = { records, _ ->
                    if (records.any { it.id == id } && !isLost) {
                        isLost = true
                        connection.loseNextReply { SyncTransportFailure.Unreachable("no reply") }
                    } else if (isLost) {
                        throw SyncTransportFailure.Unreachable("offline")
                    }
                }
                engine.sync(bypassingBackoff = true)
            }
        }
        return device to backend
    }

    /** The journals, for a comparison with those that the pushed version writes in the same places. */
    internal fun journals(): Map<Stage, String> {
        val journals = LinkedHashMap<Stage, String>()
        for (stage in Stage.entries) engineTest {
            val (device, _) = updatedAt(stage)
            journals[stage] = String(device.disk.bytes(device.provider.journalFile)!!)
        }
        return journals
    }

    /**
     * Everything a device and its backend have at each stage, for `fixtures/journal/pushed-states.json`. That file
     * was written by the pushed version itself, commit 8cd46736, with this class copied into its tests.
     * [StatesOfThePushedVersionTest] goes on from there.
     */
    internal fun states(): String {
        val states = LinkedHashMap<String, JsonElement>()
        for (stage in Stage.entries) engineTest {
            val (device, backend) = updatedAt(stage)
            val root = device.storage.syncStateFile.parentFile.parentFile
            states[stage.name] = JsonObject(
                linkedMapOf(
                    "disk" to JsonObject(
                        device.disk.files().sortedBy { it.path }
                            .associate { it.relativeTo(root).invariantSeparatorsPath to JsonPrimitive(Base64.getEncoder().encodeToString(device.disk.bytes(it)!!)) },
                    ),
                    "snippets" to JsonPrimitive(String(SnippetLibraryCodec.encode(device.library.files.snippets))),
                    "vault" to JsonPrimitive(String(VaultFile.encode(device.library.files.vault!!))),
                    "sidecar" to JsonPrimitive(String(SyncBaseCodec.encode(device.library.sidecar!!.base))),
                    "backend" to JsonArray(
                        backend.snapshot.map {
                            JsonObject(
                                linkedMapOf(
                                    "id" to JsonPrimitive(it.id.toString()), "rev" to JsonPrimitive(it.rev), "deleted" to JsonPrimitive(it.deleted),
                                    "blob" to JsonPrimitive(Base64.getEncoder().encodeToString(it.blob)),
                                    "version" to JsonPrimitive(String(it.recordVersion!!.data)),
                                ),
                            )
                        },
                    ),
                ),
            )
        }
        return Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), JsonObject(states))
    }

    @Test fun aConflictBegunByThePushedVersionIsFinished() {
        for (stage in Stage.entries) engineTest {
            val (device, backend) = updatedAt(stage)
            val written = String(device.disk.bytes(device.provider.journalFile)!!)
            val number = Regex("(?m)^  \"schemaVersion\" : 6")
            assertEquals(1, number.findAll(written).count(), "$stage")
            assertTrue("\"seen\"" !in written && "\"missingFromRecovery\"" !in written, "$stage")
            assertTrue(!device.journal.isEmpty, "$stage: there is nothing to test")
            assertEquals(stage != Stage.ARRIVED, device.journal.conflictDependencies.isNotEmpty(), "$stage")
            val before = device.journal
            device.disk.put(device.provider.journalFile, written.replace(number, "  \"schemaVersion\" : 5").toByteArray())
            assertEquals(before, device.journal, "$stage")

            val engine = device.relaunched(follows)
            repeat(3) { engine.sync(bypassingBackoff = true) }
            assertIdle(engine.state.value)
            assertTrue(device.journal.isEmpty, "$stage: ${device.journal}")
            if (stage == Stage.SEALED) {
                assertEquals(2, device.library.liveIds.size)
                assertEquals(device.library.liveIds, backend.held().values.filter { !it.deleted }.mapTo(HashSet()) { it.id })
            } else {
                assertEquals(stage.texts, device.library.bodies().values.toSet(), "$stage")
                assertEquals(stage.texts, backend.held().values.filter { !it.deleted }.mapNotNull(::contentOf).toSet(), "$stage")
            }
        }
    }
}
