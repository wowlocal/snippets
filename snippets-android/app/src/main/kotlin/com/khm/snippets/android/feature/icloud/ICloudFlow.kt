package com.khm.snippets.android.feature.icloud

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.khm.snippets.android.R
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.data.ICloudLinkStep
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.ui.model.CodeFormat
import com.khm.snippets.android.ui.model.StepState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The steps of linking (screens-icloud.md §3), each with its running form. */
enum class ICloudStep(@param:StringRes val label: Int, @param:StringRes val running: Int) {
    SignIn(R.string.icloud_step_sign_in, R.string.icloud_step_sign_in_running),
    FindLibrary(R.string.icloud_step_find, R.string.icloud_step_find_running),
    CheckCode(R.string.icloud_step_code, R.string.icloud_step_code_running),
    ReadLibrary(R.string.icloud_step_read, R.string.icloud_step_read_running),
    SaveKeys(R.string.icloud_step_save, R.string.icloud_step_save_running),
}

@Immutable
data class ICloudStepState(val step: ICloudStep, val state: StepState)

@Immutable
sealed interface ICloudDecision {
    /** ICLOUD-LINK-CODE. @param problem What was wrong with the code before. */
    @Immutable
    data class LinkCode(val problem: ICloudError? = null, val isChecking: Boolean = false) : ICloudDecision

    /** ICLOUD-MOVE-VAULT. */
    @Immutable
    data class MoveVault(val secureCount: Int) : ICloudDecision

    /** ICLOUD-UNLINK. */
    data object Unlink : ICloudDecision
}

sealed interface ICloudAnswer {
    data object Confirm : ICloudAnswer
    data object Dismiss : ICloudAnswer

    /** `Use Another Apple Account` under a code that is not in this one. */
    data object SignInAgain : ICloudAnswer

    class Code(val text: String) : ICloudAnswer {
        override fun toString(): String = "Code(<hidden>)"
    }
}

/**
 * @param page Apple's page, to be opened now; null as soon as the screen has taken it.
 * @param isBrowserOpen The user is on Apple's page: nothing on the screen is blocked meanwhile.
 */
@Immutable
data class ICloudFlowState(
    val isRunning: Boolean = false,
    val steps: List<ICloudStepState> = emptyList(),
    val decision: ICloudDecision? = null,
    val outcome: UiText? = null,
    val problem: ICloudError? = null,
    val page: String? = null,
    val isBrowserOpen: Boolean = false,
    /** Apple is to ask for an account, not to go on with the one the browser remembers. */
    val asksForAccount: Boolean = false,
    /** A code scanned with the camera app fills the field. False when the sign-in may not be the user's own. */
    val takesScannedCode: Boolean = true,
) {
    val isBlocking: Boolean get() = isRunning && !isBrowserOpen
    override fun toString(): String = "ICloudFlowState(isRunning=$isRunning, steps=$steps)"
}

/**
 * Links this device with an iCloud library (screens-icloud.md §3 to §7). It lives as long as the
 * process: the sign-in happens in a browser, and the activity may be gone when it comes back.
 *
 * Apple's page returns an address and nothing that ties it to the attempt (`docs/spec/05-icloud.md`
 * §3.4). So an address counts only while a sign-in that was started here is waiting for one, for ten
 * minutes, once. An Auth Tab hands it to this app alone. Where the browser has none it comes as an
 * intent, which any app or page can send: then the user may be signed in to a stranger's account
 * without knowing, and the one thing that stands in the way is the link code. So after such a
 * sign-in no code from outside is taken; the user types the one the Apple device shows.
 */
class ICloudFlow(
    private val linking: ICloudLinking,
    private val sync: SyncController,
    private val switcher: ProviderSwitcher,
    private val overlays: Overlays,
    private val clock: MonotonicClock,
    private val scope: CoroutineScope,
) {
    private sealed interface Return {
        /** @param isFromTab The browser gave it to this app and to nobody else. */
        class Address(val address: String, val isFromTab: Boolean) : Return
        data object Nothing : Return
        data object NoBrowser : Return
    }

    private class ReadyCode(val symbols: String, val receivedAt: Long)

    private val current = MutableStateFlow(ICloudFlowState())
    private var pending: CompletableDeferred<ICloudAnswer>? = null
    private var browser: CompletableDeferred<Return>? = null
    private var ready: ReadyCode? = null

    /** The browser has no Auth Tab: the address can only come as an intent. */
    private var answersByIntent = false

    /** The stored sign-in is the one the user made on Apple's page. Not known of one from an earlier process. */
    private var isOwnSignIn = false

    val state: StateFlow<ICloudFlowState> = current.asStateFlow()

    init {
        scope.launch {
            overlays.dismissals.collect {
                if ((current.value.decision as? ICloudDecision.LinkCode)?.isChecking != true) answer(ICloudAnswer.Dismiss)
            }
        }
    }

    fun answer(answer: ICloudAnswer) {
        pending?.complete(answer)
    }

    /** What an earlier attempt said is not news any more; a stored sign-in goes on where it was. */
    fun onScreenOpened() {
        scope.launch {
            linking.refresh()
            val state = linking.state.value
            if (current.value.isRunning) return@launch
            current.update { ICloudFlowState(outcome = if (readyCode() != null) uiText(R.string.icloud_outcome_code_ready) else null) }
            when {
                state is ICloudState.NotLinked && state.isSignedIn -> resume()
                state is ICloudState.Linked && readyCode() != null -> relink()
            }
        }
    }

    // region Operations

    /** `Sign In with Apple…`, `Sign In Again…`; with [anotherAccount] `Use Another Apple Account`. */
    fun signIn(anotherAccount: Boolean = false) = run { signInAndGoOn(anotherAccount) }

    /** Signed in already: from the library on. */
    fun resume() = run { goOn() }

    /** `Link Again with a New Code…`. */
    fun relink() = run { enterCode() }

    fun unlink() = run { if (ask(ICloudDecision.Unlink) == ICloudAnswer.Confirm) unlinkNow() }

    /** `Try Again` after an unlink that failed: the user has agreed to it already. */
    fun unlinkAgain() = run { unlinkNow() }

    private suspend fun unlinkNow() {
        // A round that still runs needs the key and the sign-in.
        if (sync.status.value.isActive(SyncProviderKind.ICloud) && sync.setEnabled(false) is Outcome.Failure) {
            return fail(ICloudError.StillSyncing)
        }
        val result = overlays.whileWorking { linking.unlink() }
        sync.connectionsChanged()
        if (result is Outcome.Success) finish(R.string.icloud_outcome_unlinked) else fail(ICloudError.UnlinkFailed)
    }

    // endregion

    // region From outside

    /**
     * The page of [ICloudFlowState.page] was opened.
     *
     * @param answersByIntent The browser has no Auth Tab, so [onIntentCallback] is the only way back.
     */
    fun onPageOpened(answersByIntent: Boolean = false) {
        this.answersByIntent = answersByIntent
        current.update { it.copy(page = null) }
    }

    /** The Auth Tab returned with [address]. False when nobody waits for it or it holds no sign-in. */
    fun onCallback(address: String): Boolean = complete(address, isFromTab = true)

    /** An intent brought [address], from whomever. False when it does not count: then nothing happens. */
    fun onIntentCallback(address: String): Boolean = answersByIntent && complete(address, isFromTab = false)

    private fun complete(address: String, isFromTab: Boolean): Boolean {
        val waiting = browser ?: return false
        // The wait goes on: this may not have been Apple, and the real sign-in is still to come.
        return linking.isSignIn(address) && waiting.complete(Return.Address(address, isFromTab))
    }

    /**
     * The browser was closed. With a browser that has no Auth Tab the address comes as an intent
     * of its own, possibly after this, so it gets a moment to arrive.
     */
    fun onBrowserClosed() {
        val waiting = browser ?: return
        scope.launch {
            delay(CALLBACK_GRACE_MILLIS)
            waiting.complete(Return.Nothing)
        }
    }

    fun onNoBrowser() {
        browser?.complete(Return.NoBrowser)
    }

    /**
     * A code from the QR code, or from anybody who can open a link: it fills the field, for ten
     * minutes, and never submits itself. It is not kept while the user is on Apple's page, and
     * [readyCode] does not give it away for a sign-in that may be a stranger's: whoever sent that
     * could send the matching code as well.
     */
    fun offerCode(code: String) {
        ready = if (browser == null) ReadyCode(CodeFormat.sanitize(code), clock.nowMillis()) else null
        val now = current.value
        // A sign-in that is under way comes to the code by itself. An open code screen gives way first.
        if (now.isRunning && now.decision !is ICloudDecision.LinkCode) return
        scope.launch {
            current.first { !it.isRunning }
            onScreenOpened()
        }
    }

    /** The offered code while it is good. Asked when it is used: a code can come before the stored sign-in was read. */
    fun readyCode(): String? = ready?.takeIf { takesOfferedCode() && clock.nowMillis() - it.receivedAt < LIFETIME_MILLIS }?.symbols

    /** Of a linked device every sign-in is checked against the account it is linked with. */
    private fun takesOfferedCode(): Boolean = when (val state = linking.state.value) {
        is ICloudState.Linked -> true
        is ICloudState.NotLinked -> !state.isSignedIn || isOwnSignIn
    }

    // endregion

    private suspend fun signInAndGoOn(anotherAccount: Boolean = false) {
        begin(ICloudStep.SignIn)
        val page = when (val result = overlays.whileWorking { linking.signInPage() }) {
            is Outcome.Failure -> return fail(result.error)
            is Outcome.Success -> result.value
        }
        val waiting = CompletableDeferred<Return>()
        browser = waiting
        answersByIntent = false
        current.update { it.copy(page = page, isBrowserOpen = true, asksForAccount = anotherAccount) }
        val returned = try {
            withTimeoutOrNull(LIFETIME_MILLIS) { waiting.await() } ?: Return.Nothing
        } finally {
            browser = null
            current.update { it.copy(page = null, isBrowserOpen = false) }
        }
        when (returned) {
            Return.Nothing -> return fail(ICloudError.SignInIncomplete)
            Return.NoBrowser -> return fail(ICloudError.NoBrowser)
            is Return.Address -> when (val result = overlays.whileWorking { linking.finishSignIn(returned.address) }) {
                is Outcome.Failure -> return fail(result.error)
                is Outcome.Success -> {
                    isOwnSignIn = returned.isFromTab
                    if (!isOwnSignIn) ready = null
                }
            }
        }
        if (linking.state.value is ICloudState.Linked) {
            // The keys are still here; only the sign-in had ended.
            showFinishedSteps()
            sync.connectionsChanged()
            if (sync.status.value.isActive(SyncProviderKind.ICloud)) scope.launch { sync.syncNow() }
        } else {
            goOn()
        }
    }

    private suspend fun goOn() {
        begin(ICloudStep.FindLibrary)
        when (val result = overlays.whileWorking { linking.findLibrary() }) {
            is Outcome.Failure -> fail(result.error)
            is Outcome.Success -> {
                finishSteps()
                enterCode()
            }
        }
    }

    private suspend fun enterCode() {
        var problem: ICloudError? = null
        while (true) {
            val code = when (val answer = askForCode(problem)) {
                is ICloudAnswer.Code -> answer.text
                ICloudAnswer.SignInAgain -> {
                    closeCode()
                    return signInAndGoOn(anotherAccount = true)
                }
                else -> {
                    closeCode()
                    val wasLinked = linking.state.value is ICloudState.Linked
                    return if (wasLinked) finishSteps() else finish(R.string.icloud_outcome_not_linked)
                }
            }
            var error = link(code, movesVault = false)
            if (error is ICloudError.VaultMoveRequired) {
                closeCode()
                if (ask(ICloudDecision.MoveVault(error.secureCount)) != ICloudAnswer.Confirm) return finish(R.string.icloud_outcome_unchanged)
                error = link(code, movesVault = true)
            }
            when {
                error == null -> return linked()
                error.isAboutTheCode -> problem = error
                error == ICloudError.Cancelled -> {
                    closeCode()
                    return finish(R.string.icloud_outcome_unchanged)
                }
                else -> {
                    closeCode()
                    return fail(error)
                }
            }
        }
    }

    private suspend fun link(code: String, movesVault: Boolean): ICloudError? {
        val result = overlays.whileWorking {
            linking.link(code, movesVault) { step ->
                begin(
                    when (step) {
                        ICloudLinkStep.CheckingCode -> ICloudStep.CheckCode
                        ICloudLinkStep.ReadingLibrary -> ICloudStep.ReadLibrary
                        ICloudLinkStep.SavingKeys -> ICloudStep.SaveKeys
                    },
                )
            }
        }
        return (result as? Outcome.Failure)?.error
    }

    private suspend fun linked() {
        ready = null
        closeCode()
        showFinishedSteps()
        sync.connectionsChanged()
        if (sync.status.value.isActive(SyncProviderKind.ICloud)) {
            scope.launch { sync.syncNow() }
        } else {
            switcher.request(SyncProviderKind.ICloud)
        }
    }

    // region Plumbing

    private fun run(block: suspend () -> Unit) {
        if (current.value.isRunning) return
        current.value = ICloudFlowState(isRunning = true)
        scope.launch {
            try {
                block()
            } finally {
                pending = null
                current.update { it.copy(isRunning = false, decision = null) }
            }
        }
    }

    private fun begin(step: ICloudStep) = current.update { state ->
        val done = state.steps.filter { it.step < step }.map { it.copy(state = StepState.Done) }
        state.copy(steps = done + ICloudStepState(step, StepState.Running))
    }

    private fun finishSteps() = current.update { state -> state.copy(steps = state.steps.map { it.copy(state = StepState.Done) }) }

    /** The end of linking is worth a look, once: a moment after its last question the steps are gone. */
    private fun showFinishedSteps() {
        finishSteps()
        val finished = current.value.steps
        scope.launch {
            // The question whether to sync with iCloud lies over them.
            switcher.state.first { it == null }
            delay(FINISHED_STEPS_MILLIS)
            current.update { if (it.steps === finished) it.copy(steps = emptyList()) else it }
        }
    }

    private fun finish(@StringRes outcome: Int) = current.update { state ->
        state.copy(outcome = uiText(outcome), steps = state.steps.filter { it.state == StepState.Done })
    }

    private fun fail(error: ICloudError) = current.update { state ->
        // Coming back from the browser without a sign-in is no failure of anything (§4).
        val steps = if (error == ICloudError.SignInIncomplete) {
            emptyList()
        } else {
            state.steps.map { if (it.state == StepState.Running) it.copy(state = StepState.Failed) else it }
        }
        state.copy(problem = error, steps = steps)
    }

    private suspend fun ask(decision: ICloudDecision): ICloudAnswer {
        val answer = CompletableDeferred<ICloudAnswer>()
        pending = answer
        current.update { it.copy(decision = decision) }
        try {
            return answer.await()
        } finally {
            pending = null
            current.update { it.copy(decision = null) }
        }
    }

    /** The code screen stays while its code is checked, and comes back with what was wrong with it. */
    private suspend fun askForCode(problem: ICloudError?): ICloudAnswer {
        val answer = CompletableDeferred<ICloudAnswer>()
        pending = answer
        current.update { it.copy(decision = ICloudDecision.LinkCode(problem), takesScannedCode = takesOfferedCode()) }
        return answer.await().also {
            pending = null
            if (it is ICloudAnswer.Code) current.update { state -> state.copy(decision = ICloudDecision.LinkCode(isChecking = true)) }
        }
    }

    private fun closeCode() = current.update { it.copy(decision = null) }

    // endregion

    private companion object {
        /** Of a sign-in that waits for its return, and of a code that waits for a sign-in (§3.4, §5). */
        const val LIFETIME_MILLIS = 10 * 60_000L
        const val CALLBACK_GRACE_MILLIS = 1_000L
        const val FINISHED_STEPS_MILLIS = 4_000L

        val ICloudError.isAboutTheCode: Boolean
            get() = this == ICloudError.CodeInvalid || this == ICloudError.CodeIncorrect || this == ICloudError.CodeMissing ||
                this == ICloudError.CodeExpired || this == ICloudError.CodeTooNew || this == ICloudError.CodeOtherAccount
    }
}
