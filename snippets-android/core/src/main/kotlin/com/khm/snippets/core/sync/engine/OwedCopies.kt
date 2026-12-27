package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.projection.PrimaryState
import com.khm.snippets.core.state.HaltReason
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Finishes conflict copies a round left behind between two of its durable writes.
 *
 * A losing sealed version travels: carrier staged in the journal, copy sealed and frozen in
 * the journal, copy installed in the library, copy accepted by the backend, carrier removed.
 * The process can die, the vault can be locked or the library can change between any two of
 * these. No later merge has to produce the same carrier again, so nothing else would pick it up.
 */
internal class OwedCopies(private val context: EngineContext) {

    /**
     * Seals every staged carrier that has no copy yet and freezes the copies in the journal.
     * Swift does this only before a reset; an edge without a copy then holds its source back
     * for good.
     *
     * @return the sources that still wait for the vault key.
     */
    suspend fun seal(): Set<UUID> {
        if (!context.library.supportsSecureConflictMaterialization) return emptySet()
        if (context.journal.carrierSourcesAwaitingMaterialization.isEmpty()) return emptySet()
        // A copy that is already there (it arrived, or was made and demoted) needs no other.
        context.reconcileJournal()
        val sources = context.journal.carrierSourcesAwaitingMaterialization
        if (sources.isEmpty()) return emptySet()
        val evidence = context.library.prepareConflictCopyEvidence(sources)
        if (evidence.isEmpty()) return sources.mapTo(HashSet()) { it.id }
        context.store.persist(
            context.computeGraph(SyncHaltCode.CONFLICT_EVIDENCE_REFUSED) { context.journal.recordConflictCopyEvidence(evidence) },
        )
        return emptySet()
    }

    /**
     * Installs frozen copies the library never received
     * (`recoverFrozenConflictPrerequisitesInPrimary`), with whatever the user has done to them
     * since in the same transaction. An installed copy that is gone was deleted by the user;
     * that is written down first, so that it is not installed again.
     */
    suspend fun install(): ApplyOutcome {
        val plain = installPlain()
        if (!plain.isComplete || !context.journal.hasFrozenConflictPrerequisitesAwaitingPrimaryCheck) return plain
        val reading = context.readLibrary()
        val receipts = reading.installedConflictPrerequisiteHashes
        context.store.persist(
            context.computeGraph {
                context.journal.reconcileInstalledConflictPrerequisiteAbsence(
                    reading.envelopes, receipts, context.base, context.deviceId, context.now(),
                )
            },
        )
        suspend fun owed() = context.compute {
            context.journal.conflictPrerequisiteRecovery({ isMissing(it, reading) }, receipts)
        }
        var recovery = owed()
        // Another device made such a copy too, and its user has deleted it since. It stays
        // deleted here; only its first version is still published, and the deletion after it.
        val deleted = recovery.evidence.filter { context.journal.entry(it.id) == null }
            .mapNotNull { context.base.envelope(it.id)?.takeIf { known -> known.deleted } }
        if (deleted.isNotEmpty()) {
            context.store.persist(context.computeGraph { context.journal.holdPostPrerequisiteCopyIntents(deleted) })
            recovery = owed()
        }
        return if (recovery.isEmpty) plain else {
            withContext(NonCancellable) { context.library.materializeConflictPrerequisites(recovery) }
        }
    }

    /**
     * Whether the copy [id] never got into the library. One that this journal has seen there was
     * deleted by the user, also when the receipt is of another seal: after a change of the provider
     * the copy is sealed anew. (Swift installs it again.) What a recovered library lacks is
     * marked in the journal as not seen, and comes back after the recovery.
     */
    private fun isMissing(id: UUID, reading: SyncLibrarySnapshot): Boolean =
        reading.primaryState(id) == PrimaryState.Absent && !context.journal.hasSeenCopyInLibrary(id)

    /** The same for ordinary copies the backend will not bring back. */
    private suspend fun installPlain(): ApplyOutcome {
        if (context.journal.plainCopiesAwaitingLibrary(emptyMap(), context.base).isEmpty()) return ApplyOutcome.NOTHING
        val reading = context.readLibrary()
        context.store.persist(context.computeGraph { with(context) { journal.graphReconciledWith(reading) } })
        val owed = context.compute { context.journal.plainCopiesAwaitingLibrary(reading.envelopes, context.base) }
        if (owed.isEmpty()) return ApplyOutcome.NOTHING
        return withContext(NonCancellable) {
            context.library.applyRemote(RemoteBatch(owed, owed.associate { it.id to PrimaryState.Absent }))
        }
    }

    /**
     * Finishes the copies that the reviewed library, or what it has become since, still carries
     * sealed inside a record. The review itself refuses such a record, and before this nothing
     * after it was ever reached: a device whose restored library held one stopped in every
     * round. (Swift does.)
     */
    suspend fun finishBeforeReview(): ApplyOutcome {
        val reading = context.readLibrary()
        val staged = context.computeGraph {
            with(context) {
                journal.reconcileDependencies(base.envelopes, base, emptySet(), library.supportsSecureConflictMaterialization)
                    .graphReconciledWith(reading)
            }
        }
        if (staged.carrierSourcesAwaitingMaterialization.isEmpty()) return ApplyOutcome.NOTHING
        context.store.persist(staged)
        return finishBeforeReset(inferAbsences = false)
    }

    /**
     * Both of the above before the transport's private state is thrown away
     * (`recoverConflictPrerequisitesBeforeSchedulerReset`): the old backend may be the only
     * place that would send a carrier again.
     *
     * @param inferAbsences whether a record the library lacks was deleted. Not while an
     *   incomplete library is being recovered.
     * @return what is still owed; the reset must wait unless it is complete.
     */
    suspend fun finishBeforeReset(inferAbsences: Boolean): ApplyOutcome {
        suspend fun reconcile() {
            val reading = context.readLibrary()
            context.store.persist(
                context.computeGraph {
                    with(context) { if (inferAbsences) journal.reconciledWith(reading) else journal.graphReconciledWith(reading) }
                },
            )
        }
        // Copies that are there satisfy their edges first, and their later edits are kept.
        reconcile()
        val sources = context.journal.carrierSourcesAwaitingMaterialization
        if (sources.isNotEmpty()) {
            val evidence = context.library.prepareConflictCopyEvidence(sources)
            if (evidence.isEmpty()) return ApplyOutcome(deferredIds = sources.map { it.id })
            context.store.persist(
                context.computeGraph(SyncHaltCode.CONFLICT_EVIDENCE_REFUSED) { context.journal.recordConflictCopyEvidence(evidence) },
            )
        }
        val outcome = install()
        if (!outcome.isComplete) return outcome
        reconcile()

        val reading = context.readLibrary()
        val rest = context.compute {
            context.journal.conflictPrerequisiteRecovery({ isMissing(it, reading) }, reading.installedConflictPrerequisiteHashes)
        }
        if (!rest.isEmpty) throw SafetyStop(HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.CONFLICT_GRAPH_CONTRADICTED)
        return outcome
    }
}
