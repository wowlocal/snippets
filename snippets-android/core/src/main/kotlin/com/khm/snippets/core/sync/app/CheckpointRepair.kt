package com.khm.snippets.core.sync.app

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.SyncJournalLoad
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * Makes a usable base and journal again from a pair no engine can open
 * (`repairUnreadableProtocolCheckpoint` in `SyncCoordinator.swift`). Only the user asks for it.
 *
 * What was agreed with the backend is lost or in doubt, so the library as it is now becomes the
 * reviewed snapshot of a full merge that deletes nothing. It is no confirmation: it is there so
 * that an edit or a deletion made after the repair still counts. What the journal still knew
 * stays.
 *
 * Requires that no engine is open on [provider].
 */
internal class CheckpointRepair(
    private val storage: StorageLocations,
    private val provider: ProtocolLocations,
    private val library: StoreLibraryBridge,
    private val fences: RecoveryFences,
    private val deviceId: String,
    private val io: DurableFileIo = DurableFileIo.Default,
    private val background: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Double = AppleTime::now,
) {
    /**
     * @throws SyncStartFailure for files of a newer version, which are left alone, and when the
     *   journal contradicts the library.
     * @throws IOException when a file cannot be read or written. It can be repeated.
     */
    @Throws(SyncStartFailure::class, IOException::class)
    suspend fun run() {
        val files = ProviderFiles(storage, provider, io)
        val prior = withContext(background) { prior(files) }
        // The library was restored since: what it lacks is not proof of a deletion.
        val isRestored = fences.isOwedTo(provider)
        val current = library.project(prior.base?.envelopes?.takeUnless { isRestored } ?: emptyMap(), inReview = false).envelopes
        val (base, journal) = withContext(background) {
            val base = SyncBase.repairingCheckpoint(prior.base, current, UUID.randomUUID(), provesDeletions = !isRestored)
            base to try {
                prior.journal.reconcileAfterReviewedLocalSnapshot(current, base, deviceId, now())
            } catch (failure: MergeFailure) {
                throw SyncStartFailure(SyncStartIssue.CHECKPOINT_UNREADABLE, failure)
            } catch (failure: CanonicalJson.Failure) {
                throw SyncStartFailure(SyncStartIssue.CHECKPOINT_UNREADABLE, failure)
            }
        }
        withContext(NonCancellable) {
            withContext(background) {
                // The base first: with its mark even the old journal is safe after a crash. The new
                // journal beside an old base would be read as deletions.
                files.write(base)
                files.write(journal)
            }
            if (isRestored) fences.forgive(provider)
            library.retainConflictPrerequisiteInstallReceipts(journal.activeConflictPrerequisiteCopyIds)
        }
    }

    private class Prior(val base: SyncBase?, val journal: SyncJournal)

    private fun prior(files: ProviderFiles): Prior {
        if (files.load() is ProviderFiles.Pair.TooNew) throw SyncStartFailure(SyncStartIssue.NEWER_LOCAL_STATE)
        val journal = (files.journal.load() as? SyncJournalLoad.Loaded)?.journal ?: SyncJournal.EMPTY
        return Prior(files.base.load().loadedBase, journal)
    }
}
