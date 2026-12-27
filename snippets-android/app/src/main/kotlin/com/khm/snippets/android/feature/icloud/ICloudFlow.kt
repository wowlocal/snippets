package com.khm.snippets.android.feature.icloud

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import com.khm.snippets.android.platform.QrScan
import com.khm.snippets.android.platform.QrScanner
import com.khm.snippets.android.ui.model.CodeFormat
import com.khm.snippets.android.ui.model.StepState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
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
    /**
     * ICLOUD-LINK-CODE.
     *
     * @param problem What was wrong with the code before.
     * @param refusals How many codes were refused. Typing takes the error away, and a code with a typo is refused before
     *   the next frame: without this the same problem again would look like no change.
     */
    @Immutable
    data class LinkCode(val problem: ICloudError? = null, val isChecking: Boolean = false, val refusals: Int = 0) : ICloudDecision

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

    /** `Scan QR Code`. */
    data object Scan : ICloudAnswer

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
) {
    val isBlocking: Boolean get() = isRunning && !isBrowserOpen
    override fun toString(): String = "ICloudFlowState(isRunning=$isRunning, steps=$steps)"
}

/**
 * Links this device with an iCloud library (screens-icloud.md §3 to §7). It lives as long as the
 * process: the sign-in happens in a browser, and the activity may be gone when it comes back.
 *
 * Apple's page returns an address and nothing that ties it to the attempt (`docs/spec/05-icloud.md`
 * §3.4). What ties it is the way it comes: from an Auth Tab this app has opened, as a result that no
 * other app can send or read. There is no other way in, so without a browser that has Auth Tabs there
 * is no sign-in. An address counts while a sign-in waits for one, for ten minutes, once.
 *
 * @param scanner Null in a build without one: the code is typed, or comes from the camera app.
 */
class ICloudFlow(
    private val linking: ICloudLinking,
    private val sync: SyncController,
    private val switcher: ProviderSwitcher,
    private val overlays: Overlays,
    private val clock: MonotonicClock,
    private val scanner: QrScanner?,
    private val scope: CoroutineScope,
) {
    private sealed interface Return {
        class Address(val address: String) : Return
        data object Nothing : Return
        data object NoBrowser : Return
    }

    private class ReadyCode(val symbols: String, val receivedAt: Long)

    /** What came of the code screen: an answer of the user, or the end of the scan the user had begun. */
    private sealed interface CodeEvent {
        class Answered(val answer: ICloudAnswer) : CodeEvent
        class Scanned(val scan: QrScan) : CodeEvent
    }

    private inner class Scanning(scanner: QrScanner) {
        private val startedAt = clock.nowMillis()
        val result: Deferred<QrScan> = scope.async { scanner.scan() }

        /** A second tap on the button, and not a user who came back from a scanner that says nothing any more. */
        val isFresh: Boolean get() = clock.nowMillis() - startedAt < DOUBLE_TAP_MILLIS
    }

    private val current = MutableStateFlow(ICloudFlowState())
    private var pending: CompletableDeferred<ICloudAnswer>? = null
    private var browser: CompletableDeferred<Return>? = null
    private var ready: ReadyCode? = null

    val state: StateFlow<ICloudFlowState> = current.asStateFlow()

    val canScan: Boolean get() = scanner != null

    /**
     * The symbols in the code field, typed or scanned. Here and not in the screen, which is made
     * again by a rotation or while the scanner is open; in memory only, and gone with the code screen.
     */
    var code: String by mutableStateOf("")
        private set

    init {
        scope.launch {
            overlays.dismissals.collect {
                if ((current.value.decision as? ICloudDecision.LinkCode)?.isChecking != true) answer(ICloudAnswer.Dismiss)
            }
        }
    }

    /** A tap that comes late does not answer the question that has come in the meantime. */
    fun answer(answer: ICloudAnswer) {
        val isAboutTheCode = current.value.decision is ICloudDecision.LinkCode
        val fits = when (answer) {
            ICloudAnswer.Dismiss -> true
            ICloudAnswer.Confirm -> !isAboutTheCode
            ICloudAnswer.SignInAgain, ICloudAnswer.Scan, is ICloudAnswer.Code -> isAboutTheCode
        }
        if (fits) pending?.complete(answer)
    }

    /** What the user typed or pasted. */
    fun onCodeChange(text: String) {
        code = CodeFormat.sanitize(text)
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
        // A round that still runs needs the key and the sign-in, also one of a sync that is shown as
        // off already: only this waits for its end.
        if (sync.status.value.provider?.kind == SyncProviderKind.ICloud && sync.setEnabled(false) is Outcome.Failure) {
            return fail(ICloudError.StillSyncing)
        }
        val result = overlays.whileWorking { linking.unlink() }
        sync.connectionsChanged()
        if (result is Outcome.Success) finish(R.string.icloud_outcome_unlinked) else fail(ICloudError.UnlinkFailed)
    }

    // endregion

    // region From outside

    /** The page of [ICloudFlowState.page] was opened. */
    fun onPageOpened() = current.update { it.copy(page = null) }

    /**
     * The Auth Tab returned with [address]. Only its result may be given here, never an intent.
     *
     * @return false when nobody waits for it or it holds no sign-in; the wait then goes on.
     */
    fun onCallback(address: String): Boolean {
        val waiting = browser ?: return false
        return linking.isSignIn(address) && waiting.complete(Return.Address(address))
    }

    /** The tab was closed without a sign-in. */
    fun onBrowserClosed() {
        browser?.complete(Return.Nothing)
    }

    /** No browser on this device has Auth Tabs. */
    fun onNoBrowser() {
        browser?.complete(Return.NoBrowser)
    }

    /**
     * A code from a link that another app opened: the camera app, which has read the QR code, or
     * anybody else. It fills the field, for ten minutes, and never submits itself. In the user's own account a stranger's code opens nothing.
     * It is not kept while the user is on Apple's page: nobody scans a code there.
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

    /** The offered code while it is good. */
    fun readyCode(): String? = ready?.takeIf { clock.nowMillis() - it.receivedAt < LIFETIME_MILLIS }?.symbols

    // endregion

    private suspend fun signInAndGoOn(anotherAccount: Boolean = false) {
        begin(ICloudStep.SignIn)
        val page = when (val result = overlays.whileWorking { linking.signInPage() }) {
            is Outcome.Failure -> return fail(result.error)
            is Outcome.Success -> result.value
        }
        val waiting = CompletableDeferred<Return>()
        browser = waiting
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
                is Outcome.Success -> Unit
            }
        }
        if (linking.state.value is ICloudState.Linked) {
            // The keys are still here; only the sign-in had ended.
            showFinishedSteps()
            sync.connectionsChanged()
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
        code = readyCode().orEmpty()
        var problem: ICloudError? = null
        while (true) {
            val answer = askForCode(problem)
            if (answer !is ICloudAnswer.Code) {
                closeCode()
                code = ""
                if (answer == ICloudAnswer.SignInAgain) return signInAndGoOn(anotherAccount = true)
                val wasLinked = linking.state.value is ICloudState.Linked
                return if (wasLinked) finishSteps() else finish(R.string.icloud_outcome_not_linked)
            }
            var error = link(answer.text, movesVault = false)
            if (error is ICloudError.VaultMoveRequired) {
                closeCode()
                if (ask(ICloudDecision.MoveVault(error.secureCount)) != ICloudAnswer.Confirm) {
                    code = ""
                    return finish(R.string.icloud_outcome_unchanged)
                }
                error = link(answer.text, movesVault = true)
            }
            if (error?.isAboutTheCode == true) {
                problem = error
                continue
            }
            closeCode()
            code = ""
            return when (error) {
                null -> linked()
                ICloudError.Cancelled -> finish(R.string.icloud_outcome_unchanged)
                else -> fail(error)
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
        showFinishedSteps()
        sync.connectionsChanged()
        if (!sync.status.value.isActive(SyncProviderKind.ICloud)) switcher.request(SyncProviderKind.ICloud)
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

    /**
     * The code screen stays while its code is checked, and comes back with what was wrong with it.
     *
     * It can be used while the scanner is open: whoever comes back from it another way than by a scan
     * finds everything as it was. A link code that was scanned is an answer without another tap, unlike
     * one that another app brought: the user asked for it here.
     */
    private suspend fun askForCode(problem: ICloudError?): ICloudAnswer {
        var shown = problem
        var scanning: Scanning? = null
        try {
            while (true) {
                val scan = when (val event = awaitCode(shown, scanning)) {
                    is CodeEvent.Scanned -> event.scan
                    is CodeEvent.Answered -> {
                        if (event.answer != ICloudAnswer.Scan) return event.answer.also { if (it is ICloudAnswer.Code) showChecking() }
                        shown = null
                        if (scanning?.isFresh != true) {
                            scanning?.result?.cancel()
                            scanning = scanner?.let(::Scanning)
                        }
                        continue
                    }
                }
                scanning = null
                shown = when (scan) {
                    is QrScan.Found -> {
                        val symbols = ICloudLinkAddress.codeIn(scan.text)
                        if (symbols != null) {
                            code = symbols
                            showChecking()
                            return ICloudAnswer.Code(CodeFormat.grouped(symbols))
                        }
                        ICloudError.ScannedSomethingElse
                    }
                    QrScan.Cancelled -> null
                    QrScan.Downloading -> ICloudError.ScannerDownloading
                    QrScan.Unavailable -> ICloudError.ScannerUnavailable
                }
            }
        } finally {
            scanning?.result?.cancel()
        }
    }

    private suspend fun awaitCode(problem: ICloudError?, scanning: Scanning?): CodeEvent {
        val answer = CompletableDeferred<ICloudAnswer>()
        pending = answer
        current.update { it.copy(decision = ICloudDecision.LinkCode(problem, refusals = if (problem == null) refusals else refusals + 1)) }
        try {
            return select {
                answer.onAwait { CodeEvent.Answered(it) }
                scanning?.result?.onAwait { CodeEvent.Scanned(it) }
            }
        } finally {
            pending = null
        }
    }

    private fun showChecking() = current.update { it.copy(decision = ICloudDecision.LinkCode(isChecking = true, refusals = refusals)) }

    private val refusals: Int get() = (current.value.decision as? ICloudDecision.LinkCode)?.refusals ?: 0

    private fun closeCode() = current.update { it.copy(decision = null) }

    // endregion

    private companion object {
        /** Of a sign-in that waits for its return, and of a code that waits for a sign-in (§3.4, §5). */
        const val LIFETIME_MILLIS = 10 * 60_000L
        const val FINISHED_STEPS_MILLIS = 4_000L
        const val DOUBLE_TAP_MILLIS = 2_000L

        val ICloudError.isAboutTheCode: Boolean
            get() = this == ICloudError.CodeInvalid || this == ICloudError.CodeIncorrect || this == ICloudError.CodeMissing ||
                this == ICloudError.CodeExpired || this == ICloudError.CodeTooNew || this == ICloudError.CodeOtherAccount
    }
}
