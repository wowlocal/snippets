package com.khm.snippets.core.sync.app

import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.LibrarySyncFailure
import com.khm.snippets.core.projection.ProjectionSidecar
import com.khm.snippets.core.projection.SecureMoves
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseLoad
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.SyncJournalLoad
import com.khm.snippets.core.vault.PreparedSecureForget
import com.khm.snippets.core.vault.PreparedSecureMove
import com.khm.snippets.core.vault.SecureForgetRefused
import com.khm.snippets.core.vault.SecureMoveRefused
import com.khm.snippets.core.vault.SecureSyncBookkeeping
import com.khm.snippets.core.vault.VaultRecord
import java.io.IOException
import java.util.UUID

/**
 * The sync files the vault has to respect, over the sidecar and the files of the selected
 * provider (`transitionEnvelope`, `forgetEverything` and the history checks of
 * `SecureSnippetStore.swift`).
 *
 * @param selected the provider that is selected now, whether or not sync is on; its files
 *   speak for this library. `null` without one.
 * @param deviceId the id of this install, known once the store has begun to load.
 */
class SyncBookkeeping(
    private val storage: StorageLocations,
    private val metadata: ProjectionMetadata,
    private val deviceId: () -> String,
    private val io: DurableFileIo = DurableFileIo.Default,
    private val selected: () -> ProtocolLocations?,
) : SecureSyncBookkeeping {

    private fun files(provider: ProtocolLocations) = ProviderFiles(storage, provider, io)

    override fun hasSecureSyncHistory(): Boolean {
        val sidecar = try {
            metadata.load()
        } catch (_: LibrarySyncFailure) {
            return true
        }
        if (sidecar?.holdsSecureHistory == true) return true
        return when (val base = selected()?.let { files(it).base.load() }) {
            null, is SyncBaseLoad.Missing -> false
            is SyncBaseLoad.Loaded -> ProjectionSidecar.holdsSecureHistory(base.base.envelopes.values)
            is SyncBaseLoad.Unsupported, is SyncBaseLoad.Unreadable -> true
        }
    }

    override fun hasPendingSecureConflicts(): Boolean {
        val sidecar = try {
            metadata.load()
        } catch (_: LibrarySyncFailure) {
            return true
        }
        if (sidecar?.holdsUnresolvedConflicts == true) return true
        return when (val journal = selected()?.let { files(it).journal.load() }) {
            null, is SyncJournalLoad.Missing -> false
            is SyncJournalLoad.Loaded -> journal.journal.carrierSourcesAwaitingMaterialization.isNotEmpty()
            is SyncJournalLoad.Unsupported, is SyncJournalLoad.Unreadable -> true
        }
    }

    // Moves between the files

    override fun prepareMove(snippets: List<Snippet>, records: List<VaultRecord>, vaultKid: String, id: UUID): PreparedSecureMove {
        val sidecar = try {
            metadata.load() ?: ProjectionSidecar.EMPTY
        } catch (failure: LibrarySyncFailure) {
            throw SecureMoveRefused("sync metadata cannot be used: ${failure.problem}")
        }
        val agreed = when (val pair = selected()?.let { files(it).load() }) {
            null -> SyncBase.EMPTY
            is ProviderFiles.Pair.Usable -> (pair.journal ?: SyncJournal.EMPTY).projectionKnowledge(pair.base ?: SyncBase.EMPTY)
            is ProviderFiles.Pair.TooNew -> throw SecureMoveRefused("sync bookkeeping is newer than this build")
            is ProviderFiles.Pair.Broken -> throw SecureMoveRefused("sync bookkeeping cannot be used: ${pair.problem}")
        }
        val source = SecureMoves.source(id, snippets, records, vaultKid, deviceId(), sidecar.envelopes, agreed.envelopes)
        return object : PreparedSecureMove {
            override val sourceHlc: Hlc get() = source.hlc

            override fun persistPromotionDestination(destination: VaultRecord, origin: String): VaultRecord {
                val promotion = SecureMoves.promotion(source, destination, vaultKid, origin)
                persist(sidecar.recording(listOf(promotion.envelope)))
                return promotion.record
            }

            override fun persistDemotionSource() = persist(sidecar.recording(listOf(source)))
        }
    }

    private fun persist(sidecar: ProjectionSidecar) = try {
        metadata.writeInsideTransaction(sidecar)
    } catch (failure: IOException) {
        throw SecureMoveRefused("sync metadata could not be saved: ${failure.javaClass.simpleName}")
    }

    // Removing the vault

    /**
     * Swift prunes the files of the active provider. Here those of every other one as well, as
     * far as they can be read: whoever returns to such a provider later would otherwise send the
     * records that were removed from this phone alone as deletions.
     */
    override fun prepareForget(forgottenIds: Set<UUID>, records: List<VaultRecord>, vaultKid: String?): PreparedSecureForget {
        val active = selected()
        val pruned = ArrayList<PrunedProvider>()
        if (active != null) {
            val files = files(active)
            when (val pair = files.load()) {
                is ProviderFiles.Pair.TooNew -> throw SecureForgetRefused("sync bookkeeping is newer than this build")
                is ProviderFiles.Pair.Broken -> throw SecureForgetRefused("sync bookkeeping cannot be used: ${pair.problem}")
                is ProviderFiles.Pair.Usable -> if (!pair.isEmpty) pruned.add(prune(files, pair, forgottenIds))
            }
        }
        for (provider in ProviderFiles.all(storage)) {
            if (provider == active) continue
            val files = files(provider)
            // One that cannot be read can only be used after a repair, and that takes no absence for a deletion.
            val pair = files.load() as? ProviderFiles.Pair.Usable ?: continue
            if (!pair.isEmpty) pruned.add(prune(files, pair, forgottenIds))
        }

        val sidecarBefore = metadata.read()
        val sidecar = try {
            metadata.decode(sidecarBefore)?.forgettingVault(forgottenIds)
        } catch (failure: LibrarySyncFailure) {
            throw SecureForgetRefused("sync metadata cannot be used: ${failure.problem}")
        }
        return object : PreparedSecureForget {
            // The sidecar first: after a crash the vault and the complete protocol state are still there.
            override fun writePrunedState() = try {
                if (sidecar != null) metadata.writeInsideTransaction(sidecar)
                for (provider in pruned) provider.files.writeInsideTransaction(provider.base, provider.journal)
            } catch (failure: IOException) {
                throw SecureForgetRefused("sync bookkeeping could not be saved: ${failure.javaClass.simpleName}")
            }

            override fun rollback(): List<String> = pruned.asReversed().flatMap { it.original.restore() } +
                listOfNotNull(ProviderFiles.restoring("sync metadata") { metadata.restore(sidecarBefore, storage.tmpFolder) })
        }
    }

    private class PrunedProvider(
        val files: ProviderFiles,
        val base: SyncBase,
        val journal: SyncJournal,
        val original: ProviderFiles.Original,
    )

    private fun prune(files: ProviderFiles, pair: ProviderFiles.Pair.Usable, forgottenIds: Set<UUID>): PrunedProvider {
        val journal = (pair.journal ?: SyncJournal.EMPTY).forgetSecureIntent(forgottenIds)
        val base = ProjectionSidecar.forgettingVault(pair.base ?: SyncBase.EMPTY, forgottenIds)
        return PrunedProvider(
            files,
            // A full fetch, so that the vault can come back once the user wants it. The versions
            // of what is forgotten go: a later record under the same id must not inherit them.
            base.adoptingCursor(null, null)
                .requiringTransportFullResync(pair.base != null)
                .retainingRecordVersions(base.envelopes.keys + journal.entries.keys),
            journal,
            files.Original(),
        )
    }
}
