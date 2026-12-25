package com.khm.snippets.core.store

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.state.DurableFileIo
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A library that could not be saved before an earlier process ended
 * (`Backups/unsaved-….json`), for the app to offer back.
 */
class UnsavedCopy internal constructor(
    internal val file: File,
    /** The first digits of the digest of the `snippets.json` it was meant to replace. */
    internal val baseDigest: String,
    /** When it was written, milliseconds since 1970. */
    val savedAtMillis: Long,
    /** The complete ordinary library as it was in memory. Also a candidate for [LibraryStore.replaceQuarantinedLibrary]. */
    val snippets: List<Snippet>,
) {
    override fun toString(): String = "UnsavedCopy(${snippets.size} snippets)"
}

/**
 * The recovery files of [LibraryStore.flush].
 *
 * Swift writes them and never reads them back. To be able to, the name carries the digest
 * of the file the content was based on: over exactly that library the copy is the newer
 * version, deletions included; over any other it can only be merged. All calls block.
 */
internal class UnsavedCopies(private val locations: StorageLocations, private val io: DurableFileIo) {

    /** The file of this process: one, replaced by the next failure and removed once the library is saved. */
    private var own: File? = null

    /** @return whether [snippets] are safe in a file. */
    fun write(snippets: List<Snippet>, baseDigest: String, now: Double): Boolean {
        val data = try {
            SnippetLibraryCodec.encode(snippets)
        } catch (_: SnippetLibraryCodec.NotEncodable) {
            return false
        }
        val previous = own
        val suffix = suffix(baseDigest)
        val file = previous?.takeIf { it.name.endsWith(suffix) } ?: newFile(now, suffix)
        try {
            io.writeAtomically(data, file, locations.tmpFolder)
        } catch (_: IOException) {
            return false
        }
        own = file
        if (previous != null && previous != file) remove(previous)
        return true
    }

    /** The library on disk has everything the file of this process has. */
    fun discardOwn() {
        own?.let(::remove)
        own = null
    }

    /** What earlier processes left, oldest first. A file that cannot be read stays where it is. */
    fun list(): List<UnsavedCopy> = locations.backupsFolder.listFiles().orEmpty()
        .filter { it.name.startsWith(PREFIX) && it.name.endsWith(".json") && it != own }
        .sortedBy { it.name }
        .mapNotNull { file ->
            val data = (io.read(file) as? FileRead.Bytes)?.data ?: return@mapNotNull null
            val snippets = try {
                SnippetLibraryCodec.decode(data)
            } catch (_: SnippetLibraryCodec.Unreadable) {
                return@mapNotNull null
            }
            UnsavedCopy(file, file.name.removeSuffix(".json").substringAfterLast('-'), file.lastModified(), snippets)
        }

    /** A file that cannot be removed is offered again, which is harmless. */
    fun remove(file: File) {
        try {
            io.removeDurably(file)
        } catch (_: IOException) {
        }
    }

    private fun newFile(now: Double, suffix: String): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(AppleTime.displayUnixMillis(now)))
        var file = File(locations.backupsFolder, "$PREFIX$stamp$suffix")
        var count = 2
        while (io.exists(file)) {
            file = File(locations.backupsFolder, "$PREFIX$stamp-$count$suffix")
            count += 1
        }
        return file
    }

    companion object {
        const val PREFIX = "unsaved-"
        private const val DIGEST_DIGITS = 16

        /** `new` stands for "there was no `snippets.json`". */
        fun shortDigest(digest: String): String = if (digest.isEmpty()) "new" else digest.take(DIGEST_DIGITS)

        private fun suffix(digest: String) = "-${shortDigest(digest)}.json"
    }
}
