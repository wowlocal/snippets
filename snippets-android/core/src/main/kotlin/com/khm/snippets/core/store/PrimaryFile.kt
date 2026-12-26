package com.khm.snippets.core.store

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.library.LibraryWriter
import com.khm.snippets.core.merge.LocalMerge
import com.khm.snippets.core.model.Snippet

/**
 * What the store knows about `snippets.json` and how it writes it (the persistence worker
 * of `SnippetStore.swift`). Not thread-safe: [LibraryStore] calls it under its write lock.
 *
 * On Android nothing else writes the file while the store is unaware of it. If something
 * does, a write finds other bytes than [Known] and merges three ways, as in Swift.
 */
internal class PrimaryFile(private val writer: LibraryWriter) {

    /** The file as last read or written here: the common ancestor of the next merge. */
    class Known(val snippets: List<Snippet>, val digest: String)

    var known = Known(emptyList(), "")
        private set

    /** What a write left on disk. */
    class Written(
        val snippets: List<Snippet>,
        /** Set when another writer's change was folded in. */
        val merge: LocalMerge.Outcome?,
    )

    class Refused(val reason: WriteFailure.Cause) : Exception("the library was not written: $reason")

    @Throws(LibraryWriter.Failure.Unreadable::class)
    fun read(): LibraryWriter.Snapshot = writer.read()

    fun remember(snapshot: LibraryWriter.Snapshot) {
        known = Known(snapshot.snippets, snapshot.digest)
    }

    @Throws(Refused::class)
    fun write(local: List<Snippet>, lockTimeoutMillis: Long): Written = refusing {
        var merge: LocalMerge.Outcome? = null
        val outcome = try {
            writer.update(lockTimeoutMillis, known.digest, known.snippets) { onDisk ->
                merge = null
                when {
                    onDisk.digest == known.digest -> local
                    // The file is gone. That says nothing about the records in it.
                    !onDisk.fileExisted -> local
                    else -> LocalMerge.mergeLocal(known.snippets, local, onDisk.snippets).also { merge = it }.snippets
                }
            }
        } catch (failure: LibraryWriter.Failure.WriteFailed) {
            adoptWhatLanded(local)
            throw failure
        }
        known = Known(outcome.snippets, outcome.digest)
        Written(outcome.snippets, merge)
    }

    /** The explicit replacement of a quarantined library. */
    @Throws(Refused::class)
    fun replaceQuarantined(replacement: List<Snippet>, lockTimeoutMillis: Long) = refusing {
        val outcome = writer.replaceQuarantinedPrimary(replacement, lockTimeoutMillis, known.digest)
        known = Known(outcome.snippets, outcome.digest)
    }

    /**
     * An empty library, but only where there is none.
     *
     * @param replacesDamaged also in place of one that cannot be read; its bytes are kept beside it.
     * @return `false` when there is a file, and it stays as it is.
     */
    @Throws(Refused::class)
    fun startEmpty(replacesDamaged: Boolean, lockTimeoutMillis: Long): Boolean = refusing {
        val outcome = writer.replaceQuarantinedPrimaryIf(emptyList(), lockTimeoutMillis, known.digest) { data ->
            replacesDamaged && !isReadable(data)
        } ?: return@refusing false
        known = Known(outcome.snippets, outcome.digest)
        true
    }

    private fun isReadable(data: ByteArray): Boolean = try {
        SnippetLibraryCodec.decode(data)
        true
    } catch (_: SnippetLibraryCodec.Unreadable) {
        false
    }

    /**
     * A write can report a failure after its rename: the bytes are there and only the
     * directory could not be forced. Taking them for a stranger's edit would make the next
     * write a conflict of the user's text with itself.
     */
    private fun adoptWhatLanded(local: List<Snippet>) {
        val onDisk = try {
            writer.read()
        } catch (_: LibraryWriter.Failure.Unreadable) {
            return
        }
        if (onDisk.fileExisted && onDisk.snippets == local) remember(onDisk)
    }

    private inline fun <T> refusing(block: () -> T): T = try {
        block()
    } catch (failure: LibraryWriter.Failure) {
        throw Refused(
            when (failure) {
                is LibraryWriter.Failure.Busy -> WriteFailure.Cause.BUSY
                is LibraryWriter.Failure.Unreadable -> WriteFailure.Cause.UNREADABLE
                is LibraryWriter.Failure.WriteFailed ->
                    if (failure.step == LibraryWriter.Failure.WriteFailed.Step.ENCODE) {
                        WriteFailure.Cause.NOT_REPRESENTABLE
                    } else {
                        WriteFailure.Cause.IO
                    }
            },
        )
    }
}
