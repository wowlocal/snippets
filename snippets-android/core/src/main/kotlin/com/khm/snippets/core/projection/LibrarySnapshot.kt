package com.khm.snippets.core.projection

import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.text.FoundationText
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * `snippets.json` and `Vault/vault.json` as one library transaction read them, or as one
 * should write them.
 *
 * Always built from decoded files, never from a store's memory: `vault.json` keeps whole
 * milliseconds, so a timestamp stamped in memory does not equal its own decoded form and
 * the record would look edited on the next read.
 */
data class LibrarySnapshot(
    val snippets: List<Snippet>,
    /** `null` when this device has no vault. */
    val vault: VaultDocument?,
) {

    /** `liveIDs()`: what the deletion guard counts. */
    val liveIds: Set<UUID>
        get() = snippets.mapTo(HashSet()) { it.id }.apply { vault?.records?.forEach { add(it.id) } }

    fun primaryState(id: UUID): PrimaryState {
        val snippet = snippets.firstOrNull { it.id == id }
        val record = vault?.record(id)
        return when {
            snippet != null && record != null -> PrimaryState.Duplicate(snippet, record, vault.kid, vault.vaultSalt)
            snippet != null -> PrimaryState.Plain(snippet)
            record != null -> PrimaryState.Secure(record, vault.kid, vault.vaultSalt)
            else -> PrimaryState.Absent
        }
    }

    /** [primaryState] of every id, in one pass. */
    internal fun primaryStates(): Map<UUID, PrimaryState> {
        val states = HashMap<UUID, PrimaryState>()
        for (snippet in snippets) if (snippet.id !in states) states[snippet.id] = PrimaryState.Plain(snippet)
        if (vault == null) return states
        for (record in vault.records) {
            when (val known = states[record.id]) {
                null -> states[record.id] = PrimaryState.Secure(record, vault.kid, vault.vaultSalt)
                is PrimaryState.Plain ->
                    states[record.id] = PrimaryState.Duplicate(known.snippet, record, vault.kid, vault.vaultSalt)
                else -> Unit
            }
        }
        return states
    }

    /** Whether every id of [expected] still holds what it held then. */
    internal fun matches(expected: Map<UUID, PrimaryState>): Boolean {
        val states = primaryStates()
        return expected.all { (id, state) -> (states[id] ?: PrimaryState.Absent) == state }
    }

    override fun toString(): String = "LibrarySnapshot(snippets=${snippets.size}, records=${vault?.records?.size})"
}

/**
 * What primary storage holds for one id (`SyncPrimaryState`): the token the engine
 * captures with its merge input and compares again when it applies the result, so that
 * an edit made while the network was busy is merged and not overwritten.
 */
sealed class PrimaryState {

    object Absent : PrimaryState() {
        override fun toString(): String = "Absent"
    }

    data class Plain(val snippet: Snippet) : PrimaryState()

    data class Secure(val record: VaultRecord, val vaultKid: String, val vaultSalt: String) : PrimaryState() {
        override fun toString(): String = "Secure($record)"
    }

    /** An interrupted move left the record in both files. */
    data class Duplicate(
        val snippet: Snippet,
        val record: VaultRecord,
        val vaultKid: String,
        val vaultSalt: String,
    ) : PrimaryState() {
        override fun toString(): String = "Duplicate($record)"
    }

    /** A library that is nothing but envelopes has no other token (`SyncPrimaryState.projected`). The app's never uses it. */
    data class Projected(val envelope: SyncEnvelope) : PrimaryState()
}

/**
 * The vault key as sync may use it. The caller asks `SecureSnippetStore.unlockedKeyringForSync()`,
 * which never prompts and never extends the session, and says here what came back. It also
 * closes the keyring; nothing in this package keeps or closes one.
 */
sealed class VaultKey {

    /** Locked, no key on this device, or no vault. Records that need the key wait. */
    object Locked : VaultKey()

    /** The vault is unlocked and still cannot produce a key. Stops sync if a record needs it. */
    object Unusable : VaultKey()

    /** The key of the vault that [kid] and [vaultSalt] name. It is never used on another vault's records. */
    class Open(val keyring: SnippetCrypto.Keyring, val kid: String, val vaultSalt: String) : VaultKey() {

        internal fun belongsTo(vault: VaultDocument): Boolean =
            FoundationText.canonicalEquals(kid, vault.kid) && FoundationText.canonicalEquals(vaultSalt, vault.vaultSalt)

        override fun toString(): String = "Open(redacted)"
    }
}

/**
 * The projection or an apply cannot go ahead (`SyncEngineFailure` thrown by
 * `SnippetLibraryBridge`). Nothing was changed. The engine turns [problem] into a sticky
 * halt with [Problem.haltReason]; the names are stable codes for the app to phrase.
 */
class LibrarySyncFailure(val problem: Problem, cause: Throwable? = null) :
    Exception("library sync refused: $problem", cause) {

    enum class Problem(val haltReason: HaltReason) {
        /** The vault file is there and cannot be read. Its records would look deleted. */
        VAULT_UNREADABLE(HaltReason.VAULT_UNREADABLE),

        /** There is no vault file although this device holds, or has synced, secure records. */
        VAULT_MISSING(HaltReason.VAULT_UNREADABLE),

        /** [VaultKey.Unusable], and a record needs the key. */
        VAULT_KEY_UNUSABLE(HaltReason.VAULT_UNREADABLE),

        /** A local record carries conflict data that is malformed or sealed by another vault. */
        LOCAL_CONFLICT_MALFORMED(HaltReason.LOCAL_LIBRARY_QUARANTINED),

        /** The device-local receipts of installed conflict copies cannot be read. */
        CONFLICT_RECEIPTS_MALFORMED(HaltReason.LOCAL_LIBRARY_QUARANTINED),

        /** An incoming record carries malformed conflict data, or an id came twice. */
        REMOTE_CONFLICT_MALFORMED(HaltReason.LOCAL_LIBRARY_QUARANTINED),

        /** Something unrelated occupies the reserved id of a conflict copy. */
        CONFLICT_COPY_COLLISION(HaltReason.LOCAL_LIBRARY_QUARANTINED),

        /** A prepared conflict copy does not match the losing version it claims to preserve. */
        CONFLICT_EVIDENCE_REFUSED(HaltReason.LOCAL_LIBRARY_QUARANTINED),

        /** A secure body did not authenticate, or its keyed hash is not the one it came with. */
        SECURE_BODY_REFUSED(HaltReason.LOCAL_LIBRARY_QUARANTINED),

        /** The library is quarantined and waits for the user's Check Again. */
        LIBRARY_QUARANTINED(HaltReason.LOCAL_LIBRARY_QUARANTINED),

        /** `snippets.json` is there and is no library any more. The next launch quarantines it. */
        LIBRARY_UNREADABLE(HaltReason.LOCAL_LIBRARY_QUARANTINED),

        /** The projection sidecar is of another schema. */
        SIDECAR_SCHEMA_UNSUPPORTED(HaltReason.SCHEMA_TOO_NEW),

        /** The projection sidecar cannot be read. It may hold the only copy of a losing version. */
        SIDECAR_UNREADABLE(HaltReason.LOCAL_LIBRARY_QUARANTINED),
    }
}

/**
 * A list of records that is changed by id, keeping its order: Swift's `firstIndex`,
 * `removeAll`, `insert(at: 0)` and `append` without scanning the list for every record
 * of a batch. A damaged file may repeat an id; replacing touches the first one and
 * removing takes all, as in Swift.
 */
internal class RecordList<T : Any>(private val original: List<T>, private val idOf: (T) -> UUID) {

    private val front = ArrayList<T?>()
    private val back = ArrayList<T?>(original)

    // Positions: >= 0 into `back`, < 0 is `-1 - index` into `front`.
    private val positions = HashMap<UUID, ArrayList<Int>>(original.size * 2)

    var isChanged = false
        private set

    init {
        for (index in original.indices) positions.getOrPut(idOf(original[index])) { ArrayList(1) }.add(index)
    }

    operator fun contains(id: UUID): Boolean = positions.containsKey(id)

    fun first(id: UUID): T? = positions[id]?.let { at(it.first()) }

    fun removeAll(id: UUID) {
        val removed = positions.remove(id) ?: return
        for (position in removed) set(position, null)
        isChanged = true
    }

    fun replaceOrInsertFirst(record: T) = replaceOr(record) {
        front.add(record)
        -front.size
    }

    fun replaceOrAppend(record: T) = replaceOr(record) {
        back.add(record)
        back.size - 1
    }

    private inline fun replaceOr(record: T, add: () -> Int) {
        val known = positions[idOf(record)]
        if (known != null) set(known.first(), record) else positions[idOf(record)] = arrayListOf(add())
        isChanged = true
    }

    fun toList(): List<T> = if (isChanged) front.asReversed().filterNotNull() + back.filterNotNull() else original

    private fun at(position: Int): T? = if (position >= 0) back[position] else front[-1 - position]

    private fun set(position: Int, record: T?) {
        if (position >= 0) back[position] = record else front[-1 - position] = record
    }
}
