package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.DeletionGuard
import com.khm.snippets.core.merge.DeletionSafety
import com.khm.snippets.core.projection.PrimaryState
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.hashOrNull
import com.khm.snippets.core.sync.journal.sameExceptSeal
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncCursorKind
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.max

/** What one round did. */
internal class RoundOutcome {
    var uploaded = 0
    var downloaded = 0
    var quarantined = 0
    var fullResync = false

    /** Records of the library that the round changed. */
    val changed = HashSet<UUID>()
    var merged = 0
        private set

    fun changes(ids: Collection<UUID>) {
        merged += ids.size
        changed += ids
    }

    /** Records that wait for the vault or its key. */
    val waiting = HashSet<UUID>()

    /** The library changed under the merge: the same round once more, now. */
    var retryNeeded = false

    /**
     * Offers this round settled: accepted, or disproved by a complete fetch. Only then can
     * newer changes that waited behind them go out, so only then is another round worthwhile.
     */
    var settledOffers = 0

    /**
     * The longest pause, in seconds, that the backend asked for with a record it put off; `null`
     * when it put off none. It is not asked again before.
     */
    var putOffFor: Double? = null

    /** What this device had to send when the round read the library. Later changes are the next round's. */
    var known: Map<UUID, SyncEnvelope> = emptyMap()

    /** Offers the backend did not take. */
    var refused: Set<UUID> = emptySet()

    /** Whether the round got to its end: what was fetched is applied, or named as waiting. */
    var isThrough = false
}

/**
 * One round (`SyncEngine.performRound`): push what this device has, fetch what the others
 * have, merge and apply it.
 *
 * ## The order is the safety
 *
 * Every step may be the last one before the process dies, and the next round must be able to
 * go on from what is on disk:
 *
 * 1. Changes are written to the journal **before** they are sent, and before anything
 *    fetched can overwrite them in the library. Pushing first means that a crash costs a
 *    repeated round and never an edit.
 * 2. An offer is durable before the backend sees it. A lost reply is repeated byte for byte
 *    with the generation it was made for, never with a newer one.
 * 3. An acceptance reaches the base before the journal forgets the offer.
 * 4. A merge that preserves a losing version stages the edge first, then freezes a sealed
 *    copy, and only then changes the library.
 * 5. What was fetched and applied reaches the base first, with the old cursor; then the
 *    journal; then the cursor; then the transport may forget it. A record that could not be
 *    applied, or not be read, is not recorded, and the cursor stays before it.
 */
internal class RoundRunner(
    private val context: EngineContext,
    private val scopes: ScopeReconciler,
    private val owedCopies: OwedCopies,
    private val deletionIntents: DeletionIntents,
    /** Set while records are still sealed with an earlier key; called once everything is staged for the new one. */
    private var keyAdopted: (suspend () -> Unit)?,
) {
    private val store get() = context.store
    private val library get() = context.library
    private val approvals get() = context.approvals

    suspend fun run(): RoundOutcome {
        currentCoroutineContext().ensureActive()
        val round = RoundOutcome()
        val scope = scopes.establish()
        if (!prepare(scope, round)) return round
        val push = push(scope, round) ?: return round
        fetchAndApply(scope, push, round)
        round.isThrough = true
        return round
    }

    // Before the first change is read

    /** Finishes what an earlier round or a recovery left undone. `false` when the round must wait for it. */
    private suspend fun prepare(scope: RoundScope, round: RoundOutcome): Boolean {
        if (context.base.requiresNonDestructiveLibraryMerge && !mergeRecoveredLibrary(scope, round)) return false
        keyAdopted?.let { adopted ->
            if (!round.accept(stageTransportRekey())) return false
            withContext(NonCancellable) { adopted() }
            keyAdopted = null
        }
        if (context.base.requiresTransportFullResync) {
            // The transport key changed, or the vault was forgotten: the journal has everything
            // already, and the versions in the base stay valid.
            if (!round.accept(owedCopies.finishBeforeReset(inferAbsences = true))) return false
            context.transport.resetForLocalFullResync(scope.account, scope.dataset)
            store.persist(context.base.completingTransportFullResync())
        }
        store.establish()
        round.waiting += owedCopies.seal()
        return round.accept(owedCopies.install())
    }

    /**
     * The transport key is another one than the last round had
     * (`discardAgreedBaseIfWireKeyChanged` in `SyncCoordinator.swift`, which does this before it
     * makes an engine). What the backend has can be read by nobody who has only the new key, and
     * the base would say for ever that it is agreed. So every confirmed record becomes an offer
     * against the generation it has there, and the feed starts over.
     *
     * The journal, the base, and only then the note that the key was adopted: a crash in between
     * stages the same again.
     */
    private suspend fun stageTransportRekey(): ApplyOutcome {
        if (!context.base.holdsCheckpointFacts && context.journal.isEmpty) return ApplyOutcome.NOTHING
        val owed = owedCopies.finishBeforeReset(inferAbsences = true)
        if (!owed.isComplete) return owed
        val current = reconcileWithIntents { it }
        store.persist(context.computeGraph { context.journal.prepareForTransportRekey(current, context.base) })
        store.persist(context.compute { context.base.stagingTransportRekey() })
        return owed
    }

    /** Counts [outcome], and says whether the round may go on. */
    private fun RoundOutcome.accept(outcome: ApplyOutcome): Boolean {
        if (outcome.incompatibleVaultIds.isNotEmpty()) {
            throw SafetyStop(HaltReason.VAULT_UNREADABLE, SyncHaltCode.OTHER_VAULT_CONFLICT_COPY)
        }
        changes(outcome.changedIds)
        waiting += outcome.deferredIds
        if (outcome.retryIds.isNotEmpty()) retryNeeded = true
        return outcome.isComplete
    }

    /**
     * The round after the user accepted a recovered library, or repaired a distrusted
     * checkpoint (`resetForNonDestructiveLibraryMerge`). Turns what this device knows into
     * intent and starts over with an empty base. Repeating it after a crash is the same again.
     */
    private suspend fun mergeRecoveredLibrary(scope: RoundScope, round: RoundOutcome): Boolean {
        val isReviewed = context.base.nonDestructiveMergeMode == SyncBase.NonDestructiveMergeMode.REVIEWED_LOCAL_SNAPSHOT
        if (isReviewed && !round.accept(owedCopies.finishBeforeReview())) return false
        val reading = context.readLibrary()
        if (isReviewed) {
            // A deletion made since the review has to be on disk before anything below can
            // bring an older live version back from the journal.
            store.persist(
                context.computeGraph {
                    context.journal.reconcileAfterReviewedLocalSnapshot(reading.envelopes, context.base, context.deviceId, context.now())
                },
            )
        }
        // The journal may hold the only copy of an edit that was never sent.
        val missing = context.journal.entries.values.map { it.desired }
            .filter { !it.deleted && it.id !in reading.envelopes }
            .sortedWith(RemoteMerge.byId)
        if (missing.isNotEmpty()) {
            // One that carries a losing version is refused without the copy of it.
            store.persist(
                context.computeGraph {
                    missing.filter { context.journal.dependency(it.id) == null && ConflictCopies.secureContentConflictVariants(it).isNotEmpty() }
                        .fold(context.journal) { journal, source -> journal.stageConflictDependency(source, emptyList()) }
                },
            )
            val batch = batch(missing, reading)
            val outcome = withContext(NonCancellable) {
                val outcome = library.applyRemote(batch)
                // Written down at once, also when others have to wait: from now on the absence
                // of one of these is a deletion.
                val notApplied = (outcome.deferredIds + outcome.incompatibleVaultIds + outcome.retryIds).toSet()
                store.persist(context.journal.markReviewedLocalSnapshot(missing.filter { it.id !in notApplied }))
                outcome
            }
            if (!round.accept(outcome)) return false
        }
        return round.accept(
            scopes.replaceCheckpoint(scope, kind = null) { context.transport.resetForLocalFullResync(scope.account, scope.dataset) },
        )
    }

    // Push

    /** What the submit left for the fetch to settle. */
    private class Push {
        /** What was sent, by id. */
        var offered: Map<UUID, SyncEnvelope> = emptyMap()
        val rejected = HashSet<UUID>()

        /**
         * What the backend holds instead of a refused offer. It goes before the feed: the
         * cursor may already be past it.
         */
        val conflicts = ArrayList<WireRecord>()

        /**
         * Conflicts the backend did not explain. They prove that this attempt was refused and
         * not which earlier one is there, so the offer stays until a fetch brings the record.
         */
        val unexplained = HashSet<UUID>()

        /**
         * Reported after the fetch: the fetch settles the offer, so that the repaired record
         * can go out next time.
         */
        var refusal: BackendRefusal? = null

        /** Refused for their size: this backend takes less than the shared limit. */
        val tooLarge = HashSet<UUID>()
    }

    /** @return `null` when the round has to wait for something first. */
    private suspend fun push(scope: RoundScope, round: RoundOutcome): Push? {
        val current = reconcileWithIntents { it.rebaseIdenticalSourceOffers(base).recoverAcceptedPrerequisiteOffers(base) }
        if (!retireCarriers(current, round)) return null
        round.known = context.journal.entries.mapValues { it.value.desired }

        val push = Push()
        val pending = context.sendable()
        if (pending.isEmpty()) return push
        if (!context.transport.supportsPush) throw SyncTransportFailure.PushUnsupported()

        store.persist(context.compute { context.journal.markOffered(pending, context.base) })
        push.offered = pending.associateBy { it.id }
        val records = context.compute { pending.map(::sealed) }
        currentCoroutineContext().ensureActive()
        val submission = context.transport.submit(records, context.base.cursor)
        // A cancelled round leaves the offer as it is. The next one sends it again.
        currentCoroutineContext().ensureActive()
        if (submission.accountIdentity != scope.account) {
            throw SafetyStop(HaltReason.ACCOUNT_CHANGED, SyncHaltCode.ACCOUNT_CHANGED_DURING_ROUND)
        }
        if (submission.datasetIdentity != scope.dataset) {
            throw SafetyStop(HaltReason.REMOTE_DATA_RESET, SyncHaltCode.REMOTE_LIBRARY_REPLACED_DURING_ROUND)
        }
        settle(submission, push, round)
        return push
    }

    private fun sealed(envelope: SyncEnvelope): WireRecord {
        // The generation belongs to the offered bytes. The base may already hold a newer one,
        // and with that an old offer would overwrite what it has never seen.
        val offer = context.journal.offeredSnapshot(envelope)
            ?: throw SafetyStop(HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.OFFER_LOST)
        return WireCodec.seal(envelope, context.sealer).copy(recordVersion = offer.recordVersion)
    }

    /** Removes the losing versions whose copies the backend has from their records. `false` when the library cannot do it now. */
    private suspend fun retireCarriers(current: Map<UUID, SyncEnvelope>, round: RoundOutcome): Boolean {
        val resolutions = context.compute { context.journal.carrierResolutions(current) }
        if (resolutions.isEmpty()) return true
        // The journal first. The other way round, a crash would leave the journal the only one
        // that still knows the member, and the projection would put it back.
        store.persist(context.computeGraph { context.journal.beginCarrierResolutions(resolutions) })
        val outcome = withContext(NonCancellable) { library.resolveConflictCarriers(resolutions) }
        if (outcome.deferredIds.isNotEmpty() || outcome.incompatibleVaultIds.isNotEmpty()) {
            round.waiting += outcome.deferredIds
            return false
        }
        reconcileWithIntents { it }
        return true
    }

    /** Folds the library into the journal, with the deletions the user has asked for. */
    private suspend fun reconcileWithIntents(repair: EngineContext.(SyncJournal) -> SyncJournal): Map<UUID, SyncEnvelope> {
        val knowledge = store.knowledge()
        // Noted before the library is read. A deletion asked for later may not be in this
        // reading, and must keep its mark for the round that sees it. A library that changes on
        // other threads says itself which it knew.
        val noted = deletionIntents.noted
        val reading = library.snapshot(knowledge)
        context.noteChangedArrivals(reading)
        val intents = reading.userDeletions ?: noted
        store.persist(
            context.computeGraph { with(context) { repair(journal).reconciledWith(reading, deletionIntents = intents) } },
        )
        deletionIntents.consume(intents, reading.envelopes, context.journal)
        return reading.envelopes
    }

    private suspend fun settle(submission: SyncSubmission, push: Push, round: RoundOutcome) {
        var signIn: SyncTransportFailure? = null
        for (result in submission.results) {
            // An answer about something that was not asked is not trusted.
            if (result.id !in push.offered) continue
            val rejection = (result.outcome as? SyncSubmitOutcome.Rejected)?.rejection ?: continue
            push.rejected.add(result.id)
            when (rejection) {
                is SyncRejection.Conflict -> {
                    val remote = rejection.remote
                    if (remote != null && remote.id == result.id) push.conflicts.add(remote) else push.unexplained.add(result.id)
                }
                // Not proof that an earlier attempt, whose reply was lost, was refused as well.
                is SyncRejection.RateLimited -> round.putOffFor = longerPause(round.putOffFor, rejection.retryAfter)
                is SyncRejection.AuthenticationRequired -> signIn = signIn ?: SyncTransportFailure.Rejected(rejection)
                is SyncRejection.Permanent -> {
                    push.refusal = push.refusal ?: BackendRefusal(rejection.detail)
                    if (rejection.detail == SyncHoldReason.RECORD_TOO_LARGE.code) push.tooLarge.add(result.id)
                }
            }
        }
        round.refused = push.rejected

        val folded = context.compute { context.base.foldingAccepted(push.offered, submission.results) }
        val accepted = folded.acceptedIds
        if (accepted.isNotEmpty()) {
            round.uploaded += accepted.size
            round.settledOffers += accepted.size
            withContext(NonCancellable) {
                store.persist(folded.base)
                store.persist(context.compute { context.journal.acknowledge(accepted, context.base) })
                // The library again, as it is after the wait. An edge ends only if it still
                // describes what is there; otherwise this acceptance was for an older one.
                context.reconcileJournal(acceptedSources = accepted)
            }
        }
        signIn?.let { throw it }
        // The cursor of a submission is behind records nobody has fetched yet. It is not used.
    }

    /** A number the backend made up counts as none. */
    private fun longerPause(known: Double?, asked: Double): Double = max(known ?: 0.0, if (asked.isNaN()) 0.0 else asked)

    // Fetch

    private class Page(val record: WireRecord, val isConflict: Boolean)

    private class Fetched(val records: List<Page>, val cursor: SyncCursor?, val cursorKind: SyncCursorKind?, val isFullResync: Boolean)

    private suspend fun fetch(scope: RoundScope, conflicts: List<WireRecord>, round: RoundOutcome): Fetched {
        val pages = ArrayList<Page>()
        conflicts.mapTo(pages) { Page(it, isConflict = true) }
        var cursor = context.base.cursor
        var cursorKind = context.base.cursorKind
        var mode: Boolean? = null
        do {
            currentCoroutineContext().ensureActive()
            val page = context.transport.fetchChanges(cursor)
            currentCoroutineContext().ensureActive()
            if (page.accountIdentity != scope.account) {
                throw SafetyStop(HaltReason.ACCOUNT_CHANGED, SyncHaltCode.ACCOUNT_CHANGED_DURING_ROUND)
            }
            if (page.datasetIdentity != scope.dataset) {
                throw SafetyStop(HaltReason.REMOTE_DATA_RESET, SyncHaltCode.REMOTE_LIBRARY_REPLACED_DURING_ROUND)
            }
            if (page.replacesPriorPages) {
                if (!page.isFullResync) {
                    throw SafetyStop(HaltReason.CHECKPOINT_UNREADABLE, SyncHaltCode.FETCH_RESTARTED_WITHOUT_SNAPSHOT)
                }
                // The pages so far are of a feed that is gone. What a conflict disclosed still holds.
                pages.removeAll { !it.isConflict }
                mode = null
            }
            if (mode != null && mode != page.isFullResync) {
                throw SafetyStop(HaltReason.CHECKPOINT_UNREADABLE, SyncHaltCode.FETCH_MODE_CHANGED)
            }
            mode = page.isFullResync
            page.records.mapTo(pages) { Page(it, isConflict = false) }
            cursor = page.cursor
            cursorKind = page.cursorKind
        } while (page.hasMore)
        round.downloaded += pages.size
        round.fullResync = mode == true
        return Fetched(pages, cursor, cursorKind, isFullResync = mode == true)
    }

    /** The last generation of every fetched record: the readable ones in feed order, and the ids of the others. */
    private class Opened(
        val readable: List<SyncBase.Confirmation>,
        val unreadable: Set<UUID>,
        /** Read from the feed, and not only from a conflict. */
        val fromFeed: Set<UUID>,
        val quarantined: List<WireRecord>,
    )

    /**
     * Opens what was fetched. The feed is a log: only the last generation of a record counts,
     * and if that one cannot be read, no earlier one stands in for it.
     */
    private fun open(pages: List<Page>): Opened {
        val latest = LinkedHashMap<UUID, SyncBase.Confirmation?>()
        val fromFeed = HashSet<UUID>()
        val quarantined = ArrayList<WireRecord>()
        for (page in pages) {
            val record = page.record
            // Without its generation, the next edit would be sent as a new record.
            val envelope = if (record.recordVersion == null) null else opened(record)
            latest.remove(record.id)
            latest[record.id] = envelope?.let { SyncBase.Confirmation(it, record.recordVersion) }
            if (envelope == null) quarantined.add(record) else if (!page.isConflict) fromFeed.add(record.id)
        }
        val ids = latest.filterValues { it != null }.keys
        val readable = latest.values.filterNotNull().map { (envelope, version) ->
            SyncBase.Confirmation(RemoteMerge.withoutPreserved(envelope, context.journal, context.base, ids), version)
        }
        return Opened(readable, latest.filterValues { it == null }.keys.toHashSet(), fromFeed, quarantined)
    }

    private fun opened(record: WireRecord): SyncEnvelope? = try {
        WireCodec.open(record, context.sealer)
    } catch (failure: CancellationException) {
        throw failure
    } catch (_: Exception) {
        // A missing key or a damaged blob. The record waits, and the cursor with it.
        null
    }

    // Apply

    private suspend fun fetchAndApply(scope: RoundScope, push: Push, round: RoundOutcome) {
        val fetched = fetch(scope, push.conflicts, round)
        val opened = context.computeGraph(SyncHaltCode.CONFLICT_MALFORMED) { open(fetched.records) }
        for (record in opened.quarantined) store.quarantine(record)
        round.quarantined += opened.quarantined.size
        push.conflicts.mapNotNullTo(push.unexplained) { record -> record.id.takeIf { it in opened.unreadable } }

        // What the user did while the backend was talking, above all a deletion, has to be on
        // disk before anything fetched can take its place in the library.
        val reading = context.reconcileJournal()

        val otherVault: Set<UUID>
        var unmerged: Map<UUID, SyncHoldReason> = emptyMap()
        if (opened.readable.isEmpty()) {
            otherVault = emptySet()
            currentCoroutineContext().ensureActive()
            if (!fetched.isFullResync) {
                // A complete list of changes, and the record is not in it: the offer never arrived.
                // In a snapshot, absence would prove nothing.
                val disproved = push.rejected - opened.unreadable - push.unexplained
                store.persist(context.compute { context.journal.reject(disproved) })
                round.settledOffers += disproved.size
            }
            store.persist(context.journal.settlingArrivals())
            if (opened.unreadable.isEmpty() && push.unexplained.isEmpty()) {
                adopt(fetched)
            }
            finishDeletionReview(round)
            if (opened.unreadable.isEmpty() && push.unexplained.isEmpty()) context.transport.acknowledgeFetched(fetched.cursor)
        } else {
            val merge = merge(opened, reading, push)
            unmerged = merge.held
            otherVault = apply(fetched, opened, reading, merge, push, round)
        }
        context.held.value = context.heldBack(push.tooLarge.associateWith { SyncHoldReason.RECORD_TOO_LARGE } + unmerged)

        push.refusal?.let { throw it }
        if (push.unexplained.isNotEmpty()) throw SyncTransportFailure.Unreachable("a conflict without the record behind it")
        if (otherVault.isNotEmpty()) {
            throw SafetyStop(HaltReason.VAULT_UNREADABLE, SyncHaltCode.OTHER_VAULT.detail("records" to otherVault.size))
        }
    }

    /**
     * The deletion the user agreed to is applied, confirmed and on disk, or there was none any more.
     * Nothing that fails after this, in this round or in those that follow it, may bring the question
     * back: agreeing again would change nothing. (Swift asks until a whole round succeeds.) What the
     * vault keeps waiting comes with a later fetch, which is judged like any other.
     */
    private suspend fun finishDeletionReview(round: RoundOutcome) {
        val review = approvals.deletionReview ?: return
        // Nothing was applied, and what the user allowed still stands.
        if (round.retryNeeded) return
        if (!withContext(NonCancellable) { context.halts.finish(review) }) throw AlreadyHalted()
        approvals.finishDeletion()
    }

    private suspend fun adopt(fetched: Fetched) {
        // Nothing new: the file already says so.
        if (fetched.cursor == context.base.cursor && fetched.cursorKind == context.base.cursorKind) return
        store.persist(context.base.adoptingCursor(fetched.cursor, fetched.cursorKind))
    }

    private suspend fun merge(opened: Opened, reading: SyncLibrarySnapshot, push: Push): RemoteMerge = context.compute {
        RemoteMerge.of(
            opened.readable.map { it.envelope }, reading.envelopes, context.journal, context.base, push.offered,
            context.deviceId, library.supportsSecureConflictMaterialization,
        )
    }

    /** @return the ids that belong to another vault. */
    private suspend fun apply(
        fetched: Fetched,
        opened: Opened,
        reading: SyncLibrarySnapshot,
        merge: RemoteMerge,
        push: Push,
        round: RoundOutcome,
    ): Set<UUID> {
        // First, because an edge for a version this device can never seal would not end.
        val classified = library.prepareRemote(merge.merged)
        val applicable = classified.applicable
        val applicableIds = applicable.mapTo(HashSet()) { it.id }
        val fetchedById = opened.readable.associate { it.envelope.id to it.envelope }
        store.persist(
            context.computeGraph {
                merge.stages.fold(context.journal.adoptingPublishedCopies(fetchedById)) { journal, stage ->
                    stage.edge(stage.source.id in applicableIds, reading.vaultKeyId, fetchedById[stage.source.id])
                        ?.let { journal.stageConflictDependency(it.source, it.copies) } ?: journal
                }
            },
        )

        val allowed = guardDeletions(applicable, reading, merge)
        val earlierArrivals = context.journal.arrivals
        val batch = batch(applicable, reading, merge.arrivals, fetchedById)
        currentCoroutineContext().ensureActive()

        // From here to the cursor nothing waits for the network. A round cancelled in the
        // middle would only have to do it all again, with less to go by.
        val otherVault = HashSet(classified.incompatibleVaultIds)
        val isComplete = withContext(NonCancellable) {
            val outcome = library.applyRemote(batch)
            val waiting = classified.deferredIds + outcome.deferredIds
            otherVault += outcome.incompatibleVaultIds
            round.changes(outcome.changedIds)
            round.waiting += waiting
            if (outcome.retryIds.isNotEmpty()) {
                round.retryNeeded = true
                // Nothing was deleted yet, so what the user allowed still stands for the replay.
                approvals.deletion = allowed
            }
            val notApplied = HashSet(otherVault).apply {
                addAll(waiting)
                addAll(merge.held.keys)
                addAll(outcome.retryIds)
            }
            // The library still has what arrived before, and that is no edit of the user's either.
            val stillThere = earlierArrivals.filterKeys { it in notApplied }.values
            if (stillThere.isNotEmpty()) store.persist(context.journal.expectingArrivals(stillThere))
            confirm(fetched, opened, applicable, notApplied, push, round).also { finishDeletionReview(round) }
        }
        if (isComplete) context.transport.acknowledgeFetched(fetched.cursor)
        return otherVault
    }

    /**
     * What the library has to take, with everything it must still hold when it does.
     *
     * @param arrivals the ids of those that are exactly as they were fetched.
     */
    private suspend fun batch(
        applicable: List<SyncEnvelope>,
        reading: SyncLibrarySnapshot,
        arrivals: Set<UUID> = emptySet(),
        fetched: Map<UUID, SyncEnvelope> = emptyMap(),
    ): RemoteBatch {
        val copiesBySource = context.computeGraph(SyncHaltCode.CONFLICT_MALFORMED) {
            applicable.associate { envelope -> envelope.id to ConflictCopies.secureContentConflictVariants(envelope).map { it.copyId } }
                .filterValues { it.isNotEmpty() }
        }
        val copyIds = copiesBySource.values.flatMapTo(HashSet()) { it }
        val expected = HashMap<UUID, PrimaryState>()
        for (envelope in applicable) expected[envelope.id] = reading.primaryState(envelope.id)
        // A carrier makes its copy in the same transaction, so what is at that id counts too.
        for (id in copyIds) expected[id] = reading.primaryState(id)

        val prepared = library.prepareConflictCopyEvidence(applicable).map { fresh ->
            // The same copy may be there already, as another device has sealed it. Swift always
            // takes its own, which then looks like an edit of the other.
            sequenceOf(fetched[fresh.id], reading.envelopes[fresh.id], context.base.envelope(fresh.id))
                .firstOrNull { sameExceptSeal(it, fresh) } ?: fresh
        }
        store.persist(
            context.computeGraph(SyncHaltCode.CONFLICT_EVIDENCE_REFUSED) {
                // What arrived before is there until its deletion is applied; the base settles it.
                val journal = context.journal.expectingArrivals(applicable.filter { it.id in arrivals && !it.deleted })
                if (prepared.isEmpty()) return@computeGraph journal
                // A copy that was deleted everywhere before its carrier came by again stays
                // deleted: the first version is published once more, and the deletion after it.
                val deleted = copyIds.filter { it !in reading.envelopes && journal.entry(it) == null }
                    .mapNotNull { context.base.envelope(it)?.takeIf { known -> known.deleted } }
                journal.recordConflictCopyEvidence(prepared).holdPostPrerequisiteCopyIntents(reading.envelopes.values + deleted)
            },
        )
        // The first seal of a copy counts, and its bytes may already be out. But what is frozen
        // can also be a copy the user has deleted and taken back, and that is not what the losing
        // version says. The library compares the two and refuses, and there Swift stops for good.
        val evidence = context.computeGraph(SyncHaltCode.CONFLICT_EVIDENCE_REFUSED) {
            context.journal.frozenConflictCopyEvidence(prepared).zip(prepared.sortedWith(RemoteMerge.byId)) { frozen, fresh ->
                if (sameExceptSeal(frozen, fresh)) frozen else fresh
            }
        }
        // Only for the copies this batch brings. The edge of the same source may have others,
        // whose carriers are gone; the library refuses an intent it cannot place, and Swift,
        // which passes them all, stops sync there.
        val held = context.journal.heldConflictCopyIntents(copiesBySource.keys).filterKeys { it in copyIds }
        return RemoteBatch(applicable, expected, held, evidence)
    }

    /**
     * Writes down what was applied.
     *
     * @return whether nothing of the fetch is left over, so that the cursor moved.
     */
    private suspend fun confirm(
        fetched: Fetched,
        opened: Opened,
        applicable: List<SyncEnvelope>,
        notApplied: Set<UUID>,
        push: Push,
        round: RoundOutcome,
    ): Boolean {
        // An edge is about to publish the first version of a copy over a later one that came
        // with this batch. Being confirmed in a moment must not make the later one forgotten.
        store.persist(context.computeGraph { context.journal.holdPostPrerequisiteCopyIntents(applicable) })

        // What the backend said, never what was merged: otherwise this device's half of the
        // merge would look sent. Every record, also one that says nothing new: its generation
        // is, and without it no later change of the record would ever be accepted.
        val confirmed = opened.readable.filter { it.envelope.id !in notApplied }
        val confirmedIds = confirmed.mapTo(HashSet()) { it.envelope.id }
        store.persist(context.compute { context.base.recordingConfirmed(confirmed) })

        // The record behind an unexplained conflict has arrived.
        push.unexplained.removeAll { it in confirmedIds && it in opened.fromFeed }
        val disproved = if (fetched.isFullResync) {
            push.rejected.filterTo(HashSet()) { it in confirmedIds }
        } else {
            push.rejected - notApplied - opened.unreadable - push.unexplained
        }
        // The library again: it may hold a merge and not what was fetched, and that difference
        // is the next change to send.
        context.reconcileJournal { it.acknowledge(confirmedIds, context.base).reject(disproved).settlingArrivals(confirmedIds) }
        round.settledOffers += disproved.size

        // Last, once no stale offer is left that could go out against a base it never knew.
        val isComplete = notApplied.isEmpty() && opened.unreadable.isEmpty() && push.unexplained.isEmpty()
        if (isComplete) adopt(fetched)
        return isComplete
    }

    // The deletion guard

    /**
     * Stops before a backend that lost its data empties this library.
     *
     * Deletions a user made in the app carry the versions they deleted. Those of a version
     * this device has are applied without counting, and leave the library that much smaller
     * for the count of the others.
     *
     * While the user is reviewing deletions, any other batch than the reviewed one asks again,
     * however small it is ([RecoveryContext.MassDeletion.covers]).
     *
     * @return the reviewed batch, when that is what may go ahead. It is used up.
     */
    private fun guardDeletions(
        applicable: List<SyncEnvelope>,
        reading: SyncLibrarySnapshot,
        merge: RemoteMerge,
    ): RecoveryContext.MassDeletion? {
        val live = reading.envelopes.keys
        val deletions = applicable.filter { it.deleted && it.id in live }
        val explained = deletions.filterTo(HashSet()) { isExplained(it, reading.envelopes[it.id], merge.ancestors[it.id]) }
        val unexplained = deletions.filterTo(HashSet()) { it !in explained }.mapTo(HashSet()) { it.id }
        val remaining = live.size - explained.size

        val reviewed = approvals.deletion
        approvals.deletion = null
        if (unexplained.isEmpty()) return null
        val decision = DeletionGuard.evaluate(remaining, unexplained.size)
        if (decision.isAllowed && approvals.deletionReview == null) return null
        val facts = RecoveryContext.MassDeletion(remaining, unexplained.size, DeletionSafety.fingerprint(unexplained))
        if (reviewed?.covers(facts) == true) return reviewed
        val code = if (decision.isAllowed) SyncHaltCode.MASS_DELETION_CHANGED else SyncHaltCode.MASS_DELETION
        val detail = code.detail(
            "live" to remaining, "deletions" to unexplained.size, "allowed" to DeletionGuard.allowedDeletions(remaining),
        )
        throw SafetyStop(HaltReason.MASS_DELETION, detail, facts)
    }

    /** Whether [deletion] names a version this device knows. A replayed old one does not cover a record made anew since. */
    private fun isExplained(deletion: SyncEnvelope, vararg known: SyncEnvelope?): Boolean {
        val named = deletion.userInitiatedDeletionAncestorHashes
        return named.isNotEmpty() && known.any { it != null && !it.deleted && hashOrNull(it) in named }
    }
}
