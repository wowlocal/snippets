package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The account and the dataset one round talks to. Every answer of the backend must name both. */
internal class RoundScope(val account: SyncAccountIdentity?, val dataset: SyncDatasetIdentity?)

/**
 * Decides whether the confirmed base may be used with the account and dataset the transport
 * is signed in to, before the round reads the library or moves any data
 * (`reconcileScope`, `resetTransportCheckpoint`).
 *
 * A cursor and record versions are credentials of one private database. Under another
 * account they would mix two libraries; after the dataset was replaced, uploading this
 * device's copy would undo that. Both stop sync until the user decides.
 */
internal class ScopeReconciler(private val context: EngineContext, private val owedCopies: OwedCopies) {

    private val store get() = context.store
    private val approvals get() = context.approvals

    suspend fun establish(): RoundScope {
        try {
            val preflight = context.transport.preflightScope()
            currentCoroutineContext().ensureActive()
            when (preflight.checkpointIssue) {
                SyncScopePreflight.CheckpointIssue.ACCOUNT_CHANGED ->
                    if (approvals.reset != Approvals.Reset.ACCOUNT) throw SyncTransportFailure.AccountChanged()
                SyncScopePreflight.CheckpointIssue.UNREADABLE ->
                    if (approvals.reset != Approvals.Reset.CHECKPOINT) {
                        throw SafetyStop(HaltReason.CHECKPOINT_UNREADABLE, SyncHaltCode.CHECKPOINT_UNREADABLE)
                    }
                null -> Unit
            }
            val scope = RoundScope(preflight.identity, preflight.datasetIdentity)
            reconcile(scope, preflight)
            return scope
        } finally {
            // The review was for the scope of this attempt. Kept until the backend answers
            // again, it could reset into a third account.
            approvals.reset = null
        }
    }

    private suspend fun reconcile(scope: RoundScope, preflight: SyncScopePreflight) {
        val holdsFacts = context.base.holdsCheckpointFacts || !context.journal.isEmpty
        val stored = context.base.accountIdentity

        // The transport proves that it used to spell exactly this scope differently.
        if (stored != null && context.base.datasetIdentity == null && stored in preflight.legacyAccountIdentities) {
            store.persist(context.base.binding(scope.account, scope.dataset))
        }
        if (!holdsFacts && context.base.accountIdentity == null && context.base.datasetIdentity == null &&
            (scope.account != null || scope.dataset != null)
        ) {
            store.persist(context.base.binding(scope.account, scope.dataset))
        }

        if (approvals.reset == Approvals.Reset.ACCOUNT) {
            // Also when the account is the same one again: its scheduler is still the old one.
            // But the user was not asked about a replaced dataset.
            if (context.base.accountIdentity == scope.account && context.base.datasetIdentity != scope.dataset) {
                throw SafetyStop(HaltReason.REMOTE_DATA_RESET, SyncHaltCode.REMOTE_LIBRARY_REPLACED_DURING_ACCOUNT_REVIEW)
            }
            return reset(Approvals.Reset.ACCOUNT, scope) { context.transport.resetAfterAccountReview(scope.account, scope.dataset) }
        }

        if (context.base.accountIdentity != scope.account) {
            throw SafetyStop(
                HaltReason.ACCOUNT_CHANGED,
                when {
                    context.base.accountIdentity == null -> SyncHaltCode.ACCOUNT_CHECKPOINT_UNBOUND
                    scope.account == null -> SyncHaltCode.ACCOUNT_SCOPE_MISSING
                    else -> SyncHaltCode.ACCOUNT_CHANGED
                },
            )
        }
        if (approvals.reset == Approvals.Reset.REMOTE_DATA) {
            return reset(Approvals.Reset.REMOTE_DATA, scope) {
                context.transport.resetAfterRemoteDataResetReview(scope.account, scope.dataset)
            }
        }
        if (context.base.datasetIdentity != scope.dataset) {
            val code = if (context.base.datasetIdentity == null) SyncHaltCode.REMOTE_CHECKPOINT_UNBOUND else SyncHaltCode.REMOTE_LIBRARY_REPLACED
            throw SafetyStop(HaltReason.REMOTE_DATA_RESET, code)
        }
        if (approvals.reset == Approvals.Reset.CHECKPOINT) {
            return reset(Approvals.Reset.CHECKPOINT, scope) {
                context.transport.resetAfterCheckpointReview(scope.account, scope.dataset)
            }
        }
        // A stop that is still on disk, and whose review was used up by an attempt that never
        // got as far as the reset. (Swift goes on when the backend has nothing to object now.)
        if (context.halts.durable != null && approvals.deletionReview == null) {
            context.halts.showDurable()
            throw AlreadyHalted()
        }
    }

    /** One reviewed reset. Whatever stops it, the user is asked the same question again. */
    private suspend fun reset(kind: Approvals.Reset, scope: RoundScope, resetTransport: suspend () -> Unit) {
        approvals.reset = null
        try {
            val owed = replaceCheckpoint(scope, kind, resetTransport)
            when {
                owed.incompatibleVaultIds.isNotEmpty() ->
                    throw SafetyStop(HaltReason.VAULT_UNREADABLE, SyncHaltCode.OTHER_VAULT_CONFLICT_COPY)
                owed.deferredIds.isNotEmpty() -> throw SafetyStop(HaltReason.VAULT_UNREADABLE, SyncHaltCode.VAULT_LOCKED_DURING_RESET)
                owed.retryIds.isNotEmpty() ->
                    throw SafetyStop(HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.LIBRARY_CHANGED_DURING_RESET)
            }
            withContext(NonCancellable) {
                if (context.halts.durable?.let { context.halts.finish(it) } == false) throw AlreadyHalted()
            }
        } catch (failure: AlreadyHalted) {
            throw failure
        } catch (failure: Exception) {
            // Another account is another question.
            if (kind != Approvals.Reset.ACCOUNT && failure is SyncTransportFailure.AccountChanged) throw failure
            // The reason keeps its action; the detail says what to do before trying again.
            val detail = (failure as? SafetyStop)?.detail ?: kind.notFinished.detail()
            withContext(NonCancellable) { context.halts.enter(kind.reason, detail) }
            currentCoroutineContext().ensureActive()
            throw AlreadyHalted()
        }
    }

    /**
     * Starts over with this scope, keeping everything the user has done: the journal takes over
     * every live record and every deletion, and is durable before the transport forgets the old
     * state; the empty base follows. A crash in between is found by the next round, which
     * stops for the same reason or repeats the same request.
     *
     * @param kind what was reviewed, or `null` for the full merge after a library recovery.
     * @return the conflict copies that have to be finished first. Unless it is complete,
     *   nothing was replaced.
     */
    suspend fun replaceCheckpoint(scope: RoundScope, kind: Approvals.Reset?, resetTransport: suspend () -> Unit): ApplyOutcome {
        val isLibraryRecovery = context.base.requiresNonDestructiveLibraryMerge
        val owed = owedCopies.finishBeforeReset(inferAbsences = !isLibraryRecovery)
        if (!owed.isComplete) return owed

        val current = context.readLibrary().envelopes
        val discover = context.library.supportsSecureConflictMaterialization
        // An account can also change and turn out to be the same one.
        val isSameLibrary = kind != Approvals.Reset.ACCOUNT || context.base.accountIdentity == scope.account
        store.persist(
            context.computeGraph {
                val journal = context.journal
                val base = context.base
                when {
                    isLibraryRecovery ->
                        journal.prepareForNonDestructiveLibraryRecovery(current, base, context.deviceId, context.now(), discover)
                            .markReviewedLocalSnapshot(current.values)
                    isSameLibrary -> journal.prepareForSchedulerReset(
                        current, base, context.deviceId, context.now(), isRemoteCurrent = kind != Approvals.Reset.REMOTE_DATA, discover,
                    )
                    else -> journal.prepareForAccountChange(current, base, context.deviceId, context.now(), discover)
                }
            },
        )
        resetTransport()
        store.persist(SyncBase.afterReviewedReset(scope.account, scope.dataset))
        return owed
    }
}
