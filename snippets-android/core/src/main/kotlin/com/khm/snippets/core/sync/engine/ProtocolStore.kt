package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseLoad
import com.khm.snippets.core.sync.base.SyncBaseWrite
import com.khm.snippets.core.sync.engine.SyncEngineEvents.StorageArea
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.SyncJournalLoad
import com.khm.snippets.core.sync.journal.SyncJournalWrite
import com.khm.snippets.core.wire.WireRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * The confirmed base and the journal, in memory and on disk. A value is published here only
 * after it is durable, and nothing else in the package writes either file.
 *
 * A write is never cancelled halfway: a cancelled coroutine would otherwise lose the result
 * of a write that did happen, and go on from the old value in memory.
 *
 * Confined to the engine's dispatcher.
 */
internal class ProtocolStore(
    private val files: SyncEngineFiles,
    private val background: CoroutineDispatcher,
    private val events: SyncEngineEvents,
    private val retainReceipts: suspend (Set<UUID>) -> Unit,
) {
    var base: SyncBase = SyncBase.EMPTY
        private set
    var journal: SyncJournal = SyncJournal.EMPTY
        private set

    /** The base overlaid with the journal: what the library is projected against. */
    suspend fun knowledge(): SyncBase {
        val journal = journal
        val base = base
        return withContext(background) { journal.projectionKnowledge(base) }
    }

    // Loading

    /** Whether the pair can be used, and what is wrong when it cannot. */
    sealed class Pair {
        object Absent : Pair()
        object Present : Pair()
        class Broken(val reason: HaltReason, val detail: HaltDetail) : Pair()
    }

    /**
     * Reads both files as one: repairing one can change what the other means. Publishes them
     * only when they make sense together.
     *
     * | base | journal | |
     * |---|---|---|
     * | missing | missing | a new provider, or both removed on purpose |
     * | loaded | loaded | |
     * | loaded, no journal ever established | missing | the process died before the journal's first write |
     * | loaded, journal established | missing | intent was lost: stop |
     * | missing | anything else | what was confirmed is lost, and local absences are ambiguous: stop |
     *
     * An unreadable file, or one of another schema, stops sync and is left as it is. So does a
     * pair that cannot be forced: a write that failed after its rename may have left it there,
     * and an offer counts as durable from here on without being written again.
     */
    suspend fun load(): Pair {
        val (baseLoad, journalLoad) = withContext(background) { files.base.load() to files.journal.load() }
        // Another schema first: it says that an update helps, which the other stops do not.
        (baseLoad as? SyncBaseLoad.Unsupported)?.let {
            return Pair.Broken(HaltReason.SCHEMA_TOO_NEW, SyncHaltCode.BASE_SCHEMA_UNSUPPORTED.detail("version" to it.version))
        }
        (journalLoad as? SyncJournalLoad.Unsupported)?.let {
            return Pair.Broken(HaltReason.SCHEMA_TOO_NEW, SyncHaltCode.JOURNAL_SCHEMA_UNSUPPORTED.detail("version" to it.version))
        }
        fun broken(code: SyncHaltCode) = Pair.Broken(HaltReason.LOCAL_LIBRARY_QUARANTINED, code.detail())
        if (baseLoad is SyncBaseLoad.Unreadable) return broken(SyncHaltCode.BASE_UNREADABLE)
        if (journalLoad is SyncJournalLoad.Unreadable) return broken(SyncHaltCode.JOURNAL_UNREADABLE)

        val loadedBase = baseLoad.loadedBase
        val loadedJournal = journalLoad.loadedJournal
        if (loadedBase == null) {
            if (loadedJournal != null) return broken(SyncHaltCode.BASE_MISSING)
            base = SyncBase.EMPTY
            journal = SyncJournal.EMPTY
            return Pair.Absent
        }
        if (loadedJournal == null && loadedBase.journalEstablished) return broken(SyncHaltCode.JOURNAL_MISSING)
        force(StorageArea.BASE, files.base::synchronize)?.let { return broken(it) }
        if (loadedJournal != null) force(StorageArea.JOURNAL, files.journal::synchronize)?.let { return broken(it) }
        base = loadedBase
        journal = loadedJournal ?: SyncJournal.EMPTY
        return Pair.Present
    }

    /** @return why the file is not known to be durable, or `null`. */
    private suspend fun force(area: StorageArea, synchronize: () -> Unit): SyncHaltCode? = try {
        withContext(background) { synchronize() }
        null
    } catch (failure: IOException) {
        events.storageFailed(area, failure)
        notSavedCode(area)
    }

    // Writing

    /** @throws SafetyStop when the base may not be durable. The pair is read again before sync goes on. */
    suspend fun persist(candidate: SyncBase) = withContext(NonCancellable) {
        when (val result = withContext(background) { files.base.write(candidate, files.lockTimeoutMillis) }) {
            is SyncBaseWrite.Written -> base = result.base
            is SyncBaseWrite.Busy -> throw ProtocolFileBusy()
            is SyncBaseWrite.NotEncodable -> throw notSaved(StorageArea.BASE, result.failure)
            is SyncBaseWrite.Failed -> throw notSaved(StorageArea.BASE, result.failure)
        }
    }

    /**
     * Writes [candidate] unless it is what the file already holds, and then lets the library
     * drop install receipts nothing waits for any more. In this order: a receipt that went
     * first would leave a deletion looking like a copy that was never installed.
     */
    suspend fun persist(candidate: SyncJournal) = withContext(NonCancellable) {
        val published = journal
        val isUnchanged = candidate === published || withContext(background) { candidate == published }
        if (!isUnchanged || !withContext(background) { files.journal.exists() }) {
            when (val result = withContext(background) { files.journal.write(candidate, files.lockTimeoutMillis) }) {
                is SyncJournalWrite.Written -> journal = result.journal
                is SyncJournalWrite.Busy -> throw ProtocolFileBusy()
                is SyncJournalWrite.NotEncodable -> throw notSaved(StorageArea.JOURNAL, result.failure)
                is SyncJournalWrite.Failed -> throw notSaved(StorageArea.JOURNAL, result.failure)
            }
        }
        try {
            retainReceipts(journal.activeConflictPrerequisiteCopyIds)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            // Swift stops here for good, also when the library was only busy. A receipt that
            // stays too long proves nothing about other bytes, and goes the next time.
            events.storageFailed(StorageArea.INSTALL_RECEIPTS, failure)
        }
    }

    /** Creates the files a first round needs, always the base before the journal. */
    suspend fun establish() {
        if (!withContext(background) { files.base.exists() }) persist(base)
        if (!withContext(background) { files.journal.exists() }) persist(journal)
        // From here on a missing journal is lost intent.
        if (!base.journalEstablished) persist(base.establishingJournal())
    }

    /** Keeps an unreadable record for diagnosis. What stops it from being lost is the cursor. */
    suspend fun quarantine(record: WireRecord) = withContext(NonCancellable) {
        withContext(background) { files.quarantine.store(record) }?.let { events.storageFailed(StorageArea.QUARANTINE, it) }
    }

    private fun notSaved(area: StorageArea, failure: Exception): SafetyStop {
        events.storageFailed(area, failure)
        return SafetyStop(HaltReason.LOCAL_LIBRARY_QUARANTINED, notSavedCode(area), failure)
    }

    private fun notSavedCode(area: StorageArea) =
        if (area == StorageArea.BASE) SyncHaltCode.BASE_NOT_SAVED else SyncHaltCode.JOURNAL_NOT_SAVED
}
