package com.khm.snippets.core.store

import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.projection.LibrarySyncFailure
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.HaltUpdateResult
import com.khm.snippets.core.state.LibraryQuarantineMarker
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncState
import com.khm.snippets.core.state.SyncStateFile
import com.khm.snippets.core.state.SyncStateLoad
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * `Check Again` for a quarantined library on a device that has no sync history
 * (`SyncEngine.performRecovery(.checkAgain)` for the primary library, the branch in which no
 * base and no journal exist).
 *
 * Without an agreed base there is nothing an incomplete library could be mistaken for a
 * deletion against, so no merge fence is needed: the stop is taken down in the order the marker
 * asks for. The halt goes first and the marker last; a crash in between leaves the library
 * quarantined, and asking again finishes it.
 *
 * With a provider's files present this refuses ([Result.NEEDS_SYNC]): then a merge fence has to
 * be durable first. The engine raises it, or [raiseFences] while no engine runs.
 */
class UnsyncedRecovery(
    private val store: LibraryStore,
    private val locations: StorageLocations,
    private val io: DurableFileIo = DurableFileIo.Default,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val lockTimeoutMillis: Long = 2_000,
    /**
     * Makes sure that nothing the restored library lacks is taken for a deletion by any provider
     * this device has synced with. Runs before the stop is taken down.
     */
    private val raiseFences: (suspend () -> Unit)? = null,
) {
    enum class Result {
        /** The library is in use again. */
        FINISHED,

        /** There is still no `snippets.json` that can be read. Nothing changed. */
        STILL_UNREADABLE,

        /** The library can be read, but the stop could not be removed from disk. It stays. */
        NOT_FINISHED,

        /** This device has synced: only the engine may end the quarantine. */
        NEEDS_SYNC,
    }

    suspend fun checkAgain(): Result = withContext(dispatcher) {
        when {
            raiseFences == null && hasSyncHistory() -> Result.NEEDS_SYNC
            !store.adoptRecoveredLibrary() -> Result.STILL_UNREADABLE
            !fenced() -> Result.NOT_FINISHED
            !clearHalt() -> Result.NOT_FINISHED
            !removeMarker() -> Result.NOT_FINISHED
            store.finishRecovery() -> Result.FINISHED
            else -> Result.NOT_FINISHED
        }
    }

    private suspend fun fenced(): Boolean = try {
        raiseFences?.invoke()
        true
    } catch (_: IOException) {
        false
    } catch (_: LibrarySyncFailure) {
        false
    }

    /** What cannot be listed counts as history. */
    private fun hasSyncHistory(): Boolean {
        if (io.exists(locations.syncProviderSwitchFile)) return true
        if (!io.exists(locations.syncProvidersFolder)) return false
        val providers = locations.syncProvidersFolder.listFiles() ?: return true
        return providers.any { folder -> PROTOCOL_FILES.any { io.exists(File(folder, it)) } }
    }

    /** Another halt than the quarantine's is not this check's to clear, and does not stand in its way. */
    private fun clearHalt(): Boolean {
        val file = SyncStateFile(locations, io)
        val halt = when (val loaded = file.load()) {
            is SyncStateLoad.Loaded -> loaded.state.halt
            is SyncStateLoad.Fresh -> null
            is SyncStateLoad.Unsupported -> return false
        }
        if (halt?.recoveryContext != RecoveryContext.LocalLibraryQuarantine) return true
        return when (val result = file.updateHalt(lockTimeoutMillis, halt = null, expecting = halt) { SyncState.fresh(store.deviceId) }) {
            is HaltUpdateResult.Written, HaltUpdateResult.Cleared -> true
            is HaltUpdateResult.Superseded -> result.newer.recoveryContext != RecoveryContext.LocalLibraryQuarantine
            is HaltUpdateResult.Unsupported, is HaltUpdateResult.Failed -> false
        }
    }

    private fun removeMarker(): Boolean = try {
        LibraryQuarantineMarker(locations, io).removeDurably()
        true
    } catch (_: IOException) {
        false
    }

    private companion object {
        val PROTOCOL_FILES = listOf("base.json", "journal.json")
    }
}
