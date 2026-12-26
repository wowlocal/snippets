package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.LibraryQuarantineMarker
import com.khm.snippets.core.state.SyncStateFile
import com.khm.snippets.core.sync.base.SyncBaseFile
import com.khm.snippets.core.sync.journal.QuarantinedRecords
import com.khm.snippets.core.sync.journal.SyncJournalFile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.util.UUID

/** The files one engine owns. [base], [journal] and [quarantine] belong to its provider, the others to the device. */
class SyncEngineFiles(
    val base: SyncBaseFile,
    val journal: SyncJournalFile,
    val state: SyncStateFile,
    val libraryQuarantineMarker: LibraryQuarantineMarker,
    val quarantine: QuarantinedRecords,
    /** How long to wait for the library guard before a write is given up. */
    val lockTimeoutMillis: Long = 2_000,
) {
    constructor(
        storage: StorageLocations,
        provider: ProtocolLocations,
        io: DurableFileIo = DurableFileIo.Default,
        lockTimeoutMillis: Long = 2_000,
    ) : this(
        SyncBaseFile(storage, provider, io),
        SyncJournalFile(storage, provider, io),
        SyncStateFile(storage, io),
        LibraryQuarantineMarker(storage, io),
        QuarantinedRecords(storage, provider, io),
        lockTimeoutMillis,
    )
}

class SyncEngineDispatchers(
    /**
     * One thread at a time, and the one on which the app changes its library. The engine's
     * state lives here, and every call to the library and the transport starts here.
     */
    val confined: CoroutineDispatcher,
    /** Hashing, sealing, encoding and file access. */
    val background: CoroutineDispatcher = Dispatchers.IO,
)

/**
 * What the engine reports besides its state. Called on the confined dispatcher, in the
 * middle of a round: return at once, and never call the engine back from here.
 */
interface SyncEngineEvents {

    /** The journal now holds these deletions, or there is nothing left to delete. */
    fun userDeletionIntentsConsumed(ids: Set<UUID>) {}

    /**
     * A safety stop is not on disk. It holds in this process; the app must switch sync off
     * in its own preferences, or the next launch would go past it.
     */
    fun safetyHaltNotSaved() {}

    /** For diagnostics. Counts only. */
    fun roundFinished(report: SyncRoundReport) {}

    fun storageFailed(area: StorageArea, failure: Exception?) {}

    /**
     * Neither a transport failure nor a refusal of the library ended the round; the engine
     * went offline. A diagnostic may record the type of [failure], never its message.
     */
    fun roundFailedUnexpectedly(failure: Exception) {}

    enum class StorageArea { BASE, JOURNAL, STATE, QUARANTINE, INSTALL_RECEIPTS }

    object None : SyncEngineEvents
}

/** What the rounds of one [SyncEngine.sync] did together. */
data class SyncRoundReport(
    val rounds: Int = 0,
    val uploaded: Int = 0,
    val downloaded: Int = 0,
    val merged: Int = 0,
    /** Records that wait for the vault, after the last round. */
    val deferred: Int = 0,
    val quarantined: Int = 0,
    val fullResync: Boolean = false,
    /** Records too large to send, after the last round; [SyncEngine.heldRecords] says which. */
    val held: Int = 0,
)
