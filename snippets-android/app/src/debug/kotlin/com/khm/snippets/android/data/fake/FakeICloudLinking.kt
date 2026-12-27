package com.khm.snippets.android.data.fake

import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.data.ICloudLinkStep
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.Outcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** [ICloudLinking] without Apple. The page it names is never to be opened: tests put a browser of their own in between. */
class FakeICloudLinking(private val controls: FakeControls = FakeControls()) : ICloudLinking {
    private val current = MutableStateFlow<ICloudState>(ICloudState.NotLinked())

    var hasLibrary = true

    /** The code the "Apple device" shows. */
    var code = CODE

    /** What the next call of its kind fails with; consumed by it. */
    var nextSignInError: ICloudError? = null
    var nextFindError: ICloudError? = null
    var nextLinkError: ICloudError? = null
    var nextUnlinkError: ICloudError? = null

    /** Secure snippets on this device that have to move first. */
    var secureToMove = 0
    var libraryHasVault = true

    override val state: StateFlow<ICloudState> = current.asStateFlow()

    fun setState(state: ICloudState) {
        current.value = state
    }

    override suspend fun refresh() = Unit

    override suspend fun signInPage(): Outcome<String, ICloudError> {
        controls.pause()
        return take(nextSignInError) { nextSignInError = null } ?: Outcome.Success(PAGE)
    }

    override fun isSignIn(callbackAddress: String): Boolean = "ckWebAuthToken=" in callbackAddress

    override suspend fun finishSignIn(callbackAddress: String): Outcome<Unit, ICloudError> {
        controls.pause()
        if (callbackAddress != CALLBACK) return Outcome.Failure(ICloudError.SignInIncomplete)
        val linked = current.value as? ICloudState.Linked
        current.value = linked?.copy(needsSignIn = false) ?: ICloudState.NotLinked(isSignedIn = true)
        return Outcome.Success(Unit)
    }

    override suspend fun findLibrary(): Outcome<Unit, ICloudError> {
        controls.pause()
        take(nextFindError) { nextFindError = null }?.let { return it }
        return if (hasLibrary) Outcome.Success(Unit) else Outcome.Failure(ICloudError.LibraryMissing)
    }

    override suspend fun link(code: String, movesVault: Boolean, onStep: (ICloudLinkStep) -> Unit): Outcome<Unit, ICloudError> {
        for (step in ICloudLinkStep.entries) {
            onStep(step)
            controls.pause()
            when (step) {
                ICloudLinkStep.CheckingCode -> {
                    if (code.length != CODE.length) return Outcome.Failure(ICloudError.CodeInvalid)
                    if (code != this.code) return Outcome.Failure(ICloudError.CodeIncorrect)
                    take(nextLinkError) { nextLinkError = null }?.let { return it }
                }
                ICloudLinkStep.ReadingLibrary ->
                    if (secureToMove > 0 && !movesVault) return Outcome.Failure(ICloudError.VaultMoveRequired(secureToMove))
                ICloudLinkStep.SavingKeys -> Unit
            }
        }
        current.value = ICloudState.Linked(hasVault = libraryHasVault)
        return Outcome.Success(Unit)
    }

    override suspend fun unlink(): Outcome<Unit, ICloudError> {
        controls.pause()
        take(nextUnlinkError) { nextUnlinkError = null }?.let {
            current.value = ICloudState.NotLinked(needsReset = true)
            return it
        }
        current.value = ICloudState.NotLinked()
        return Outcome.Success(Unit)
    }

    private fun take(error: ICloudError?, clear: () -> Unit): Outcome<Nothing, ICloudError>? = error?.let {
        clear()
        Outcome.Failure(it)
    }

    companion object {
        /** With a right check symbol, as a scanned code must have one. */
        const val CODE = "7K2M-9QXD-4FTR-HV3N-P8WC-6YJA-B44"
        const val PAGE = "https://example.invalid/sign-in"
        const val CALLBACK = "cloudkit-icloud.com.khm.snippets://signed-in-dev?ckWebAuthToken=fake"
    }
}
