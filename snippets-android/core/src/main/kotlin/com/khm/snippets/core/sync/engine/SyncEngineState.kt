package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason

/** What the engine is doing (`SyncEngine.State`). Data only; the app phrases it. Times are seconds since 2001. */
sealed class SyncEngineState {

    /** Never ran, was cancelled, or is closed. */
    object Disabled : SyncEngineState() {
        override fun toString(): String = "Disabled"
    }

    /** @param lastSync when the last round of this engine finished, or `null`. */
    data class Idle(val lastSync: Double?) : SyncEngineState()

    object Syncing : SyncEngineState() {
        override fun toString(): String = "Syncing"
    }

    /**
     * The backend did not answer, or did not take everything: something of this device is still to
     * be sent. An automatic round before [retryAfter] does nothing.
     */
    data class Offline(val retryAfter: Double) : SyncEngineState()

    /** @param detail the transport's own words or closed code; data, never shown as it is. */
    data class NeedsAuthentication(val detail: String) : SyncEngineState()

    /** Something only the user can repair. Not a safety stop: trying again is safe. */
    data class NeedsAttention(val cause: Cause) : SyncEngineState() {
        sealed class Cause {
            /** @param detail the backend's words, or a closed code of the transport such as `git_key_required`. */
            data class BackendRefused(val detail: String) : Cause()

            object PushUnsupported : Cause() {
                override fun toString(): String = "PushUnsupported"
            }

            /** Another engine finished a recovery and may have replaced the transport's state: see [SyncEngine.requiresTransportRestart]. */
            object TransportRestartRequired : Cause() {
                override fun toString(): String = "TransportRestartRequired"
            }
        }
    }

    /**
     * Everything that could be done was done, and [count] secure records wait for this
     * device's vault or its key. It heals by itself; rounds go on.
     */
    data class WaitingForVault(val count: Int) : SyncEngineState()

    /**
     * A safety stop. It survives a restart and only [SyncEngine.performRecovery] ends it:
     * healing a mass deletion by itself would mean deleting, and healing an integrity
     * failure would mean trusting what just failed.
     */
    data class Halted(
        val reason: HaltReason,
        /** One of [SyncHaltCode], with its arguments. */
        val detail: HaltDetail,
        /** What went wrong with the stop itself, if anything. */
        val problem: HaltProblem? = null,
    ) : SyncEngineState()

    val isHalted: Boolean get() = this is Halted
}

/**
 * Why a record stays on this device while everything else is synced. Nothing of it is lost, cut
 * or taken for sent, and it goes out by itself once it can.
 */
enum class SyncHoldReason(
    /** Closed, like the codes of a transport. */
    val code: String,
) {
    /** The record is larger than one record may be. It has to be made smaller. */
    RECORD_TOO_LARGE("record_too_large"),

    /**
     * The record itself may be small enough, but it is in a conflict that is not: the other
     * version of it in this library is too large and has to go out first, or the two do not
     * fit together and the other one waits on the backend. Making one of them smaller, or
     * deleting it, settles it.
     */
    CONFLICT_TOO_LARGE("conflict_too_large"),
}

/** A failure to store or clear a safety stop (Swift appends a sentence to the detail). */
enum class HaltProblem {
    /** The stop holds in this process only. [SyncEngineEvents.safetyHaltNotSaved] was called. */
    NOT_SAVED,

    /** The recovery was not applied, because the reviewed stop could not be verified or cleared on disk. */
    NOT_CLEARED,

    /** The recovery **was** applied, and its stop could not be cleared afterwards. */
    NOT_CLEARED_AFTER_RECOVERY,

    /** The stop is not the one that was reviewed, or is not on disk. Nothing was applied. */
    REVIEW_OUTDATED,
}

/**
 * The closed vocabulary of [HaltDetail.code] as the engine writes it. The codes are stored
 * in `state.json`: never rename or reuse one.
 */
enum class SyncHaltCode(val code: String) {

    // Protocol files
    BASE_UNREADABLE("base.unreadable"),

    /** Argument `version`. */
    BASE_SCHEMA_UNSUPPORTED("base.schema"),

    /** `journal.json` proves that sync was set up, and `base.json` is gone. */
    BASE_MISSING("base.missing"),
    BASE_NOT_SAVED("base.notSaved"),
    JOURNAL_UNREADABLE("journal.unreadable"),

    /** Argument `version`. */
    JOURNAL_SCHEMA_UNSUPPORTED("journal.schema"),

    /** `base.json` proves that a journal existed, and it is gone. */
    JOURNAL_MISSING("journal.missing"),
    JOURNAL_NOT_SAVED("journal.notSaved"),

    /** Argument `version`. */
    STATE_SCHEMA_UNSUPPORTED("state.schema"),

    // The primary library
    LIBRARY_QUARANTINED("library.quarantined"),
    LIBRARY_STILL_UNREADABLE("library.stillUnreadable"),
    LIBRARY_RECOVERY_NOT_FINISHED("library.recoveryNotFinished"),

    /** The library refused to be read or written; argument `problem` names a `LibrarySyncFailure.Problem`. */
    LIBRARY_REFUSED("library.refused"),

    // Conflict copies
    /** The conflict graph in the journal and the records contradict each other. */
    CONFLICT_GRAPH_CONTRADICTED("conflict.graph"),
    CONFLICT_COPY_COLLISION("conflict.collision"),
    CONFLICT_MALFORMED("conflict.malformed"),
    CONFLICT_EVIDENCE_REFUSED("conflict.evidence"),

    /** A pending envelope has no recorded offer, so its generation is unknown. */
    OFFER_LOST("journal.offerLost"),

    // Deletions. Arguments `live`, `deletions`, `allowed`.
    MASS_DELETION("deletion.mass"),

    /** Below the ordinary limit, but not what was reviewed. */
    MASS_DELETION_CHANGED("deletion.changed"),

    // Account
    ACCOUNT_CHANGED("account.changed"),
    ACCOUNT_CHECKPOINT_UNBOUND("account.unbound"),
    ACCOUNT_SCOPE_MISSING("account.scopeMissing"),
    ACCOUNT_CHANGED_DURING_ROUND("account.changedDuringRound"),
    ACCOUNT_RESET_NOT_FINISHED("account.resetNotFinished"),

    // Dataset
    /** Argument `detail`: the transport's closed code. */
    REMOTE_DATA_RESET("remote.reset"),
    REMOTE_LIBRARY_REPLACED("remote.replaced"),
    REMOTE_CHECKPOINT_UNBOUND("remote.unbound"),
    REMOTE_LIBRARY_REPLACED_DURING_ROUND("remote.replacedDuringRound"),
    REMOTE_LIBRARY_REPLACED_DURING_ACCOUNT_REVIEW("remote.replacedDuringAccountReview"),
    REMOTE_RESET_NOT_FINISHED("remote.resetNotFinished"),

    // Transport checkpoint
    /** Argument `detail`, when the transport gave one. */
    CHECKPOINT_UNREADABLE("checkpoint.unreadable"),
    CHECKPOINT_RESET_NOT_FINISHED("checkpoint.resetNotFinished"),

    /** The backend restarted a paged fetch without a complete snapshot. */
    FETCH_RESTARTED_WITHOUT_SNAPSHOT("checkpoint.fetchRestarted"),

    /** The pages of one fetch were partly snapshot and partly delta. */
    FETCH_MODE_CHANGED("checkpoint.fetchModeChanged"),

    // Vault
    /** Argument `records`: how many belong to another vault. */
    OTHER_VAULT("vault.other"),
    OTHER_VAULT_CONFLICT_COPY("vault.otherConflictCopy"),

    /** A reviewed reset has to finish a sealed conflict copy first: unlock the vault and review again. */
    VAULT_LOCKED_DURING_RESET("vault.lockedDuringReset"),
    LIBRARY_CHANGED_DURING_RESET("library.changedDuringReset");

    fun detail(vararg arguments: Pair<String, Any?>): HaltDetail =
        HaltDetail.of(code, arguments.mapNotNull { (name, value) -> value?.let { name to it.toString() } }.toMap())

    companion object {
        /** The code of [detail], or `null` for one this build does not know. */
        fun of(detail: HaltDetail): SyncHaltCode? = entries.firstOrNull { it.code == detail.code }
    }
}
