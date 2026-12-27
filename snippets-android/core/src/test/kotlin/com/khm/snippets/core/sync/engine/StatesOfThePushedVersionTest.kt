package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.projection.LibrarySnapshot
import com.khm.snippets.core.projection.ProjectionSidecarFile
import com.khm.snippets.core.projection.ProjectionSidecarLoad
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.wire.WireRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The app is updated in the middle of a conflict. The files of the device, and what the backend has,
 * were written by the pushed version itself ([JournalOfThePushedVersionTest.states]). The new one opens
 * them as they are and finishes the conflict, and a device that starts empty gets every text as well.
 */
class StatesOfThePushedVersionTest {
    private val follows = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS
    private val states = Json.parseToJsonElement(javaClass.getResource("/fixtures/journal/pushed-states.json")!!.readText()).jsonObject

    private fun EngineTestScope.deviceOf(state: JsonObject, backend: InMemoryTransport): SimpleFileDevice =
        fileDevice("aaaaaaa1", backend, TestVault.SHARED).also { it.open(state) }

    @Test fun whatThePushedVersionBeganIsFinishedWithEveryText() {
        assertEquals(JournalOfThePushedVersionTest.Stage.entries.map { it.name }.toSet(), states.keys)
        for (stage in JournalOfThePushedVersionTest.Stage.entries) engineTest {
            val state = states.getValue(stage.name).jsonObject
            val backend = backendOf(state)
            val device = deviceOf(state, backend)
            val written = String(device.disk.bytes(device.provider.journalFile)!!)
            assertEquals(1, Regex("(?m)^  \"schemaVersion\" : 5").findAll(written).count(), "$stage")
            assertTrue(!device.journal.isEmpty, "$stage: there is nothing to test")
            assertEquals(stage != JournalOfThePushedVersionTest.Stage.ARRIVED, device.journal.conflictDependencies.isNotEmpty(), "$stage")

            val engine = device.relaunched(follows)
            repeat(3) { engine.sync(bypassingBackoff = true) }
            assertIdle(engine.state.value)
            assertTrue(device.journal.isEmpty, "$stage: ${device.journal}")
            val texts = if (stage == JournalOfThePushedVersionTest.Stage.SEALED) {
                setOf("winning secret from device B", "losing secret from device A")
            } else {
                stage.texts
            }
            assertEquals(texts, device.library.bodies().values.toSet(), "$stage")
            val other = fileDevice("bbbbbbb2", backend, TestVault.SHARED)
            assertIdle(other.engine(follows).sync())
            assertEquals(device.library.bodies(), other.library.bodies(), "$stage")
        }
    }
}

private fun JsonObject.text(name: String): String = getValue(name).jsonPrimitive.content
private fun bytes(base64: String): ByteArray = Base64.getDecoder().decode(base64)

/** What the backend of a [writtenState] has, with the versions it had. */
internal fun backendOf(state: JsonObject): InMemoryTransport {
    val backend = InMemoryTransport()
    for (record in state.getValue("backend").jsonArray.map { it.jsonObject }) {
        val stored = WireRecord(UUID.fromString(record.text("id")), record.text("rev"), record.getValue("deleted").jsonPrimitive.boolean, bytes(record.text("blob")))
        val version = SyncRecordVersion(record.text("version").toByteArray())
        // The backend counts its writes, and earlier versions of a record have used up numbers.
        var writes = 0
        do {
            backend.seed(listOf(stored))
            check(++writes < 100) { "the version cannot be reached" }
        } while (backend.snapshot.single { it.id == stored.id }.recordVersion != version)
    }
    return backend
}

/** The files of a [writtenState], as the app finds them after the update. */
internal fun SimpleFileDevice.open(state: JsonObject) {
    val root = storage.syncStateFile.parentFile.parentFile
    for ((path, data) in state.getValue("disk").jsonObject) disk.put(File(root, path), bytes(data.jsonPrimitive.content))
    library.open(
        LibrarySnapshot(SnippetLibraryCodec.decode(state.text("snippets").toByteArray()), VaultFile.decode(state.text("vault").toByteArray())),
        assertIs<ProjectionSidecarLoad.Loaded>(ProjectionSidecarFile.decode(FileRead.Bytes(state.text("sidecar").toByteArray()))).sidecar,
    )
}
