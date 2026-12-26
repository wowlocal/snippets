package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.LibrarySnapshot
import com.khm.snippets.core.projection.ProjectionSidecar
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * A device's library with the user in front of it, for the histories that run over both
 * [FileLibrary] and the real stores (`StoreLibrary`). What the user does is durable when it
 * returns, and never a step a process can die at.
 */
internal interface UserLibrary : SyncLibraryAccess {

    /** Whether the vault is open. */
    var isUnlocked: Boolean

    /** Runs between reading the library for a merge and applying the merge. */
    var beforeApply: suspend () -> Unit

    /** Told what an apply has made durable, as soon as it is. */
    var onApplied: (List<SyncEnvelope>) -> Unit

    /** `null` for a device without one. */
    val vault: TestVault?

    /** A device without a vault gets the one the others have. */
    suspend fun join(vault: TestVault)

    /** Both files, as a launch would read them. */
    val files: LibrarySnapshot
    val sidecar: ProjectionSidecar?
    val ordinary: List<Snippet>
    val liveIds: Set<UUID>

    fun isSecure(id: UUID): Boolean
    fun body(id: UUID): String
    fun snippet(id: UUID): Snippet
    fun bodies(): Map<UUID, String> = liveIds.associateWith(::body)

    /** Every record as sync would send it. */
    fun projected(agreed: Map<UUID, SyncEnvelope>): Map<UUID, SyncEnvelope>

    suspend fun add(id: UUID, body: String, name: String = "", keyword: String = "", tags: List<String> = emptyList(), secure: Boolean = false)
    suspend fun edit(id: UUID, body: String? = null, name: String? = null, tags: List<String>? = null, isPinned: Boolean? = null)

    /** @return what [restore] needs to undo it, or `null` when it is final. */
    suspend fun delete(id: UUID): Any?

    /** @return whether it is back. */
    suspend fun restore(deleted: Any): Boolean
    suspend fun promote(id: UUID)
    suspend fun demote(id: UUID)

    /** Another library file in place of this one, as after a damaged one was restored from a copy. */
    suspend fun replaceSnippets(snippets: List<Snippet>)

    /** The engine that runs over this library from now on. */
    fun attach(engine: SyncEngine) {}

    /** What [SyncEngineEvents.userDeletionIntentsConsumed] says. */
    fun deletionsConsumed(ids: Set<UUID>) {}

    /** The process has died and the app starts again. */
    suspend fun restart() {}
}
