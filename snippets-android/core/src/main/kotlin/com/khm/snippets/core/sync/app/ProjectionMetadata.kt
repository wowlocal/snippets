package com.khm.snippets.core.sync.app

import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.LibraryGuard
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.projection.LibrarySyncFailure
import com.khm.snippets.core.projection.ProjectionSidecar
import com.khm.snippets.core.projection.ProjectionSidecarFile
import com.khm.snippets.core.projection.ProjectionSidecarLoad
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.sync.base.SyncBaseWrite
import java.io.File
import java.io.IOException

/**
 * The one projection sidecar of this process, with the last value anybody knew
 * (`projectionMetadata` in `SnippetLibraryBridge.swift`).
 *
 * The file is the truth. The remembered value stands in only while there is no file, which
 * is the case after a write that failed on a device that had none.
 *
 * Thread-safe. Blocks on file I/O.
 */
class ProjectionMetadata(
    locations: StorageLocations,
    private val io: DurableFileIo = DurableFileIo.Default,
    private val lockTimeoutMillis: Long = 2_000,
) {
    private val file = ProjectionSidecarFile(locations, io)
    private val path = locations.syncLibraryMetadataFile
    private val guard: LibraryGuard = locations.guard

    /** The last bytes that were decoded, and what they were. Most rounds find the file unchanged. */
    @Volatile private var decoded: Pair<FileRead.Bytes, ProjectionSidecar>? = null

    @Volatile private var remembered: ProjectionSidecar? = null

    fun read(): FileRead = file.read()

    /** `null` when nothing was ever projected. */
    @Throws(LibrarySyncFailure::class)
    fun decode(read: FileRead): ProjectionSidecar? {
        decoded?.let { (bytes, sidecar) -> if (ProjectionSidecarFile.sameContents(bytes, read)) return sidecar }
        return when (val load = ProjectionSidecarFile.decode(read)) {
            is ProjectionSidecarLoad.Loaded -> load.sidecar.also { if (read is FileRead.Bytes) decoded = read to it }
            is ProjectionSidecarLoad.Missing -> remembered
            is ProjectionSidecarLoad.Unsupported -> throw LibrarySyncFailure(LibrarySyncFailure.Problem.SIDECAR_SCHEMA_UNSUPPORTED)
            is ProjectionSidecarLoad.Unreadable -> throw LibrarySyncFailure(LibrarySyncFailure.Problem.SIDECAR_UNREADABLE)
        }
    }

    @Throws(LibrarySyncFailure::class)
    fun load(): ProjectionSidecar? = decode(read())

    /**
     * Keeps what a projection of [read] gave. Best effort: a lost write costs one push per
     * record, and the next projection tries again.
     *
     * @return `false` when something else wrote the file since [read]: project again.
     */
    fun publish(read: FileRead, sidecar: ProjectionSidecar): Boolean {
        val written = file.replaceIfUnchanged(read, sidecar, lockTimeoutMillis) ?: return false
        remembered = sidecar
        if (written !is SyncBaseWrite.Written) decoded = null
        return true
    }

    /** Changes the file from what it holds now. For what must be durable. */
    @Throws(LibrarySyncFailure::class, IOException::class)
    fun update(change: (ProjectionSidecar) -> ProjectionSidecar) = guard.withLock(lockTimeoutMillis) {
        writeInsideTransaction(change(load() ?: ProjectionSidecar.EMPTY))
    }

    /** For a caller that runs inside a library transaction, where the guard is taken and cannot be handed on. */
    @Throws(IOException::class)
    fun writeInsideTransaction(sidecar: ProjectionSidecar) {
        file.writeInsideTransaction(sidecar)
        remembered = sidecar
    }

    /** Puts back the exact bytes [read] saw. */
    @Throws(IOException::class)
    fun restore(read: FileRead, temporaryDirectory: File) {
        check(guard.isHeld) { "the library guard must be held" }
        when (read) {
            is FileRead.Bytes -> io.writeAtomically(read.data, path, temporaryDirectory)
            is FileRead.Missing -> io.removeDurably(path)
            is FileRead.Unreadable -> throw IOException("there is nothing to restore")
        }
        remembered = (ProjectionSidecarFile.decode(read) as? ProjectionSidecarLoad.Loaded)?.sidecar
    }

    /** After the vault was removed from this device, the value in memory must not speak for it any more. */
    fun forgetRemembered() {
        remembered = null
        decoded = null
    }
}
