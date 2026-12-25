package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * One consistent reading of the library as sync sees it (`SyncLibrarySnapshot`, and the
 * pure half of `SnippetLibraryBridge.project`).
 */
class ProjectedLibrary private constructor(
    /** Every record of both files, validated and ready to compare, merge and seal. */
    val envelopes: Map<UUID, SyncEnvelope>,
    /** What an apply must still find, taken from the same reading. */
    private val primaryStates: Map<UUID, PrimaryState>,
    /**
     * Copy id to the envelope hash of the prepared secure conflict copy that reached the
     * vault file of this device. With a receipt, an absent copy was deleted by the user;
     * without one it was never installed.
     */
    val installedConflictPrerequisiteHashes: Map<UUID, String>,
    /** The sidecar to persist. Equal to the one that went in when nothing changed: then skip the write. */
    val sidecar: ProjectionSidecar,
) {

    fun primaryState(id: UUID): PrimaryState = primaryStates[id] ?: PrimaryState.Absent

    override fun toString(): String = "ProjectedLibrary(envelopes=${envelopes.size})"

    companion object {

        /**
         * Projects [library].
         *
         * @param vaultLoaded whether the running vault store holds a vault. When it does
         *   and [library] has none, the file vanished underneath it.
         * @param sidecar the sidecar as loaded; when the file is missing, the one this
         *   process last wrote, or `null` to use [agreed] in its place.
         * @param agreed the confirmed base overlaid with the journal's pending intent.
         * @throws LibrarySyncFailure instead of a projection in which records are missing
         *   because their file is, or that carries conflict data no device could accept.
         *   Every record that is known and not projected becomes a deletion on all devices.
         */
        @Throws(LibrarySyncFailure::class)
        fun project(
            library: LibrarySnapshot,
            vaultLoaded: Boolean,
            sidecar: ProjectionSidecar?,
            agreed: Map<UUID, SyncEnvelope>,
            deviceId: String,
        ): ProjectedLibrary {
            val metadata = sidecar ?: ProjectionSidecar(agreed)
            val vault = library.vault
            if (vault == null) {
                val knowsSecureRecords = sequenceOf(agreed, metadata.envelopes)
                    .any { known -> known.values.any { it.secure && !it.deleted } }
                if (vaultLoaded || knowsSecureRecords) throw LibrarySyncFailure(LibrarySyncFailure.Problem.VAULT_MISSING)
            }

            val envelopes = LibraryProjection.currentEnvelopes(
                library.snippets, vault?.records.orEmpty(), deviceId, metadata.envelopes, agreed, vault?.kid,
            )
            try {
                for (envelope in envelopes.values) {
                    ConflictCopies.validateContentConflictExtensions(envelope)
                    if (vault != null && LibraryProjection.carriesVariantOfAnotherVault(envelope, vault.kid)) {
                        throw LibraryProjection.Failure.IncompatibleConflictVault()
                    }
                }
            } catch (failure: Exception) {
                when (failure) {
                    is MergeFailure, is CanonicalJson.Failure, is LibraryProjection.Failure ->
                        throw LibrarySyncFailure(LibrarySyncFailure.Problem.LOCAL_CONFLICT_MALFORMED, failure)
                    else -> throw failure
                }
            }
            val receipts = if (vault == null) emptyMap() else vault.localConflictInstallReceipts
                ?: throw LibrarySyncFailure(LibrarySyncFailure.Problem.CONFLICT_RECEIPTS_MALFORMED)

            return ProjectedLibrary(envelopes, primaryStates(library), receipts, metadata.replacedBy(envelopes))
        }

        /** [LibrarySnapshot.primaryState] of every id, in one pass. */
        private fun primaryStates(library: LibrarySnapshot): Map<UUID, PrimaryState> {
            val states = HashMap<UUID, PrimaryState>()
            for (snippet in library.snippets) if (snippet.id !in states) states[snippet.id] = PrimaryState.Plain(snippet)
            val vault = library.vault ?: return states
            for (record in vault.records) {
                when (val known = states[record.id]) {
                    null -> states[record.id] = PrimaryState.Secure(record, vault.kid, vault.vaultSalt)
                    is PrimaryState.Plain ->
                        states[record.id] = PrimaryState.Duplicate(known.snippet, record, vault.kid, vault.vaultSalt)
                    else -> Unit
                }
            }
            return states
        }
    }
}
