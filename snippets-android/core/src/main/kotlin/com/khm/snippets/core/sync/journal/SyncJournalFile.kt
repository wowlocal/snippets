package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.LibraryGuard
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.StrictDecodeFailure
import java.io.File
import java.io.IOException

/** What loading `journal.json` found (`SyncJournalFile.Outcome`). */
sealed class SyncJournalLoad {

    class Loaded(val journal: SyncJournal) : SyncJournalLoad()

    /**
     * No file. That is [SyncJournal.EMPTY] only while the base says no journal was ever
     * established (`SyncBase.journalEstablished`); otherwise it is lost intent, and the
     * engine starts halted.
     */
    object Missing : SyncJournalLoad()

    /**
     * The file declares a schema other than [SyncJournal.CURRENT_SCHEMA_VERSION]. Never
     * decoded, never written over; the engine starts halted with `schemaTooNew`.
     */
    data class Unsupported(val version: Long) : SyncJournalLoad() {
        val isNewer: Boolean get() = version > SyncJournal.CURRENT_SCHEMA_VERSION
    }

    /**
     * The file is there and is not a journal this build wrote. It may be the only
     * evidence of an unacknowledged change: there is no quarantine and no regeneration,
     * the engine starts halted and leaves the file as it is.
     */
    data class Unreadable(val cause: Cause) : SyncJournalLoad() {
        sealed class Cause {
            /** The bytes could not be read at all. */
            class Io(val failure: IOException) : Cause()

            data class Undecodable(val failure: StrictDecodeFailure) : Cause()
        }
    }

    val loadedJournal: SyncJournal? get() = (this as? Loaded)?.journal
}

/** The result of [SyncJournalFile.write]. Only [Written] means the journal is durable. */
sealed class SyncJournalWrite {

    /** [journal] is on disk and its directory entry forced. Publish it now, not before. */
    class Written(val journal: SyncJournal) : SyncJournalWrite()

    /** The guard could not be taken in time. Nothing was written. */
    object Busy : SyncJournalWrite()

    /** The journal holds a value the reader would refuse. Nothing was written. */
    class NotEncodable(val failure: SyncJournalCodec.EncodeFailure) : SyncJournalWrite()

    /** The write failed: the file holds the old journal, or (after a failed directory force) possibly the new one. */
    class Failed(val failure: IOException) : SyncJournalWrite()
}

/**
 * Loading and writing one provider's `journal.json` (`SyncJournalFile`).
 *
 * ## Invariants the engine upholds
 *
 * - **Durable before published, and before used.** The engine builds a candidate with
 *   [SyncJournal]'s operations, writes it here, and replaces its in-memory journal with
 *   [SyncJournalWrite.Written.journal] only. Offers are written before the transport is
 *   called; on any other result nothing may be sent or acknowledged.
 * - **Base before journal** when the files are created: a journal without a base is
 *   lost confirmation, not a first run.
 * - **Skip an unchanged write** by comparing the candidate with the published journal, and
 *   check that the file still [exists].
 * - **An unreadable or unsupported file is never written over** by the engine at start;
 *   only an explicit reviewed recovery replaces it.
 *
 * The file follows `SyncBaseFile`: reading takes no lock, writing takes the library guard
 * of the storage root, and the encoding happens before the guard is taken. Use one
 * instance per provider: it remembers the encoded envelopes of its latest write.
 *
 * All calls block on file I/O.
 */
class SyncJournalFile(
    val file: File,
    private val guard: LibraryGuard,
    private val temporaryDirectory: File,
    private val io: DurableFileIo = DurableFileIo.Default,
) {

    constructor(storage: StorageLocations, provider: ProtocolLocations, io: DurableFileIo = DurableFileIo.Default) :
        this(provider.journalFile, storage.guard, storage.tmpFolder, io)

    // Replaced as a whole and never changed after that, so concurrent writers only lose a shortcut.
    @Volatile
    private var latestEnvelopes: SyncJournalCodec.EncodedEnvelopes? = null

    fun exists(): Boolean = io.exists(file)

    /** Forces the file as it is: owed after loading it, because a write that failed after its rename leaves the new bytes there. */
    @Throws(IOException::class)
    fun synchronize() = io.synchronize(file)

    fun read(): FileRead = io.read(file)

    fun load(): SyncJournalLoad = decode(read())

    /**
     * Encodes outside the guard, then writes under it.
     *
     * @return [SyncJournalWrite.Written] with [journal] once it is durable.
     */
    fun write(journal: SyncJournal, lockTimeoutMillis: Long): SyncJournalWrite = encoded(journal) { data ->
        val held = guard.acquire(lockTimeoutMillis) ?: return SyncJournalWrite.Busy
        held.use { store(journal, data) }
    }

    /** [write] for a caller that already holds the library guard. */
    fun writeWhileHolding(held: LibraryGuard.Held, journal: SyncJournal): SyncJournalWrite {
        guard.requireHeldBy(held)
        return writeInsideTransaction(journal)
    }

    /** The caller holds the guard and cannot prove it. */
    internal fun writeInsideTransaction(journal: SyncJournal): SyncJournalWrite = encoded(journal) { store(journal, it) }

    private inline fun encoded(journal: SyncJournal, store: (ByteArray) -> SyncJournalWrite): SyncJournalWrite {
        val envelopes = SyncJournalCodec.EncodedEnvelopes(latestEnvelopes)
        val data = try {
            SyncJournalCodec.encode(journal, envelopes)
        } catch (failure: SyncJournalCodec.EncodeFailure) {
            return SyncJournalWrite.NotEncodable(failure)
        }
        latestEnvelopes = envelopes.detached()
        return store(data)
    }

    private fun store(journal: SyncJournal, data: ByteArray): SyncJournalWrite = try {
        io.writeAtomically(data, file, temporaryDirectory)
        SyncJournalWrite.Written(journal)
    } catch (failure: IOException) {
        SyncJournalWrite.Failed(failure)
    }

    companion object {

        /** The outcome for bytes read earlier by [read]. Pure: no file access. */
        fun decode(read: FileRead): SyncJournalLoad = when (read) {
            is FileRead.Missing -> SyncJournalLoad.Missing
            is FileRead.Unreadable -> SyncJournalLoad.Unreadable(SyncJournalLoad.Unreadable.Cause.Io(read.cause))
            is FileRead.Bytes -> when (val result = SyncJournalCodec.read(read.data)) {
                is SyncJournalCodec.ReadResult.Decoded -> SyncJournalLoad.Loaded(result.journal)
                is SyncJournalCodec.ReadResult.Unsupported -> SyncJournalLoad.Unsupported(result.version)
                is SyncJournalCodec.ReadResult.Undecodable ->
                    SyncJournalLoad.Unreadable(SyncJournalLoad.Unreadable.Cause.Undecodable(result.failure))
            }
        }
    }
}
