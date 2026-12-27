package com.khm.snippets.core.projection

import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.LibraryGuard
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.model.SnippetDisplayOrder
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.StrictDecodeFailure
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseFile
import com.khm.snippets.core.sync.base.SyncBaseLoad
import com.khm.snippets.core.sync.base.SyncBaseWrite
import com.khm.snippets.core.wire.SyncEnvelope
import java.io.IOException
import java.util.UUID

/**
 * The last envelope projected for every record: the clocks, origins and extension bags
 * the two library files cannot hold (`Sync/library-metadata.json`).
 *
 * Derived state, with one exception. The confirmed base can stand in for a lost sidecar
 * at the price of one conservative push per record; but for an ordinary record that
 * carries unresolved losing versions of a secure body, the sidecar is where those live
 * between rounds. So an unreadable sidecar stops sync, and is never replaced.
 *
 * Besides live envelopes it holds up to [MAXIMUM_RETAINED_COPY_IDENTITIES] body-free
 * tombstones, see [replacedBy]. They never leave the device.
 *
 * Immutable; every operation returns a new value.
 */
class ProjectionSidecar private constructor(internal val base: SyncBase) {

    constructor(envelopes: Map<UUID, SyncEnvelope>) : this(SyncBase(envelopes = envelopes))

    /** Pass this as the `metadata` of [LibraryProjection.currentEnvelopes]. */
    val envelopes: Map<UUID, SyncEnvelope> get() = base.envelopes

    /** This sidecar with [changed] envelopes replaced: a move between the files, or a resolved conflict. */
    fun recording(changed: Iterable<SyncEnvelope>): ProjectionSidecar = ProjectionSidecar(base.recording(changed))

    /**
     * The sidecar to keep after a projection gave [current] (`projectionSidecar(for:replacing:)`).
     *
     * It is [current] plus the identity of every ordinary conflict copy that left the
     * library. `conflictCopy.v1` lives nowhere else on this device, and a tombstone on
     * the wire carries no `x`. Without this memory a copy that is deleted and restored
     * would come back on its reserved id without provenance, and every device that still
     * holds the copy would see an unrelated record there and stop.
     *
     * A secure envelope counts as well. The vault record of a secure copy keeps its
     * provenance, but after a demotion the envelope here is still the secure one until the
     * next projection. Swift remembers nothing then: a copy that is demoted, deleted and
     * restored within moments stops every other device.
     */
    fun replacedBy(current: Map<UUID, SyncEnvelope>): ProjectionSidecar {
        val retained = envelopes.values
            .filter { it.id !in current }
            .mapNotNull { ConflictCopies.retainedCopyIdentity(if (it.secure) it.copy(secure = false) else it) }
            .sortedWith { first, second ->
                val newestFirst = second.hlc.compareTo(first.hlc)
                if (newestFirst != 0) newestFirst else SnippetDisplayOrder.compareUuidStrings(first.id, second.id)
            }
        val next = HashMap(current)
        for (identity in retained.take(MAXIMUM_RETAINED_COPY_IDENTITIES)) next[identity.id] = identity
        // `copy` keeps what is already encoded of an unchanged envelope.
        return ProjectionSidecar(base.copy(envelopes = next))
    }

    /** The sidecar after [RemoteApplication.apply] installed [applied]; its tombstones leave the projection. */
    fun afterApplying(applied: List<SyncEnvelope>): ProjectionSidecar {
        val current = HashMap<UUID, SyncEnvelope>()
        for ((id, envelope) in envelopes) if (!envelope.deleted) current[id] = envelope
        for (envelope in applied) if (envelope.deleted) current.remove(envelope.id) else current[envelope.id] = envelope
        return replacedBy(current)
    }

    /**
     * The sidecar after the vault was removed from this device: without the secure records
     * and without the losing versions this build understands, which were ciphertext of that
     * vault. Members of a newer format stay.
     */
    fun forgettingVault(forgottenIds: Set<UUID>): ProjectionSidecar = ProjectionSidecar(forgettingVault(base, forgottenIds))

    /** Whether a losing secure version still waits in here (`hasPendingSecureConflicts`). */
    val holdsUnresolvedConflicts: Boolean get() = envelopes.values.any(ConflictCopies::hasUnresolvedContentConflict)

    /** Whether any record here is or was secure (`hasSecureSyncHistory`). */
    val holdsSecureHistory: Boolean get() = holdsSecureHistory(envelopes.values)

    override fun equals(other: Any?): Boolean = this === other || other is ProjectionSidecar && base == other.base
    override fun hashCode(): Int = base.hashCode()
    override fun toString(): String = "ProjectionSidecar(${envelopes.size})"

    companion object {

        /** A restoration is normally an immediate undo; the bound only keeps a long history finite. */
        const val MAXIMUM_RETAINED_COPY_IDENTITIES: Int = 256

        val EMPTY: ProjectionSidecar = ProjectionSidecar(SyncBase.EMPTY)

        /** The rule of [holdsSecureHistory], for the agreed base as well. */
        fun holdsSecureHistory(envelopes: Collection<SyncEnvelope>): Boolean = envelopes.any {
            it.secure || SwiftSemantics.get(it.x, SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY) != null
        }

        /** The rule of [ProjectionSidecar.forgettingVault], for the envelopes of the agreed base as well. */
        fun forgettingVault(base: SyncBase, forgottenIds: Set<UUID>): SyncBase = base.mappingEnvelopes { envelope ->
            if (envelope.secure || envelope.id in forgottenIds) return@mappingEnvelopes null
            val kept = envelope.x.filterKeys { !ConflictCopies.isContentConflictV1Extension(it) }
            if (kept.size == envelope.x.size) envelope else envelope.copy(x = kept)
        }

        /** `null` when [base] holds anything a sidecar never does: it is some other file. */
        internal fun of(base: SyncBase): ProjectionSidecar? =
            if (base == SyncBase(envelopes = base.envelopes)) ProjectionSidecar(base) else null
    }
}

/** What loading the sidecar found. */
sealed class ProjectionSidecarLoad {

    class Loaded(val sidecar: ProjectionSidecar) : ProjectionSidecarLoad()

    /** No file. Project with the cached sidecar, or else with the agreed base as metadata. */
    object Missing : ProjectionSidecarLoad()

    /** Another schema. Stops sync (`schemaTooNew`); never written over. */
    data class Unsupported(val version: Long) : ProjectionSidecarLoad()

    /** The file is there and is not a sidecar. Stops sync (`localLibraryQuarantined`); never written over. */
    class Unreadable(val cause: SyncBaseLoad.Unreadable.Cause) : ProjectionSidecarLoad()
}

/**
 * Loading and writing `Sync/library-metadata.json`.
 *
 * The format is that of `base.json` ([com.khm.snippets.core.sync.base.SyncBaseCodec]) with
 * only `envelopes` filled in, as in Swift, and its strictness: one entry that does not
 * decode makes the whole file unreadable. A document with any other member set (a cursor,
 * a record version, `journalEstablished`) is a provider's base in the wrong place and is
 * refused as well; Swift would read its envelopes.
 *
 * The sidecar is written by a projection, by an apply and by a move between the files.
 * The last two hold the library guard; a projection computes outside it and publishes
 * with [replaceIfUnchanged], so it can never write over a newer handoff.
 *
 * All calls block on file I/O.
 */
class ProjectionSidecarFile(
    private val baseFile: SyncBaseFile,
    private val guard: LibraryGuard,
) {

    constructor(storage: StorageLocations, io: DurableFileIo = DurableFileIo.Default) :
        this(SyncBaseFile(storage.syncLibraryMetadataFile, storage.guard, storage.tmpFolder, io), storage.guard)

    /** The bytes now, for a projection that decodes them later and off the calling thread. */
    fun read(): FileRead = baseFile.read()

    fun load(): ProjectionSidecarLoad = decode(read())

    /** Writes [sidecar] under the guard. Only [SyncBaseWrite.Written] means it is durable. */
    fun write(sidecar: ProjectionSidecar, lockTimeoutMillis: Long): SyncBaseWrite = baseFile.write(sidecar.base, lockTimeoutMillis)

    /** [write] for a caller inside a library transaction. */
    fun writeWhileHolding(held: LibraryGuard.Held, sidecar: ProjectionSidecar): SyncBaseWrite =
        baseFile.writeWhileHolding(held, sidecar.base)

    /** [write] for a caller inside a library transaction that has no [LibraryGuard.Held] to show, such as a move between the files. */
    @Throws(IOException::class)
    internal fun writeInsideTransaction(sidecar: ProjectionSidecar) {
        check(guard.isHeld) { "the library guard must be held" }
        when (val written = baseFile.writeInsideTransaction(sidecar.base)) {
            is SyncBaseWrite.Written -> Unit
            is SyncBaseWrite.Failed -> throw written.failure
            is SyncBaseWrite.NotEncodable -> throw IOException("the sidecar cannot be encoded", written.failure)
            is SyncBaseWrite.Busy -> error("no lock was asked for")
        }
    }

    /**
     * Writes [sidecar] only while the file still holds what [read] returned as [expected].
     *
     * @return `null` when it does not: something else wrote it, and the library has to be
     *   projected again.
     */
    fun replaceIfUnchanged(expected: FileRead, sidecar: ProjectionSidecar, lockTimeoutMillis: Long): SyncBaseWrite? {
        val held = guard.acquire(lockTimeoutMillis) ?: return SyncBaseWrite.Busy
        return try {
            if (sameContents(baseFile.read(), expected)) baseFile.writeWhileHolding(held, sidecar.base) else null
        } finally {
            held.close()
        }
    }

    companion object {

        /** The outcome for bytes read earlier. Pure: no file access. */
        fun decode(read: FileRead): ProjectionSidecarLoad = when (val load = SyncBaseFile.decode(read)) {
            is SyncBaseLoad.Missing -> ProjectionSidecarLoad.Missing
            is SyncBaseLoad.Unsupported -> ProjectionSidecarLoad.Unsupported(load.version)
            is SyncBaseLoad.Unreadable -> ProjectionSidecarLoad.Unreadable(load.cause)
            is SyncBaseLoad.Loaded -> ProjectionSidecar.of(load.base)?.let { ProjectionSidecarLoad.Loaded(it) }
                ?: ProjectionSidecarLoad.Unreadable(
                    SyncBaseLoad.Unreadable.Cause.Undecodable(StrictDecodeFailure(StrictDecodeFailure.Kind.INCONSISTENT, "")),
                )
        }

        /** Whether two reads of the file saw the same thing. Two failed reads never did. */
        fun sameContents(first: FileRead, second: FileRead): Boolean = when (first) {
            is FileRead.Missing -> second is FileRead.Missing
            is FileRead.Bytes -> second is FileRead.Bytes && first.data.contentEquals(second.data)
            is FileRead.Unreadable -> false
        }
    }
}
