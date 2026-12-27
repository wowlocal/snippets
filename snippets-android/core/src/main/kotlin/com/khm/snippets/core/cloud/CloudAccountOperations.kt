package com.khm.snippets.core.cloud

import kotlinx.coroutines.flow.StateFlow

/** What the user can do with a [CloudAccount], which says how each of these behaves when it fails. */
interface CloudAccountOperations {
    /** [CloudStage.UNAVAILABLE] until [refresh] or any operation has run. */
    val state: StateFlow<CloudAccountState>

    /** Reads what is saved, without the network. */
    suspend fun refresh()

    /** Ends abandoned sign-ins at the server, as every sign-in does before it begins. For the start of the app. */
    suspend fun cleanUp()

    /** Whether the server can be reached and lets a device be signed in by another one. Sends no credential. */
    suspend fun offersDeviceSignIn(): Boolean

    /**
     * Makes an account and its first library, and connects this device to it. The user has to save
     * [CloudSignIn.newAccountKey]: nobody can restore it.
     *
     * The new account has another library, so [CloudLibraryChooser.acceptsLoss] is asked as for
     * [changeLibrary], before the server is asked for an account.
     */
    suspend fun createAccount(chooser: CloudLibraryChooser): CloudSignIn

    /**
     * Signs in with the key as the user typed it. A device that has a library keeps it when the
     * account can write to it; otherwise [chooser] decides. Until then the old sign-in stays.
     *
     * @param resumesSetup only an account of the library whose setup is unfinished will do.
     */
    suspend fun signIn(typedKey: String, chooser: CloudLibraryChooser, resumesSetup: Boolean = false): CloudSignIn

    /**
     * Uses another library of the same account. The key of the one before goes, so while an owner
     * has no saved kit of it, [CloudLibraryChooser.acceptsLoss] decides, as it does for a sign-in
     * that leads to another library. A kit that another device has replaced, by the server's answer
     * at that moment, does not count.
     */
    suspend fun changeLibrary(chooser: CloudLibraryChooser)

    /** The request to show, or the one that is still good from before. */
    suspend fun beginDeviceSignIn(): CloudInvitation

    /**
     * Waits until another device has let this one in, and connects it. Goes on through a bad
     * connection until the request expires. Cancelling keeps the request; [cancelDeviceSignIn] ends it.
     */
    suspend fun awaitDeviceSignIn(chooser: CloudLibraryChooser): CloudSignIn

    suspend fun cancelDeviceSignIn()

    /** Goes on with a setup that was interrupted ([CloudStage.SETUP_UNFINISHED]). */
    suspend fun resumeSetup()

    /** Asks for the key. The same invitation as before while that is good. */
    suspend fun beginPairing(): CloudInvitation

    /**
     * Asks once whether the other device has answered, and takes the key if so.
     *
     * @return whether the library is open now.
     */
    suspend fun checkPairing(): Boolean

    suspend fun cancelPairing()

    /**
     * Reads what another device shows, a request for the key or for a sign-in. Nothing is given to
     * it before [approve], for which the user compares the code.
     */
    suspend fun prepareApproval(payload: String): CloudApproval

    /**
     * Asks the device owner and lets the other device in. [approval] is what the user has compared:
     * nothing else is approved.
     */
    suspend fun approve(approval: CloudApproval)

    suspend fun cancelApproval()

    /** Opens the library with a kit, as scanned from its QR code or as its long code. */
    suspend fun restore(kitText: String)

    /** Makes a new kit, after which the one before no longer works. Also goes on with one whose upload was cut short. */
    suspend fun replaceKit()

    /** The kit to save. Asks the device owner every time. */
    suspend fun revealKit(): CloudKit

    /** The user proves with its last eight characters to have saved the kit. It then has to open the envelope at the server. */
    suspend fun confirmKit(finalCharacters: String)

    /** Asks the server whether the saved kit still opens the library. */
    suspend fun refreshKitStatus()

    /** After asking the device owner. `null` on a device that was signed in by another one. */
    suspend fun revealAccountKey(): CloudAccountKey?

    /** The user says that the account key is saved ([CloudAccountState.isAccountKeyUnsaved]). */
    suspend fun confirmAccountKey()

    /** Whether [signOut] would be refused, before sync is turned off for it. Signs nobody out. */
    suspend fun checkSignOut()

    /**
     * Takes this device's sign-in and key away, in that order: only what the server has confirmed
     * is forgotten. Snippets and the library at the server stay.
     *
     * Sync has to be off already and to have come to rest, when it runs with this library.
     * Refused while the user could lose a library by it: when an owner has the key here and no saved
     * kit, when it cannot be confirmed that the saved one still works, and while the setup of a
     * library is unfinished whose only key may be here. When the server has said that the library is
     * not there for this account any more, no other attempt can end differently, and the refusal says
     * so ([CloudAccountFailure.isLibraryGone]). When the server refuses the account, the refusal
     * says that ([CloudAccountFailure.isAccountRefused]). An answer that is only missing is never
     * taken for either.
     *
     * @param acceptsLoss the user was told what may be lost and wants to go all the same. The way
     *   out for somebody who can no longer finish what is asked for.
     */
    suspend fun signOut(acceptsLoss: Boolean = false)

    /** Forgets a sign-in that can never be read again, and the key with it. What it was at the server ends by itself. */
    suspend fun resetUnreadable()
}
