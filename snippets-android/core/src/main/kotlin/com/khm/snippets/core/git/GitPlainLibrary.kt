package com.khm.snippets.core.git

import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.text.FoundationText
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import java.util.UUID

/** The file that holds one record. */
internal sealed class GitRecordLocation {
    abstract val blob: GitObjectId
    abstract val path: List<String>
    abstract val version: SyncRecordVersion

    /** Ciphertext under `records/`. */
    data class Record(val id: UUID, override val blob: GitObjectId) : GitRecordLocation() {
        override val path: List<String> get() = GitSyncLayout.recordPath(id).components
        override val version: SyncRecordVersion get() = GitRecordFile.version(blob)
    }

    /** A Markdown file directly under `snippets/`. */
    data class Markdown(val name: String, override val blob: GitObjectId) : GitRecordLocation() {
        override val path: List<String> get() = listOf(GitPlainSnippetFile.DIRECTORY_NAME, name)
        override val version: SyncRecordVersion get() = GitRecordFile.markdownVersion(blob)

        /** What an id derived from this file is derived from. */
        val identityPath: String get() = "${GitPlainSnippetFile.DIRECTORY_NAME}/$name"
    }
}

/** Reads one ciphertext record. A cached object that has gone missing is not a damaged record. */
internal fun GitSnapshotStore.record(id: UUID, blob: GitObject): WireRecord = try {
    GitRecordFile.decode(blob.content, id, GitRecordFile.version(blob.id))
} catch (_: GitSyncLayoutException) {
    // A damaged or future-format file is delivered as an unopenable record, so the engine
    // quarantines this one snippet instead of every device stopping.
    unreadableRecord(id, GitRecordLocation.Record(id, blob.id))
}

private fun unreadableRecord(id: UUID, location: GitRecordLocation): WireRecord =
    WireRecord(id, "git-unreadable-${location.blob.hex}", deleted = false, blob = ByteArray(0), recordVersion = location.version)

/**
 * The Markdown half of a plain-text library: which file is which snippet, reading files
 * as sealed records, and the tombstones derived for files deleted by hand.
 *
 * Belongs to one transport and is used by one operation at a time.
 */
internal class GitPlainLibrary(private val store: GitSnapshotStore, private val codec: GitPlainCodec?) {
    class Outcome(
        val record: WireRecord,
        /** The file rewritten with fresh `sync` metadata, for a file edited by hand. */
        val normalized: NormalizedFile?,
    )

    class NormalizedFile(val name: String, val content: ByteArray)

    /**
     * Hand deletions not yet recorded as tombstones under `records/`. Retried on later
     * fetches until one is (by this device or another), so a lost race or a failed push
     * does not leave the deletion known only to devices that happened to see it.
     */
    val pendingDeletions = LinkedHashMap<UUID, WireRecord>()

    // A fetch compares two snapshots, and reading an index means reading every file.
    private val indexes = object : LinkedHashMap<GitObjectId, Map<UUID, GitRecordLocation.Markdown>>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<GitObjectId, Map<UUID, GitRecordLocation.Markdown>>): Boolean =
            size > 2
    }

    fun requireCodec(): GitPlainCodec = codec ?: throw permanentFailure("git_key_required")

    /**
     * Every Markdown file under `snippets/`, by the id it declares (or is derived from its
     * path).
     *
     * Several files claiming one id are copies. The one named for the id (`…-<id8>.md`)
     * keeps it, else the first by name; every other copy becomes its own snippet with an id
     * derived from its path, rather than taking the original over.
     */
    fun index(snapshot: GitSnapshot): Map<UUID, GitRecordLocation.Markdown> {
        val tree = snapshot.snippetsTree ?: return emptyMap()
        indexes[tree]?.let { return it }
        val claims = LinkedHashMap<UUID, MutableList<GitRecordLocation.Markdown>>()
        for (entry in store.entries(tree)) {
            val name = entry.nameString
            if (!entry.isRegularFile || name == null || !GitPlainSnippetFile.isSnippetFileName(name)) continue
            val file = GitRecordLocation.Markdown(name, entry.id)
            val id = GitPlainSnippetFile.declaredId(store.blob(entry.id).content, file.identityPath)
            claims.getOrPut(id) { ArrayList(1) }.add(file)
        }
        val index = LinkedHashMap<UUID, GitRecordLocation.Markdown>()
        for ((id, files) in claims) {
            val sorted = files.sortedWith { first, second -> FoundationText.compare(first.name, second.name) }
            val owner = sorted.firstOrNull { GitPlainSnippetFile.isNamedFor(it.name, id) } ?: sorted[0]
            index[id] = owner
            for (copy in sorted) {
                if (copy == owner) continue
                val derived = GitPlainSnippetFile.derivedId(copy.identityPath)
                if (derived !in claims && derived !in index) index[derived] = copy
            }
        }
        indexes[tree] = index
        return index
    }

    /**
     * Every record's file, by id. A ciphertext record wins over a Markdown file with the
     * same id, so a readable file can never shadow a secure snippet or a deletion.
     */
    fun locations(snapshot: GitSnapshot): MutableMap<UUID, GitRecordLocation> {
        val result = LinkedHashMap<UUID, GitRecordLocation>()
        for ((prefix, tree) in snapshot.fanout) {
            for ((id, blob) in store.recordEntries(tree, prefix)) result[id] = GitRecordLocation.Record(id, blob)
        }
        for ((id, file) in index(snapshot)) if (id !in result) result[id] = file
        return result
    }

    /** Reads a record from its file; `extra` holds files of a commit that is still being built. */
    fun read(id: UUID, location: GitRecordLocation, extra: Map<GitObjectId, GitObject> = emptyMap()): Outcome {
        val blob = extra[location.blob] ?: store.blob(location.blob)
        return when (location) {
            is GitRecordLocation.Record -> Outcome(store.record(id, blob), normalized = null)
            is GitRecordLocation.Markdown -> readMarkdown(id, location, blob)
        }
    }

    private fun readMarkdown(id: UUID, location: GitRecordLocation.Markdown, blob: GitObject): Outcome {
        val sealer = requireCodec().sealer
        val reading = try {
            GitPlainSnippetFile.read(blob.content, location.identityPath, id)
        } catch (_: GitPlainSnippetFile.Failure) {
            // Unreadable by hand: quarantine this one snippet, as for a damaged record.
            return Outcome(unreadableRecord(id, location), normalized = null)
        }
        // A sealer that fails says nothing about the file, so its failure is the call's.
        val record = WireCodec.seal(reading.envelope, sealer).copy(recordVersion = location.version)
        val rewritten = if (reading.edited) GitPlainSnippetFile.renderOrNull(reading.envelope) else null
        return Outcome(record, rewritten?.let { NormalizedFile(location.name, it) })
    }

    /**
     * The tombstone every device derives for a Markdown file deleted by hand: one tick
     * after the deleted file's clock, on the foreign device, without the in-app marker, so
     * it goes through the same safety as any unexplained deletion. Null when the file was
     * not readable, so there is nothing to delete.
     */
    fun handDeletion(id: UUID, file: GitRecordLocation.Markdown): WireRecord? =
        envelopeOf(id, store.blob(file.blob))?.let { seal(tombstoneAfter(it)) }

    /**
     * [handDeletion] for an edit that names a deleted file by its blob. Without the file (a
     * cache this device lost) the deletion carries the lowest clock, so an edit made since
     * outranks it rather than halting sync.
     */
    fun handDeletion(id: UUID, blob: GitObjectId): WireRecord {
        val previous = store.blobOrNull(blob)?.let { envelopeOf(id, it) }
        return seal(
            if (previous != null) tombstoneAfter(previous)
            else SyncEnvelope.tombstone(id, secure = false, Hlc.of(0, 0, Hlc.FOREIGN_DEVICE), Hlc.FOREIGN_DEVICE),
        )
    }

    private fun envelopeOf(id: UUID, blob: GitObject): SyncEnvelope? = try {
        GitPlainSnippetFile.read(blob.content, "${GitPlainSnippetFile.DIRECTORY_NAME}/deleted.md", id).envelope
    } catch (_: GitPlainSnippetFile.Failure) {
        null
    }

    private fun tombstoneAfter(previous: SyncEnvelope): SyncEnvelope =
        previous.tombstoned(GitPlainSnippetFile.bumped(previous.hlc), Hlc.FOREIGN_DEVICE)

    private fun seal(envelope: SyncEnvelope): WireRecord = WireCodec.seal(envelope, requireCodec().sealer)
}
