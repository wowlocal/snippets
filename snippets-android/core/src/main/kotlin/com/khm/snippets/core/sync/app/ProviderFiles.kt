package com.khm.snippets.core.sync.app

import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseFile
import com.khm.snippets.core.sync.base.SyncBaseLoad
import com.khm.snippets.core.sync.base.SyncBaseWrite
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.SyncJournalFile
import com.khm.snippets.core.sync.journal.SyncJournalLoad
import com.khm.snippets.core.sync.journal.SyncJournalWrite
import java.io.File
import java.io.IOException

/**
 * `base.json` and `journal.json` of one provider, for those that touch them while no engine
 * is open on them: a change of the transport key, a repair, and the vault's own bookkeeping.
 *
 * Blocks on file I/O.
 */
internal class ProviderFiles(
    private val storage: StorageLocations,
    val provider: ProtocolLocations,
    private val io: DurableFileIo,
    private val lockTimeoutMillis: Long = 2_000,
) {
    val base = SyncBaseFile(storage, provider, io)
    val journal = SyncJournalFile(storage, provider, io)

    /** What both files say together. */
    sealed class Pair {
        /** A file that is not there is `null`. */
        class Usable(val base: SyncBase?, val journal: SyncJournal?) : Pair() {
            val isEmpty: Boolean get() = base == null && journal == null
        }

        /** Written by another version of the app. Never touched. */
        data object TooNew : Pair()

        /** One cannot be read, or one is missing that the other proves. Only the user's repair goes on from here. */
        data class Broken(val problem: Problem) : Pair()
    }

    enum class Problem { BASE_UNREADABLE, JOURNAL_UNREADABLE, BASE_MISSING, JOURNAL_MISSING }

    fun load(): Pair {
        val base = base.load()
        val journal = journal.load()
        return when {
            base is SyncBaseLoad.Unsupported || journal is SyncJournalLoad.Unsupported -> Pair.TooNew
            base is SyncBaseLoad.Unreadable -> Pair.Broken(Problem.BASE_UNREADABLE)
            journal is SyncJournalLoad.Unreadable -> Pair.Broken(Problem.JOURNAL_UNREADABLE)
            base is SyncBaseLoad.Missing && journal is SyncJournalLoad.Loaded -> Pair.Broken(Problem.BASE_MISSING)
            journal is SyncJournalLoad.Missing && base.loadedBase?.journalEstablished == true -> Pair.Broken(Problem.JOURNAL_MISSING)
            else -> Pair.Usable(base.loadedBase, (journal as? SyncJournalLoad.Loaded)?.journal)
        }
    }

    @Throws(IOException::class)
    fun write(base: SyncBase) = require(this.base.write(base, lockTimeoutMillis))

    @Throws(IOException::class)
    fun write(journal: SyncJournal) = require(this.journal.write(journal, lockTimeoutMillis))

    /** For a caller that runs inside a library transaction. */
    @Throws(IOException::class)
    fun writeInsideTransaction(base: SyncBase, journal: SyncJournal) {
        check(storage.guard.isHeld) { "the library guard must be held" }
        require(this.base.writeInsideTransaction(base))
        require(this.journal.writeInsideTransaction(journal))
    }

    private fun require(write: SyncBaseWrite) = when (write) {
        is SyncBaseWrite.Written -> Unit
        is SyncBaseWrite.Busy -> throw IOException("the library is busy")
        is SyncBaseWrite.Failed -> throw write.failure
        is SyncBaseWrite.NotEncodable -> throw IOException("the base cannot be encoded", write.failure)
    }

    private fun require(write: SyncJournalWrite) = when (write) {
        is SyncJournalWrite.Written -> Unit
        is SyncJournalWrite.Busy -> throw IOException("the library is busy")
        is SyncJournalWrite.Failed -> throw write.failure
        is SyncJournalWrite.NotEncodable -> throw IOException("the journal cannot be encoded", write.failure)
    }

    /** Both files byte for byte, to put them back. */
    inner class Original {
        private val base = this@ProviderFiles.base.read()
        private val journal = this@ProviderFiles.journal.read()

        /**
         * The journal first: "pruned base and the original intent" sends a record once more, while
         * a pruned journal could have lost the only trace of an offer nobody answered.
         *
         * @return what could not be put back.
         */
        fun restore(): List<String> = listOfNotNull(
            restoring("sync journal") { put(provider.journalFile, journal) },
            restoring("sync base") { put(provider.baseFile, base) },
        )

        private fun put(file: File, read: FileRead) = when (read) {
            is FileRead.Bytes -> io.writeAtomically(read.data, file, storage.tmpFolder)
            is FileRead.Missing -> io.removeDurably(file)
            is FileRead.Unreadable -> throw read.cause
        }
    }

    companion object {
        fun restoring(name: String, restore: () -> Unit): String? = try {
            restore()
            null
        } catch (failure: IOException) {
            "$name restore failed: ${failure.javaClass.simpleName}"
        }

        /** The folders of every provider this device has ever synced with. */
        fun all(storage: StorageLocations): List<ProtocolLocations> =
            storage.syncProvidersFolder.list().orEmpty().sorted().mapNotNull(storage::protocolLocations)
                .filter { it.folder.isDirectory }
    }
}
