package com.khm.snippets.core.git

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncSubmitResult
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import java.util.UUID

/** The outcome of each submitted record, and the tree edits and new blobs of the accepted ones. */
internal class GitCommitPlan(
    val results: List<SyncSubmitResult>,
    val edits: GitTreeEdits,
    val blobs: Collection<GitObject>,
) {
    val acceptedCount: Int get() = results.count { it.outcome is SyncSubmitOutcome.Accepted }
}

/**
 * Applies a batch to a snapshot in order, each record compare-and-swapped against the
 * head plus the records already accepted earlier in the batch, exactly like a sequential
 * backend. Writes nothing.
 */
internal class GitCommitPlanner(private val store: GitSnapshotStore, private val plain: GitPlainLibrary) {
    private val results = ArrayList<SyncSubmitResult>()
    private val blobs = LinkedHashMap<GitObjectId, GitObject>()
    private val edits = LinkedHashMap<List<String>, GitObjectId?>()

    /** A planner makes one plan. */
    fun plan(records: List<WireRecord>, head: GitSnapshot): GitCommitPlan {
        if (head.manifest.mode == GitLibraryMode.PLAIN_TEXT) planPlain(records, head) else planEncrypted(records, head)
        return GitCommitPlan(results, edits, blobs.values)
    }

    private fun reject(record: WireRecord, rejection: SyncRejection) {
        results.add(SyncSubmitResult(record.id, SyncSubmitOutcome.Rejected(rejection)))
    }

    /** Refuses a record no reader would take. On its own: the rest of the batch still syncs. */
    private fun isRefusedForSize(record: WireRecord): Boolean {
        if (GitRecordFile.fits(record)) return false
        reject(record, SyncRejection.Permanent("record_too_large"))
        return true
    }

    private fun accept(record: WireRecord, content: ByteArray, at: (GitObjectId) -> GitRecordLocation): GitRecordLocation {
        val blob = GitObject(GitObjectType.BLOB, content)
        val location = at(blob.id)
        blobs[blob.id] = blob
        edits[location.path] = blob.id
        results.add(SyncSubmitResult(record.id, SyncSubmitOutcome.Accepted(record.rev, location.version)))
        return location
    }

    // MARK: Encrypted

    private fun planEncrypted(records: List<WireRecord>, head: GitSnapshot) {
        val fanouts = HashMap<String, List<GitTreeEntry>>()
        for (record in records) {
            if (isRefusedForSize(record)) continue
            val path = GitSyncLayout.recordPath(record.id)
            val current = edits[path.components]
                ?: fanouts.getOrPut(path.prefix) { head.fanout[path.prefix]?.let(store::entries).orEmpty() }
                    .firstOrNull { it.isNamed(path.name) }?.id
            if (current != null) {
                if (record.recordVersion != GitRecordFile.version(current)) {
                    val remote = store.record(record.id, blobs[current] ?: store.blob(current))
                    reject(record, SyncRejection.Conflict(remote))
                    continue
                }
            } else if (record.recordVersion != null) {
                // Tombstones are saves, so a generation with no file was removed by hand.
                // That is remote data loss and goes to review, not an endless conflict.
                throw SyncTransportFailure.RemoteDataReset("git_record_removed")
            }
            accept(record, GitRecordFile.encode(record)) { GitRecordLocation.Record(record.id, it) }
        }
    }

    // MARK: Plain text

    /**
     * Ordinary snippets become Markdown under `snippets/`, everything else ciphertext under
     * `records/`, and a record that moves between the two (made secure, deleted, recreated)
     * leaves its old file behind in history only.
     */
    private fun planPlain(records: List<WireRecord>, head: GitSnapshot) {
        val codec = plain.requireCodec()
        val current = plain.locations(head)
        val usedNames = head.snippetsTree?.let(store::entries).orEmpty().mapNotNullTo(HashSet()) { it.nameString }
        for (record in records) {
            if (isRefusedForSize(record)) continue
            val location = current[record.id]
            if (location != null) {
                if (record.recordVersion != location.version) {
                    reject(record, SyncRejection.Conflict(plain.read(record.id, location, blobs).record))
                    continue
                }
            } else if (record.recordVersion != null) {
                // The edit names a Markdown file that was deleted by hand: answer with the
                // deletion every device derives, and let the engine merge the two. A
                // ciphertext file never goes away by itself.
                val deleted = GitRecordFile.markdownBlob(record.recordVersion)
                    ?: throw SyncTransportFailure.RemoteDataReset("git_record_removed")
                val tombstone = plain.handDeletion(record.id, deleted)
                plain.pendingDeletions[record.id] = tombstone
                reject(record, SyncRejection.Conflict(tombstone))
                continue
            }

            val envelope = open(record, codec)
            val markdown = envelope?.let(GitPlainSnippetFile::renderOrNull)
            val target = if (envelope != null && markdown != null) {
                val name = markdownName(envelope, location, head, current, usedNames)
                usedNames.add(name)
                accept(record, markdown) { GitRecordLocation.Markdown(name, it) }
            } else {
                accept(record, GitRecordFile.encode(record)) { GitRecordLocation.Record(record.id, it) }
            }
            if (location != null && location.path != target.path) {
                edits[location.path] = null
                if (location is GitRecordLocation.Markdown) usedNames.remove(location.name)
            }
            current[record.id] = target
        }
    }

    /** The file name for a snippet: its present one unless the snippet was renamed or has none. */
    private fun markdownName(
        envelope: SyncEnvelope,
        location: GitRecordLocation?,
        head: GitSnapshot,
        current: Map<UUID, GitRecordLocation>,
        usedNames: MutableSet<String>,
    ): String {
        val snippetName = envelope.fields?.name.orEmpty()
        if (location is GitRecordLocation.Markdown) {
            val previous = blobs[location.blob] ?: store.blobOrNull(location.blob)
            if (previous == null || !GitPlainSnippetFile.isRenamed(previous.content, snippetName)) return location.name
            usedNames.remove(location.name)
        } else if (location is GitRecordLocation.Record) {
            // A Markdown file restored by hand while a tombstone shadowed it still claims
            // this id. Overwrite it, or it would keep the id and this snippet's file would
            // become a copy.
            val shadowed = plain.index(head)[envelope.id]
            if (shadowed != null && current.values.none { it.path == shadowed.path }) return shadowed.name
        }
        val base = GitPlainSnippetFile.fileName(snippetName, envelope.id)
        var name = base
        var suffix = 2
        while (name in usedNames) {
            name = "${base.removeSuffix(GitPlainSnippetFile.FILE_EXTENSION)}-$suffix${GitPlainSnippetFile.FILE_EXTENSION}"
            suffix += 1
        }
        return name
    }

    /**
     * The envelope inside `record`, or null when it does not open under the library key; it
     * is then stored as the ciphertext it is. A cipher the platform cannot provide is
     * neither: that ends the call, because storing a readable snippet as ciphertext would
     * take its file away.
     */
    private fun open(record: WireRecord, codec: GitPlainCodec): SyncEnvelope? = try {
        WireCodec.open(record, codec.sealer)
    } catch (failure: SnippetCrypto.Failure) {
        if (failure is SnippetCrypto.Failure.CryptoUnavailable) throw failure
        null
    } catch (_: SyncEnvelope.Failure) {
        null
    } catch (_: CanonicalJson.Failure) {
        null
    }
}
