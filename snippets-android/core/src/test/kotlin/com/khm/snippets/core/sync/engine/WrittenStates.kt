package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.sync.base.SyncBaseCodec
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.vault.VaultFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64

/**
 * Everything [device] and [backend] have, for a fixture. The code that writes the fixtures is copied into the
 * tests of an earlier version and run there, so it uses nothing that version does not have. [backendOf] and
 * [open] read them.
 */
internal fun writtenState(device: UserDevice, backend: InMemoryTransport): JsonObject {
    val root = device.storage.syncStateFile.parentFile.parentFile
    fun text(bytes: ByteArray) = JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
    return JsonObject(
        linkedMapOf(
            "disk" to JsonObject(
                device.disk.files().sortedBy { it.path }.associate { it.relativeTo(root).invariantSeparatorsPath to text(device.disk.bytes(it)!!) },
            ),
            "snippets" to JsonPrimitive(String(SnippetLibraryCodec.encode(device.library.files.snippets))),
            "vault" to JsonPrimitive(String(VaultFile.encode(device.library.files.vault!!))),
            "sidecar" to JsonPrimitive(String(SyncBaseCodec.encode(device.library.sidecar!!.base))),
            "backend" to JsonArray(
                backend.snapshot.map {
                    JsonObject(
                        linkedMapOf(
                            "id" to JsonPrimitive(it.id.toString()), "rev" to JsonPrimitive(it.rev), "deleted" to JsonPrimitive(it.deleted),
                            "blob" to text(it.blob), "version" to JsonPrimitive(String(it.recordVersion!!.data)),
                        ),
                    )
                },
            ),
        ),
    )
}
