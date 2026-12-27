package com.khm.snippets.core.cloud

import java.util.UUID

/** What the app shows of the account. Holds no secret. */
data class CloudAccountState(
    val stage: CloudStage,
    /** To compare two devices by ([CloudDisplayIds]); `null` while nobody is signed in. */
    val accountId: String? = null,
    val library: CloudLibraryOption? = null,
    /** This device knows the account key and can show it. */
    val hasAccountKey: Boolean = false,
    /** It was made here, and the user has never said that it is saved. Only this device may know it. */
    val isAccountKeyUnsaved: Boolean = false,
    /** The server ended the sign-in. Everything stays as it is until the user signs in again. */
    val isSignInEnded: Boolean = false,
    /** A device the user of this one has scanned and not yet let in, or not completely. */
    val approval: CloudApproval? = null,
    val kit: CloudKitStatus = CloudKitStatus.NOT_SAVED,
    /** A kit was made that still has to be saved ([CloudAccount.revealKit]). Not one that another device has replaced since. */
    val hasUnsavedKit: Boolean = false,
    /**
     * Libraries this device has used before and whose key it may be the only one to have: the
     * answer to what it sent them never arrived. Using one of them again ([CloudAccount.changeLibrary],
     * or a sign-in to its account) finishes that.
     */
    val unfinishedLibraries: List<CloudUnfinishedLibrary> = emptyList(),
)

data class CloudUnfinishedLibrary(val id: UUID, val displayId: String)

enum class CloudStage {
    SIGNED_OUT,

    /** Signed in, but it is not known yet whether the library has a key. [CloudAccount.resumeSetup]. */
    SETUP_UNFINISHED,

    /** The library is encrypted and this device cannot open it. */
    KEY_REQUIRED,

    /** As [KEY_REQUIRED], and another device was asked ([CloudAccount.checkPairing]). */
    WAITING_FOR_APPROVAL,

    /** The library is open here. Sync can run. */
    READY,

    /** Signing out has begun and the server has not confirmed. [CloudAccount.signOut] goes on. */
    SIGN_OUT_UNFINISHED,

    /** The secret storage does not answer, or has not been asked yet. */
    UNAVAILABLE,

    /** The saved sign-in can never be read again. */
    UNREADABLE,
}

enum class CloudKitStatus {
    /** The user has not proven to have a kit. */
    NOT_SAVED,

    /** The kit before stopped working, and the user has not proven to have the new one. */
    REPLACEMENT_NOT_SAVED,

    /** It was saved, but whether the server still has its envelope was not asked since the app started. */
    UNCONFIRMED,
    VERIFIED,

    /** Another device has replaced it. */
    REPLACED,
}

enum class CloudLibraryRole { OWNER, WRITER, READER }

data class CloudLibraryOption(
    val id: UUID,
    /** As every other device of the library shows it. */
    val displayId: String,
    val role: CloudLibraryRole,
) {
    /** Sync needs to write. */
    val isSelectable: Boolean get() = role != CloudLibraryRole.READER
}

/**
 * Asks the user which library to use. Called when there is more than one, and before a device
 * leaves the library it has for another one.
 */
fun interface CloudLibraryChooser {
    /** @param current the library of this device, if it has one. @return an id of [options], or `null` to change nothing. */
    suspend fun choose(current: CloudLibraryOption?, options: List<CloudLibraryOption>): UUID?

    /**
     * Another library is chosen, and the key of the one in use goes with it, which may be the only
     * one. [loss] says why, as the refusal of [CloudAccountOperations.checkSignOut] does.
     *
     * @return whether the user was told so and wants to go on. Otherwise [loss] is thrown and nothing changes.
     */
    suspend fun acceptsLoss(loss: CloudAccountFailure): Boolean = false
}

/** What the user has to compare before the key is released to another device. */
data class CloudApproval(val kind: Kind, val confirmationCode: String) {
    enum class Kind {
        /** The other device is signed in and gets the library's key. */
        PAIRING,

        /** The other device is signed in to this account by it, and gets the key. */
        DEVICE_SIGN_IN,
    }

    override fun toString(): String = "CloudApproval($kind)"
}

/** What the other device has to scan. [payload] is the text of the QR code, which may also be copied. */
class CloudInvitation(val payload: String, val confirmationCode: String, val expiresAtEpochSeconds: Long) {
    override fun toString(): String = "CloudInvitation(redacted)"
}

/** The recovery kit to save. Whoever has it and the account can open the library. */
class CloudKit(val code: String, /** The text of the QR code. */ val payload: String) {
    override fun toString(): String = "CloudKit(redacted)"
}

/** A sign-in that succeeded. */
class CloudSignIn(
    /** The key of a new account, which the user has to save. It can also be shown later ([CloudAccount.revealAccountKey]). */
    val newAccountKey: CloudAccountKey?,
    /** Why the setup of the library stopped after the sign-in; [CloudAccount.resumeSetup] goes on. */
    val setupFailure: CloudAccountFailure?,
) {
    override fun toString(): String = "CloudSignIn(redacted)"
}
