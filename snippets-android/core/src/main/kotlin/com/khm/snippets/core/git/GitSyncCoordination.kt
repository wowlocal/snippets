package com.khm.snippets.core.git

import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.transport.SyncCursor
import java.util.UUID

/** How an explicitly requested sync round ended, as far as setup needs to know. */
enum class GitSyncRoundResult {
    /** The round completed now, both ways: nothing is pending, quarantined or waiting on this device. */
    SYNCED,

    /** The same, except for the [GitSyncCoordination.heldRecords]: no round will send or take them as they are. */
    HELD_BACK,

    /** Anything else: it failed, it halted, something is still pending, or sync is off. */
    NOT_SYNCED,
}

/** Sync could not be stopped: another account change or provider switch is running. Nothing of the block ran. */
class GitSyncBusyException : Exception("sync is busy with another change")

/**
 * What [GitSyncSetup] needs from whoever runs sync and owns the provider selection (the
 * sync coordinator implements it). Setup never reads the engine's files, picks a provider
 * or starts a round in any other way.
 *
 * Setup calls it from any thread, never on behalf of two operations at once, and never
 * from inside [withSyncStopped] except where a function says so. The properties answer
 * from memory; they are read again whenever a decision depends on them.
 */
interface GitSyncCoordination {
    /**
     * Git is what sync runs with, or has not finished with yet: its saved coordinates are the
     * ones in use, so they may change only with sync stopped, and only to the same repository
     * and branch.
     */
    val isGitActive: Boolean

    /**
     * Git is the selected provider, whether or not sync is on. The library it is connected to is
     * the one this device's secure snippets belong to, so a library that has replaced it there is
     * followed and not taken for a foreign one.
     */
    val isGitSelected: Boolean

    /** A provider switch (to or from anything) was started and has not finished, perhaps in an earlier launch. */
    val hasUnfinishedProviderSwitch: Boolean

    /**
     * Whether the Git connection may move to the library with this
     * [GitCoordinates.syncStateFolderKey]. False while an unfinished provider switch names
     * Git, as its target or as a source it has not left yet, at another location: the switch
     * could not be finished or undone at the next launch if that location moved.
     */
    fun mayMoveGitTo(syncStateFolderKey: String): Boolean

    /**
     * Whether the saved Git connection may be removed: Git is not the selected provider, and
     * no unfinished switch still needs its location. Asked right before removing it.
     */
    fun mayRemoveGit(): Boolean

    /**
     * Incoming records are held back because they are sealed under a vault this device does
     * not have, or cannot be applied until the vault is unlocked.
     */
    val isWaitingForVault: Boolean

    /** The records the last round had to leave where they are, because they are too large. Empty when there are none. */
    val heldRecords: Map<UUID, SyncHoldReason>

    /**
     * The closed detail of the state "needs attention" (`git_library_replaced`, …) while sync is
     * stopped on one. Null again after [withSyncStopped]: the connection may be another one now.
     */
    val attentionDetail: String?

    /**
     * Runs one full round now and waits for it, as Sync Now does: never paced or merged into
     * a round that had already started, because the caller's decision depends on what the
     * repository holds at this moment. Cancellable.
     */
    suspend fun syncNow(): GitSyncRoundResult

    /**
     * Runs [block] while no sync round runs and none can start, the current transport is shut
     * down, and no provider switch can begin; afterwards sync goes on with a transport built
     * from the saved connection as it is then (`withQuiescedCloudTransport`).
     *
     * [block] is not cancelled by this function, and whatever it throws is passed on. Waiting
     * for a round to wind down must be bounded: this may be called where the caller cannot
     * be cancelled any more.
     *
     * @throws GitSyncBusyException, before [block] starts, when sync cannot be stopped now.
     */
    suspend fun <T> withSyncStopped(block: suspend () -> T): T

    /**
     * The cursor in the engine's saved base for the library with this
     * [GitCoordinates.syncStateFolderKey]: the commit up to which this device has merged it.
     * Null when there is no readable base. Read inside [withSyncStopped].
     */
    suspend fun mergedCursor(syncStateFolderKey: String): SyncCursor?
}
