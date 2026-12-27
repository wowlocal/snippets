package com.khm.snippets.android.feature.cloud

import androidx.compose.runtime.Immutable
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.core.cloud.CloudAccountKey
import com.khm.snippets.core.cloud.CloudApproval
import com.khm.snippets.core.cloud.CloudInvitation
import com.khm.snippets.core.cloud.CloudKit
import com.khm.snippets.core.cloud.CloudLibraryOption
import com.khm.snippets.core.cloud.CloudProblem
import java.util.UUID

/** What went wrong last, for the card on the account screen. */
@Immutable
data class CloudFailureUi(val problem: Problem, val origin: Origin = Origin.Other, val retryAfterSeconds: Int? = null) {
    sealed interface Problem {
        data class Account(val problem: CloudProblem) : Problem

        /** Sync could not be turned off, so nothing was signed out. */
        data object StillSyncing : Problem

        /** The library to finish belongs to an account that nobody is signed in to here. */
        data class OtherAccount(val libraryId: String) : Problem

        /** The server does not know the library any more, or not for this account. */
        data class LibraryGone(val libraryId: String) : Problem
        data object AccountRefused : Problem
    }

    enum class Origin { Approval, Other }
}

/** Why a sign-in request can no longer be used. */
enum class CloudRequestEnd { Expired, Rejected, Unsupported, Failed }

/**
 * The one screen, sheet or dialog that lies over the account screen (screens-cloud.md §3 to §10).
 * State of the flow and never of the navigation: some hold a secret, and none survives the process.
 */
@Immutable
sealed interface CloudOverlay {
    /**
     * @param offersDevice The server lets one device sign in another; false until it has said so.
     * @param refusals As those of [EnterKey].
     */
    data class Choose(val offersDevice: Boolean = false, val problem: CloudProblem? = null, val refusals: Int = 0) : CloudOverlay

    /**
     * @param retryAt Seconds since 1970 before which the server does not want to be asked again.
     * @param refusals How often it was refused: typing takes the error away, and the same one again is news.
     */
    data class EnterKey(val problem: CloudProblem? = null, val retryAt: Long? = null, val refusals: Int = 0) : CloudOverlay
    data class SaveKey(val key: CloudAccountKey) : CloudOverlay

    /** @param invitation Null while it is being made. */
    data class SignInRequest(val invitation: CloudInvitation? = null, val end: CloudRequestEnd? = null) : CloudOverlay
    data object Unlock : CloudOverlay
    data object Neither : CloudOverlay
    data class Pairing(
        val invitation: CloudInvitation? = null,
        val isChecking: Boolean = false,
        val hasPollError: Boolean = false,
        val isExpired: Boolean = false,
    ) : CloudOverlay

    /**
     * @param hasNoCamera Said over it, and what was typed is still there.
     * @param refusals As those of [EnterKey].
     */
    data class EnterKit(val failure: CloudFailureUi? = null, val hasNoCamera: Boolean = false, val refusals: Int = 0) : CloudOverlay

    /** @param isForKit Else for the invitation of another device. */
    data class NoCamera(val isForKit: Boolean) : CloudOverlay
    data object Paste : CloudOverlay
    data class Approve(val approval: CloudApproval) : CloudOverlay
    data class ShowKit(val kit: CloudKit) : CloudOverlay

    /** @param mismatches As the refusals of [EnterKey]. */
    data class CheckKit(val mismatches: Int = 0) : CloudOverlay

    /** @param isUnsaved The user has never said that it is saved, and can do that here. */
    data class ShowKey(val key: CloudAccountKey, val isUnsaved: Boolean = false) : CloudOverlay

    /** This device was signed in by another one and does not know the key. */
    data object KeyElsewhere : CloudOverlay
    data object Interrupted : CloudOverlay
    data object Unverified : CloudOverlay
    data class ChangeAccount(val libraryId: String?) : CloudOverlay
    data object NoOtherLibrary : CloudOverlay
    data object Disconnect : CloudOverlay

    /**
     * Leaving would lose a library its only key, for all this device knows, or the server refuses
     * the account and cannot be asked. [reason] says why.
     *
     * @param isSwitch The user is about to use another library or account, and does not disconnect.
     * @param isRefused The server refuses this account, perhaps for a while.
     * @param isGone The library is not there for this account any more, so nothing about it can be put right.
     * @param others More libraries whose setup was never finished.
     * @param hasKit `false` when the reason is that this device has the key and never had a kit.
     */
    data class DisconnectAnyway(
        val reason: CloudProblem,
        val libraryId: String?,
        val isGone: Boolean = false,
        val others: List<String> = emptyList(),
        val hasKit: Boolean = true,
        val isRefused: Boolean = false,
        val isSwitch: Boolean = false,
    ) : CloudOverlay
    data object Reset : CloudOverlay
    data object ResetFailed : CloudOverlay
    data object ScreenLockRequired : CloudOverlay

    /**
     * Whether an answer to this one is an answer to [other] too. Both may be on the screen within one
     * frame, and a second tap on the first must never agree to the second.
     */
    fun isSameQuestionAs(other: CloudOverlay): Boolean = when (this) {
        // What is agreed to is what was read.
        is Approve, is DisconnectAnyway -> this == other
        is EnterKit -> other is EnterKit && hasNoCamera == other.hasNoCamera
        // Else the same screen in another state.
        else -> javaClass == other.javaClass
    }
}

/** CLOUD-LIBRARY-CHOICE. Asked in the middle of an operation, so it lies over the overlay that began it. */
@Immutable
data class CloudChoice(val current: CloudLibraryOption?, val options: List<CloudLibraryOption>) {
    /** One other library instead of the one that is here: nothing to choose, only to agree to. */
    val switchTo: CloudLibraryOption? get() = options.singleOrNull()?.takeIf { current != null && it.id != current.id && it.isSelectable }
}

/** What the user did with a [CloudOverlay]. */
sealed interface CloudAnswer {
    /** Closed by the user, on this screen or dialog. */
    data object Dismiss : CloudAnswer

    /** Closed by content from outside the app, which the user wants to see now. */
    data object Closed : CloudAnswer

    /** `Back`, `Cancel Pairing`: a step back in place of leaving. */
    data object Back : CloudAnswer

    /** The primary button of a screen or dialog that has nothing to enter. */
    data object Confirm : CloudAnswer
    data object CreateAccount : CloudAnswer
    data object UseKey : CloudAnswer
    data object UseDevice : CloudAnswer
    data object UseApprovedDevice : CloudAnswer
    data object Scan : CloudAnswer
    data object EnterCode : CloudAnswer
    data object HaveNeither : CloudAnswer
    data object CheckNow : CloudAnswer
    data object StartAgain : CloudAnswer

    class Text(val text: String) : CloudAnswer {
        override fun toString(): String = "Text(<hidden>)"
    }
}

/**
 * @param isWorking A step is under way that nothing may interrupt.
 * @param isFirstSync This device has just been connected here, and its first sync is worth a word.
 */
@Immutable
data class CloudFlowState(
    val overlay: CloudOverlay? = null,
    val choice: CloudChoice? = null,
    val isWorking: Boolean = false,
    val failure: CloudFailureUi? = null,
    val isFirstSync: Boolean = false,
) {
    override fun toString(): String = "CloudFlowState(${overlay?.javaClass?.simpleName}, isWorking=$isWorking)"
}

/** Said once and not kept. */
sealed interface CloudNotice {
    data class Message(val text: UiText) : CloudNotice
    data object OpenSecuritySettings : CloudNotice
}

/** The answer to a [CloudChoice]; null changes nothing. */
typealias CloudLibraryChoice = UUID?
