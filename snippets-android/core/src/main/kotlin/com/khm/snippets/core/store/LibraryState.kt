package com.khm.snippets.core.store

import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.vault.SecureSnippetStore
import java.util.UUID

enum class LibraryPhase {
    /** [LibraryStore.load] has not finished. Every change is refused. */
    LOADING,

    READY,

    /**
     * `snippets.json` could not be read and was preserved, or is gone although it was synced
     * ([LibraryState.isMissing]), or a restored one still waits for its review. Every change is refused except an explicit recovery.
     */
    QUARANTINED,
}

/**
 * The library at one instant. Immutable, and a new instance for every publication.
 *
 * It shows what is in memory. An edit appears here before it is on disk and stays here
 * when it cannot be written: [writeFailure] then says so.
 */
class LibraryState internal constructor(
    val phase: LibraryPhase,
    /** The ordinary snippets in storage order, which is not the display order. */
    val ordinary: List<Snippet>,
    /** The secure snippets as the vault lists them, always with an empty `content`. */
    val secureShells: List<Snippet>,
    /** Grows with every change of the three above. A change of [writeFailure] alone keeps it. */
    val revision: Long,
    /** Set while changes cannot be saved; the store keeps trying. */
    val writeFailure: WriteFailure?,
    /** With [LibraryPhase.QUARANTINED]: there was no file, so there is nothing preserved either. */
    val isMissing: Boolean = false,
) {
    override fun toString(): String =
        "LibraryState($phase, ordinary=${ordinary.size}, secure=${secureShells.size}, revision=$revision, writeFailure=$writeFailure)"
}

/** Why the last write of `snippets.json` did not happen. The changes are still in memory. */
data class WriteFailure(
    val cause: Cause,
    /** Failed attempts since the last successful write. */
    val consecutive: Int,
    /**
     * Whether the last failed [LibraryStore.flush] put the library into a recovery file,
     * which [LibraryStore.unsavedCopies] offers at the next launch. Later edits are not in it.
     */
    val isSetAside: Boolean = false,
) {
    enum class Cause {
        /** Another writer held the library for the whole timeout. */
        BUSY,

        /** The write itself failed: storage full, an I/O error. */
        IO,

        /** `snippets.json` is there and is not a library any more. It is not written over. */
        UNREADABLE,

        /** A timestamp has no JSON spelling. */
        NOT_REPRESENTABLE,
    }
}

/** Where a change came from. */
enum class ChangeOrigin {
    /** The user, through this store or the vault. */
    LOCAL,

    /** A writer that went around the store. */
    EXTERNAL,

    /** The sync round itself. It must not start another round. */
    REMOTE_SYNC,
}

/**
 * What sync hears from the store (`SnippetStoreSyncDelegate`).
 *
 * Every function is called synchronously, on the thread that made the change, **while the
 * store holds its lock**, so calls arrive in the order of the changes and an intent is
 * known before the change it explains can reach the disk or [LibraryStore.readForSync].
 * An implementation records what it is told and starts work elsewhere: it must not block,
 * and must not wait for the store.
 */
interface StoreSyncDelegate {
    /** After memory, the unsaved mark and [LibraryStore.state] show the change. */
    fun libraryDidChange(origin: ChangeOrigin)

    /** The user deleted these. Before the matching [libraryDidChange]. */
    fun userDidDeleteSnippets(ids: Set<UUID>)

    /** The user brought these back. Before the matching [libraryDidChange]. */
    fun userDidRestoreSnippets(ids: Set<UUID>)
}

/** The answer of a store operation that can fail for an expected reason. */
sealed interface StoreResult<out T> {
    data class Success<out T>(val value: T) : StoreResult<T>
    data class Failure(val reason: StoreFailure) : StoreResult<Nothing>
}

/** Why an operation did not happen. Nothing changed, except as [WriteFailed] says. */
sealed interface StoreFailure {
    data object NotLoaded : StoreFailure

    /** The library is quarantined ([LibraryPhase.QUARANTINED]). */
    data object RecoveryRequired : StoreFailure

    /** A recovery was asked for a library that is not quarantined. Import normally. */
    data object RecoveryNotRequired : StoreFailure

    data object NotFound : StoreFailure

    /** The operation does not exist for a secure snippet, or would touch its body. */
    data object NotAvailableForSecure : StoreFailure

    /** The token was used, belongs to an older deletion of the same snippet, or was dropped. */
    data object UndoUnavailable : StoreFailure

    data object EmptyImport : StoreFailure

    /** The whole import was refused. [conflicts] holds the first [ImportPlanner.MAXIMUM_REPORTED_CONFLICTS] of [count]. */
    data class ImportConflicts(val conflicts: List<ImportConflict>, val count: Int) : StoreFailure

    data class InvalidLink(val error: SnippetDeepLink.Error) : StoreFailure

    /** What the link would replace is not what the user reviewed (`ReviewError.libraryChanged`). */
    data object LinkReviewOutdated : StoreFailure

    /** The changes are in memory and could not be written. The next successful write includes them. */
    data class WriteFailed(val failure: WriteFailure) : StoreFailure

    /** The vault refused the change. */
    data class VaultRefused(val cause: SecureSnippetStore.Failure) : StoreFailure
}

/**
 * A field-level edit; `null` leaves a field alone. The store sanitizes the keyword and
 * normalizes the tags. [content] is for ordinary snippets only.
 */
data class SnippetChanges(
    val name: String? = null,
    val keyword: String? = null,
    val content: String? = null,
    val tags: List<String>? = null,
    val isEnabled: Boolean? = null,
    val isPinned: Boolean? = null,
) {
    override fun toString(): String = "SnippetChanges(redacted)"
}

/** Brings back one deleted ordinary snippet, once. Valid for this process only. */
data class DeletionToken internal constructor(val snippetId: UUID, internal val serial: Long)

/** A finished deletion. */
class Deletion internal constructor(
    val id: UUID,
    /** The display name the snippet had. */
    val name: String,
    val wasSecure: Boolean,
    /** `null` for a secure snippet, whose deletion is final. */
    val undo: DeletionToken?,
) {
    override fun toString(): String = "Deletion($id, wasSecure=$wasSecure)"
}

/**
 * A received link that has been read and changed nothing yet (`IncomingSnippetLinkCoordinator.Review`).
 * [LibraryStore.reviewLink] makes one; so can an app that kept the parts of a review itself.
 */
class LinkReview(
    val kind: SnippetDeepLink.Kind,
    /** What the link describes. It is stored disabled. */
    val incoming: Snippet,
    /** The snippet a share link would overwrite, as it was when the review was made. */
    val replaced: Snippet?,
) {
    override fun toString(): String = "LinkReview($kind, replaces=${replaced != null})"
}

/** The durable ordinary library, as [LibraryStore.readForSync] shows it. */
class DurableLibrary internal constructor(
    /** Exactly what `snippets.json` holds. */
    val snippets: List<Snippet>,
    /** The store's change counter. Two reads with one generation saw one library. Starts again in every process. */
    val generation: Long,
)
