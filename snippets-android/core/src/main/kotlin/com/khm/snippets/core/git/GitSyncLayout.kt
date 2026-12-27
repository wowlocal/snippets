package com.khm.snippets.core.git

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.wire.WireRecord
import java.security.MessageDigest
import java.util.UUID

// What a Snippets library looks like inside a Git repository (the layout half of
// `snippets/Core/Git/GitSyncTransport.swift`, mirrored by `snippets-linux/src/git_layout.rs`).
// Every byte written here is hashed into an object id that the other platforms must
// reproduce, so the files are built by hand and not by a JSON library.

/**
 * How a Git library stores its records, fixed when the library is created and named by
 * the manifest's `recordProfile`. A build that does not know a profile refuses the
 * library rather than misreading it.
 */
enum class GitLibraryMode(val recordProfile: String) {
    /** Every record is ciphertext under `records/`. */
    ENCRYPTED("snippets-wire-v1"),

    /**
     * Ordinary snippets are readable Markdown files under `snippets/` that people can
     * browse, diff and edit. Secure snippets and deletions stay ciphertext under
     * `records/`, exactly as in an encrypted library.
     */
    PLAIN_TEXT("snippets-plain-v1");

    companion object {
        fun fromRecordProfile(profile: String): GitLibraryMode? = entries.firstOrNull { it.recordProfile == profile }
    }
}

/** What the content of a repository can be wrong about (`GitSyncLayoutError`). */
class GitSyncLayoutException(val kind: Kind) : Exception(kind.name) {
    enum class Kind {
        /** The branch holds something else. It is never written to. */
        NOT_A_LIBRARY,

        /** A library written by a newer build, which this one must not rewrite. */
        INCOMPATIBLE_SCHEMA,
        MALFORMED_RECORD,

        /** The disposable cache no longer holds an object a snapshot needs. */
        MISSING_OBJECT,
    }

    override fun equals(other: Any?): Boolean = other is GitSyncLayoutException && kind == other.kind
    override fun hashCode(): Int = kind.hashCode()
}

/** Names and fixed texts of the repository layout. */
object GitSyncLayout {
    const val MANIFEST_NAME = "snippets-sync.json"
    const val README_NAME = "README.md"
    const val RECORDS_NAME = "records"

    /** Recovery envelopes and other key-distribution files. Never record data. */
    const val KEYS_NAME = "keys"

    fun readme(mode: GitLibraryMode): String = when (mode) {
        GitLibraryMode.ENCRYPTED -> ENCRYPTED_README
        GitLibraryMode.PLAIN_TEXT -> PLAIN_README
    }

    /** Where a record lives below `records/`. */
    data class RecordPath(val prefix: String, val name: String) {
        val components: List<String> get() = listOf(RECORDS_NAME, prefix, name)
    }

    fun recordPath(id: UUID): RecordPath {
        val text = Uuids.lowercase(id)
        return RecordPath(text.substring(0, 2), "$text.json")
    }

    /** Exactly two characters of `[0-9a-f]`. */
    fun isFanoutName(name: String): Boolean = name.length == 2 && name.all { it in '0'..'9' || it in 'a'..'f' }

    /** The id a file in the fanout directory `prefix` names, or null when it is not a record file. */
    fun recordId(fileName: String, prefix: String): UUID? {
        if (!fileName.endsWith(".json")) return null
        val text = fileName.dropLast(".json".length)
        return if (text.startsWith(prefix)) Uuids.parseLowercase(text) else null
    }

    private const val PLAIN_README =
        "# Snippets library (plain text)\n\n" +
        "This repository holds a Snippets library. The Snippets apps read and write it directly over " +
        "git; there is no Snippets server.\n\n" +
        "Ordinary snippets are readable Markdown files directly in `snippets/`: a few lines of front " +
        "matter (name, keyword, tags, enabled, pinned), then the snippet text. Edit them in any editor " +
        "or on the web and the apps pick the change up on their next sync. Leave the `id` and `sync` " +
        "lines alone. A copied file becomes a new snippet, a new Markdown file becomes a new snippet, " +
        "and deleting a file deletes the snippet on every device. Files in subfolders are ignored, and " +
        "restoring a deleted snippet's file from history does not bring it back; recreate it in the app.\n\n" +
        "Everything stays in git history. A snippet that was ordinary once remains readable in old " +
        "commits even after it is made secure or deleted.\n\n" +
        "Secure snippets, deletions and snippets carrying sync bookkeeping (such as conflict copies) are " +
        "encrypted under `records/`; only your own devices can open them. `keys/recovery.json` holds the " +
        "library key sealed under your offline recovery code.\n\n" +
        "Do not rebase or force-push this branch. Snippets treats a removed encrypted record or a " +
        "replaced `snippets-sync.json` as a reset of the remote library and stops syncing until you " +
        "review it on one of your devices.\n"

    private const val ENCRYPTED_README =
        "# Snippets library\n\n" +
        "This repository holds an end-to-end encrypted Snippets library. The Snippets apps read and " +
        "write it directly over git; there is no Snippets server.\n\n" +
        "Every file under `records/` is ciphertext. Names, keywords, tags and bodies can be decrypted " +
        "only on your own devices. `keys/recovery.json` holds the library key sealed under your offline " +
        "recovery code; without that code it is useless.\n\n" +
        "Do not edit, rebase, or force-push this branch by hand. Snippets treats a removed record or a " +
        "replaced `snippets-sync.json` as a reset of the remote library and stops syncing until you " +
        "review it on one of your devices.\n"
}

/** `snippets-sync.json`: the marker, the random dataset id and the storage mode of a library. */
data class GitSyncManifest(
    val datasetId: UUID,
    val mode: GitLibraryMode = GitLibraryMode.ENCRYPTED,
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
) {
    /** The bytes of Foundation's sorted, pretty-printed encoder plus one line feed. */
    fun encoded(): ByteArray = Utf8.encode(
        "{\n" +
            "  \"datasetID\" : \"${Uuids.lowercase(datasetId)}\",\n" +
            "  \"format\" : \"$FORMAT\",\n" +
            "  \"recordProfile\" : \"${mode.recordProfile}\",\n" +
            "  \"schemaVersion\" : $schemaVersion\n" +
            "}\n",
    )

    companion object {
        const val FORMAT = "snippets-git-sync"

        /** What `initializeRepository` writes. Every build that knows Git sync reads it. */
        const val CURRENT_SCHEMA_VERSION = 1

        /**
         * A library whose keys were replaced (`replaceLibrary`). The layout is that of
         * schema 1. The number exists to keep out builds from before `keys/vault.json`:
         * they would join with their old vault and upload secure snippets under the
         * retired vault key, which every other device refuses.
         */
        const val ROTATED_SCHEMA_VERSION = 2

        private const val MAXIMUM_BYTES = 16_384
        private val KEYS = setOf("datasetID", "format", "recordProfile", "schemaVersion")

        /**
         * A branch without our `format` marker is someone else's data
         * ([GitSyncLayoutException.Kind.NOT_A_LIBRARY]). One with the marker but an unknown
         * schema was written by a newer build and must not be rewritten by this one
         * ([GitSyncLayoutException.Kind.INCOMPATIBLE_SCHEMA]).
         */
        @Throws(GitSyncLayoutException::class)
        fun decode(data: ByteArray): GitSyncManifest {
            val file = if (data.size <= MAXIMUM_BYTES) GitJsonObject.parse(data) else null
            if (file == null || file.serializedText("format") != FORMAT) {
                throw GitSyncLayoutException(GitSyncLayoutException.Kind.NOT_A_LIBRARY)
            }
            fun incompatible(): Nothing = throw GitSyncLayoutException(GitSyncLayoutException.Kind.INCOMPATIBLE_SCHEMA)
            if (file.keys != KEYS || file.text("format") == null) incompatible()
            val schemaVersion = file.integer("schemaVersion") ?: incompatible()
            if (schemaVersion !in CURRENT_SCHEMA_VERSION..ROTATED_SCHEMA_VERSION) incompatible()
            val mode = file.text("recordProfile")?.let(GitLibraryMode::fromRecordProfile) ?: incompatible()
            val datasetId = file.text("datasetID")?.let(Uuids::parseLowercase) ?: incompatible()
            return GitSyncManifest(datasetId, mode, schemaVersion.toInt())
        }
    }
}

/**
 * One record file. Sorted keys and no spaces, so identical records hash to the same blob
 * and an unchanged re-upload is a no-op.
 */
object GitRecordFile {
    const val MAXIMUM_BLOB_BYTES = 900_000
    const val MAXIMUM_REVISION_BYTES = 256
    private val KEYS = setOf("blob", "deleted", "id", "rev")

    /** Whether the record fits the limits a reader enforces. */
    fun fits(record: WireRecord): Boolean =
        record.blobByteCount <= MAXIMUM_BLOB_BYTES && Utf8.encode(record.rev).size in 1..MAXIMUM_REVISION_BYTES

    fun encode(record: WireRecord): ByteArray = Bytes.concat(
        Utf8.encode("{\"blob\":\"${Base64Std.encode(record.blobBytes)}\",\"deleted\":${record.deleted},"),
        Utf8.encode("\"id\":\"${Uuids.lowercase(record.id)}\",\"rev\":"),
        // `JSONEncoder` without escaped slashes spells a string as canonical JSON does.
        CanonicalJson.encode(JsonValue.Utf8(Utf8.encode(record.rev))),
        Utf8.encode("}\n"),
    )

    @Throws(GitSyncLayoutException::class)
    fun decode(data: ByteArray, id: UUID, version: SyncRecordVersion): WireRecord {
        fun malformed(): Nothing = throw GitSyncLayoutException(GitSyncLayoutException.Kind.MALFORMED_RECORD)
        if (data.size > MAXIMUM_BLOB_BYTES * 2) malformed()
        val file = GitJsonObject.parse(data) ?: malformed()
        if (file.keys != KEYS || file.text("id") != Uuids.lowercase(id)) malformed()
        val rev = file.text("rev") ?: malformed()
        if (Utf8.encode(rev).size !in 1..MAXIMUM_REVISION_BYTES) malformed()
        val deleted = file.boolean("deleted") ?: malformed()
        val blob = file.text("blob")?.let(Base64Std::decodeCanonical) ?: malformed()
        if (blob.size > MAXIMUM_BLOB_BYTES) malformed()
        return WireRecord(id, rev, deleted, blob, version)
    }

    /** The version of a ciphertext record: the git blob id of its file. */
    fun version(blob: GitObjectId): SyncRecordVersion = SyncRecordVersion(Utf8.encode(RECORD_PREFIX + blob.hex))

    /**
     * A Markdown file's version says so, so a version whose file is gone can be told
     * apart from a removed ciphertext record without the (disposable) cache.
     */
    fun markdownVersion(blob: GitObjectId): SyncRecordVersion = SyncRecordVersion(Utf8.encode(MARKDOWN_PREFIX + blob.hex))

    /** The Markdown blob a record version names, if it names one. */
    fun markdownBlob(version: SyncRecordVersion): GitObjectId? {
        val text = version.data.decodeUtf8Lossy()
        return if (text.startsWith(MARKDOWN_PREFIX)) GitObjectId.fromHex(text.substring(MARKDOWN_PREFIX.length)) else null
    }

    private const val RECORD_PREFIX = "git-blob-sha1:"
    private const val MARKDOWN_PREFIX = "git-md-blob-sha1:"
}

/** `git1.<dataset>.<commit>`: what a [SyncCursor] of this transport says. Opaque to the engine. */
data class GitSyncCursor(val datasetId: UUID, val commit: GitObjectId) {
    val cursor: SyncCursor get() = SyncCursor("git1.${Uuids.lowercase(datasetId)}.${commit.hex}")

    companion object {
        fun parse(cursor: SyncCursor): GitSyncCursor? {
            val parts = cursor.rawValue.split('.')
            if (parts.size != 3 || parts[0] != "git1") return null
            val datasetId = Uuids.parseLowercase(parts[1]) ?: return null
            val commit = GitObjectId.fromHex(parts[2]) ?: return null
            return GitSyncCursor(datasetId, commit)
        }
    }
}

/**
 * The identities derived from where a library is and which one it is. All start from
 * [GitRepositoryLocation.canonicalIdentity], so a repository reached over HTTPS and over
 * SSH is one library, and all are shared with the other platforms.
 */
object GitSyncIdentities {
    /** The repository and branch, as the engine binds a checkpoint to them. */
    fun account(canonicalIdentity: String, refName: String): SyncAccountIdentity =
        SyncAccountIdentity(accountDigest(canonicalIdentity, refName))

    /** One library on that branch. */
    fun dataset(canonicalIdentity: String, refName: String, datasetId: UUID): SyncDatasetIdentity =
        SyncDatasetIdentity(sha256("snippets-git-dataset-v1\n$canonicalIdentity\n$refName\n${Uuids.lowercase(datasetId)}"))

    /** Which repository and branch an object cache belongs to. */
    fun cacheScope(canonicalIdentity: String, refName: String): String =
        Bytes.toHex(accountDigest(canonicalIdentity, refName))

    /** The name a library's key is stored under (`GitSyncKeyStore.Scope.account`). */
    fun keyStoreAccount(canonicalIdentity: String, refName: String, datasetId: UUID): String =
        "git-library-v1-" + shortDigest("snippets-git-key-v1\n$canonicalIdentity\n$refName\n${Uuids.lowercase(datasetId)}")

    /** The folder of the engine's base and journal for one library (`gitProtocolLocations`). */
    fun syncStateFolderKey(canonicalIdentity: String, refName: String, datasetId: UUID): String = shortDigest(
        listOf("snippets.sync.provider.v1", "git", canonicalIdentity, refName, Uuids.lowercase(datasetId))
            .joinToString("\u0000"),
    )

    private fun accountDigest(canonicalIdentity: String, refName: String): ByteArray =
        sha256("snippets-git-account-v1\n$canonicalIdentity\n$refName")

    private fun shortDigest(text: String): String = Bytes.toHex(sha256(text), 0, 16)

    private fun sha256(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(Utf8.encode(text))
}
