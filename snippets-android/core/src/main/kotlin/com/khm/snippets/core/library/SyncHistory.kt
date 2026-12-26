package com.khm.snippets.core.library

import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.projection.ProjectionSidecarFile
import com.khm.snippets.core.projection.ProjectionSidecarLoad
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.sync.base.SyncBaseFile
import com.khm.snippets.core.sync.base.SyncBaseLoad
import com.khm.snippets.core.sync.journal.SyncJournalFile
import com.khm.snippets.core.sync.journal.SyncJournalLoad
import com.khm.snippets.core.wire.SyncEnvelope

/**
 * What the sync files say about a `snippets.json` that is not there. They are written after the
 * library, so an ordinary snippet they name was in a file once.
 *
 * Blocks on file I/O.
 */
internal class SyncHistory(private val locations: StorageLocations, private val io: DurableFileIo) {

    /**
     * Whether this device had ordinary snippets when it last synced, with any provider. A library
     * without any may never have been written, and nothing of it could be taken for deleted. A
     * file that cannot be read may name some.
     */
    fun namesOrdinarySnippets(): Boolean = sidecarNamesSome() || providers().any { it == null || namesSome(it) }

    private fun sidecarNamesSome(): Boolean = when (val load = ProjectionSidecarFile(locations, io).load()) {
        is ProjectionSidecarLoad.Missing -> false
        is ProjectionSidecarLoad.Loaded -> load.sidecar.envelopes.values.any(::isOrdinary)
        is ProjectionSidecarLoad.Unsupported, is ProjectionSidecarLoad.Unreadable -> true
    }

    /** `null` stands for a folder that cannot be listed. */
    private fun providers(): List<ProtocolLocations?> {
        if (!io.exists(locations.syncProvidersFolder)) return emptyList()
        val names = locations.syncProvidersFolder.list() ?: return listOf(null)
        return names.mapNotNull(locations::protocolLocations)
    }

    private fun namesSome(provider: ProtocolLocations): Boolean {
        val isInBase = when (val load = SyncBaseFile(locations, provider, io).load()) {
            is SyncBaseLoad.Missing -> false
            is SyncBaseLoad.Loaded -> load.base.envelopes.values.any(::isOrdinary)
            is SyncBaseLoad.Unsupported, is SyncBaseLoad.Unreadable -> true
        }
        return isInBase || when (val load = SyncJournalFile(locations, provider, io).load()) {
            is SyncJournalLoad.Missing -> false
            is SyncJournalLoad.Loaded -> load.journal.entries.values.any { isOrdinary(it.desired) }
            is SyncJournalLoad.Unsupported, is SyncJournalLoad.Unreadable -> true
        }
    }

    private fun isOrdinary(envelope: SyncEnvelope) = !envelope.deleted && !envelope.secure
}
