package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.projection.LibrarySyncFailure
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext

// How a round ends early, besides a `SyncTransportFailure` and cancellation. None of these
// leaves the package.

/** Sync must stop until the user looks at it (`SyncEngineFailure`). */
internal class SafetyStop(
    val reason: HaltReason,
    val detail: HaltDetail,
    val context: RecoveryContext? = null,
    cause: Throwable? = null,
) : Exception("sync stopped: ${detail.code}", cause) {

    constructor(reason: HaltReason, code: SyncHaltCode, cause: Throwable? = null) : this(reason, code.detail(), null, cause)
}

/** The state already shows the stop this round ended with; there is nothing to add to it. */
internal class AlreadyHalted : Exception("sync is halted")

/** The backend will never take a record as it is (Swift: a `SyncEngineFailure` with `backendRefused`). */
internal class BackendRefusal(val detail: String) : Exception("the backend refused a record")

/**
 * The library guard could not be taken. Nothing was written, so this is like a process that
 * died before the write, and the next round goes on from there. (Swift writes these files
 * without the lock and has no such case.)
 */
internal class ProtocolFileBusy : Exception("the library is busy")

/** The stop for what the library refused, or `null` when trying again may help. */
internal fun LibrarySyncFailure.asStop(): SafetyStop =
    SafetyStop(problem.haltReason, SyncHaltCode.LIBRARY_REFUSED.detail("problem" to problem.name), null, this)
