package com.khm.snippets.android.feature.cloud

import com.khm.snippets.android.R
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.platform.QrScan
import com.khm.snippets.android.platform.QrScanner
import com.khm.snippets.core.cloud.CloudAccountFailure
import com.khm.snippets.core.cloud.CloudAccountOperations
import com.khm.snippets.core.cloud.CloudApproval
import com.khm.snippets.core.cloud.CloudInvitation
import com.khm.snippets.core.cloud.CloudKitStatus
import com.khm.snippets.core.cloud.CloudLibraryChooser
import com.khm.snippets.core.cloud.CloudLibraryOption
import com.khm.snippets.core.cloud.CloudProblem
import com.khm.snippets.core.cloud.CloudSignIn
import com.khm.snippets.core.cloud.CloudStage
import com.khm.snippets.core.vault.VaultAuthenticationResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.UUID

/**
 * Everything the user does with a Snippets Cloud account (screens-cloud.md), one thing at a time. It
 * lives as long as the process: another device is asked meanwhile, and a rotated screen must not
 * lose a key that has not been saved yet.
 *
 * What was begun is remembered by the account itself. After the end of the process the screen
 * starts from there, and nothing here is saved.
 *
 * @param scanner Null in a build without one: everything can be typed or pasted.
 * @param lastPrompt What the system prompt said last, for the sentence of a lockout.
 * @param epochSeconds The device's clock, for what runs out.
 */
class CloudFlow(
    private val account: CloudAccountOperations,
    private val sync: SyncController,
    private val switcher: ProviderSwitcher,
    private val scanner: QrScanner?,
    private val overlays: Overlays,
    private val scope: CoroutineScope,
    private val lastPrompt: () -> AuthResult?,
    val epochSeconds: () -> Long = { System.currentTimeMillis() / 1_000 },
) {
    private val current = MutableStateFlow(CloudFlowState())
    private val noticeChannel = EffectChannel<CloudNotice>()
    private var session: Job? = null
    private var opening: Job? = null
    private var kitCheck: Job? = null
    @Volatile private var pending: Question? = null
    @Volatile private var choosing: Choosing? = null

    private class Question(val overlay: CloudOverlay, val answer: CompletableDeferred<CloudAnswer> = CompletableDeferred())
    private class Choosing(val choice: CloudChoice, val answer: CompletableDeferred<UUID?> = CompletableDeferred())

    val canScan: Boolean get() = scanner != null
    val state: StateFlow<CloudFlowState> = current.asStateFlow()
    val notices: Flow<CloudNotice> = noticeChannel.flow

    init {
        scope.launch {
            overlays.dismissals.collect {
                choose(null)
                answer(CloudAnswer.Closed)
            }
        }
    }

    // What the user answers

    /** @param to What the user saw when answering. An answer to anything but the question that is asked now is dropped. */
    fun answer(answer: CloudAnswer, to: CloudOverlay? = null) {
        pending?.takeIf { to == null || to.isSameQuestionAs(it.overlay) }?.answer?.complete(answer)
    }

    fun choose(library: CloudLibraryChoice, to: CloudChoice? = null) {
        choosing?.takeIf { to == null || to == it.choice }?.answer?.complete(library)
    }

    // What the user starts

    /** What was said before is no news any more. An unfinished setup or approval is taken up again. */
    fun onScreenOpened() {
        if (session?.isActive == true || opening?.isActive == true) return
        current.update { it.copy(failure = null) }
        opening = scope.launch {
            try {
                account.refresh()
            } catch (_: CloudAccountFailure) {
                // Its state says so.
            }
            takeUp()
        }
    }

    private fun takeUp() {
        val state = account.state.value
        val approval = state.approval
        when {
            state.stage == CloudStage.SETUP_UNFINISHED && !state.isSignInEnded ->
                run { if (ask(CloudOverlay.Interrupted) == CloudAnswer.Confirm) resumeNow() }
            state.stage == CloudStage.UNAVAILABLE -> run { verifyNow() }
            approval != null -> run { confirm(approval) }
            // Quietly: the row of the kit says what is known, and any other wish comes first.
            state.stage == CloudStage.READY && (state.kit == CloudKitStatus.UNCONFIRMED || state.hasUnsavedKit) -> checkKitLater()
        }
    }

    /** After the screen was left: the first sync has been told about. */
    fun onScreenLeft() = current.update { it.copy(isFirstSync = it.isFirstSync && sync.status.value.state !is SyncState.Idle) }

    /** @param resumesSetup Only the account of the library whose setup is unfinished will do. */
    fun signIn(withKey: Boolean = false, resumesSetup: Boolean = false) =
        run { signInNow(if (withKey || resumesSetup) Step.Key else Step.Choose, resumesSetup) }

    fun resumeSetup() = run { resumeNow() }
    fun retryVerification() = run { verifyNow() }
    fun unlock() = run { unlockNow() }
    fun returnToApproval() = run { pair() }
    fun showKit() = run { showKitNow() }

    /** A new kit, also where none was saved on this device: another one may have the kit before. */
    fun replaceKit() = run {
        if (attempt { account.replaceKit() }) showKitNow()
    }

    fun useForSync() {
        current.update { it.copy(isFirstSync = true) }
        switcher.request(SyncProviderKind.SnippetsCloud)
    }

    fun scanInvitation() = run {
        when (val scan = scanner?.scan()) {
            null -> pasteNow()
            is QrScan.Found -> approve(scan.text)
            QrScan.Cancelled -> Unit
            QrScan.Downloading, QrScan.Unavailable -> if (ask(CloudOverlay.NoCamera(isForKit = false)) == CloudAnswer.Confirm) pasteNow()
        }
    }

    fun pasteInvitation() = run { pasteNow() }

    fun showAccountKey() = run {
        try {
            val key = if (account.state.value.hasAccountKey) working { account.revealAccountKey() } else null
            if (key == null) {
                ask(CloudOverlay.KeyElsewhere)
            } else if (ask(CloudOverlay.ShowKey(key, account.state.value.isAccountKeyUnsaved)) == CloudAnswer.Confirm) {
                keyIsSaved()
            }
        } catch (failure: CloudAccountFailure) {
            report(failure)
        }
    }

    private suspend fun keyIsSaved() {
        try {
            account.confirmAccountKey()
        } catch (_: CloudAccountFailure) {
            // The user is reminded once more.
        }
    }

    fun changeAccount() = run {
        if (ask(CloudOverlay.ChangeAccount(account.state.value.library?.displayId)) == CloudAnswer.Confirm) signInNow(Step.Choose)
    }

    fun changeLibrary() = run {
        val before = account.state.value.library
        var isOnlyOne = false
        val chooser = chooser { library, options ->
            isOnlyOne = library != null && options.all { it.id == library.id }
            if (isOnlyOne) null else askForLibrary(CloudChoice(library, options))
        }
        try {
            working { account.changeLibrary(chooser) }
            if (account.state.value.library != before || account.state.value.stage != CloudStage.READY) goOn()
        } catch (failure: CloudAccountFailure) {
            when {
                isOnlyOne -> ask(CloudOverlay.NoOtherLibrary)
                failure.problem != CloudProblem.CANCELLED -> report(failure)
            }
        }
    }

    fun disconnect() = run {
        if (ask(CloudOverlay.Disconnect) != CloudAnswer.Confirm) return@run
        close()
        // Asked before sync is turned off: a refusal then leaves everything as it was.
        val acceptsLoss = try {
            working { account.checkSignOut() }
            false
        } catch (failure: CloudAccountFailure) {
            if (!failure.canBeAccepted || ask(lossOf(failure)) != CloudAnswer.Confirm) return@run report(failure)
            close()
            true
        }
        // A round that still runs needs the key and the session, also one of a sync that is shown as off
        // already: only this waits for its end.
        val runsHere = sync.status.value.provider?.kind == SyncProviderKind.SnippetsCloud
        if (runsHere && working { sync.setEnabled(false) } is Outcome.Failure) {
            return@run current.update { it.copy(failure = CloudFailureUi(CloudFailureUi.Problem.StillSyncing)) }
        }
        attempt { account.signOut(acceptsLoss) }
    }

    private fun lossOf(failure: CloudAccountFailure, isSwitch: Boolean = false): CloudOverlay {
        val state = account.state.value
        // Those stay written down, unless this device forgets everything.
        val unfinished = if (isSwitch) emptyList() else state.unfinishedLibraries.map { it.displayId }
        // Of a library that is gone, or of an account that is refused, it is the setup of the one in use that cannot be finished.
        val isOther = failure.problem == CloudProblem.LIBRARY_UNFINISHED && !failure.isLibraryGone && !failure.isAccountRefused
        val library = if (isOther) unfinished.firstOrNull() else state.library?.displayId
        val hasKit = failure.problem != CloudProblem.KIT_NOT_SAVED || CloudText.hasKit(state)
        return CloudOverlay.DisconnectAnyway(
            failure.problem, library, failure.isLibraryGone, unfinished - setOfNotNull(library), hasKit, failure.isAccountRefused, isSwitch,
        )
    }

    /** Back to the library whose setup was cut short: using it finishes that. */
    fun finishLibrary() = run {
        val library = account.state.value.unfinishedLibraries.firstOrNull() ?: return@run
        var isHere = false
        val chooser = chooser { _, options -> options.firstOrNull { it.id == library.id }?.also { isHere = true }?.id }
        try {
            working { account.changeLibrary(chooser) }
            goOn()
        } catch (failure: CloudAccountFailure) {
            if (failure.problem == CloudProblem.CANCELLED && !isHere) {
                current.update { it.copy(failure = CloudFailureUi(CloudFailureUi.Problem.OtherAccount(library.displayId))) }
            } else {
                report(failure)
            }
        }
    }

    /** A sign-out that has begun, or else sign-ins that were given up. Sync is off for this account already. */
    fun retryCleanup() = run {
        attempt { if (account.state.value.stage == CloudStage.SIGN_OUT_UNFINISHED) account.signOut() else account.cleanUp() }
    }

    fun resetUnreadable() = run {
        if (ask(CloudOverlay.Reset) != CloudAnswer.Confirm) return@run
        close()
        try {
            working { account.resetUnreadable() }
        } catch (_: CloudAccountFailure) {
            ask(CloudOverlay.ResetFailed)
        }
    }

    // Signing in

    private enum class Step { Choose, Key, Device }

    private suspend fun signInNow(first: Step, resumesSetup: Boolean = false) = coroutineScope {
        // The way that needs no typing is offered as soon as the server has said that it knows it.
        val offers = async {
            try {
                account.offersDeviceSignIn()
            } catch (_: CloudAccountFailure) {
                false
            }.also { offered ->
                current.update { if (it.overlay is CloudOverlay.Choose) it.copy(overlay = it.overlay.copy(offersDevice = offered)) else it }
            }
        }
        var step: Step? = first
        while (step != null) {
            step = when (step) {
                Step.Choose -> chooseWay { offers.isCompleted && offers.await() }
                Step.Key -> enterKey(resumesSetup)
                Step.Device -> requestSignIn()
            }
        }
        offers.cancel()
    }

    /** @return the step to go on with, or null when this is over. */
    private suspend fun chooseWay(offersDevice: suspend () -> Boolean): Step? {
        var problem: CloudProblem? = null
        var refusals = 0
        while (true) {
            when (ask(CloudOverlay.Choose(offersDevice(), problem, refusals))) {
                CloudAnswer.UseKey -> return Step.Key
                CloudAnswer.UseDevice -> return Step.Device
                CloudAnswer.CreateAccount -> try {
                    connected(working { account.createAccount(chooser) })
                    return null
                } catch (failure: CloudAccountFailure) {
                    if (!failure.belongsToTheForm) return end(failure)
                    problem = failure.problem
                    refusals += 1
                }
                else -> return null
            }
        }
    }

    private suspend fun enterKey(resumesSetup: Boolean): Step? {
        var overlay = CloudOverlay.EnterKey()
        while (true) {
            when (val answer = ask(overlay)) {
                is CloudAnswer.Text -> try {
                    connected(working { account.signIn(answer.text, chooser, resumesSetup) })
                    return null
                } catch (failure: CloudAccountFailure) {
                    if (!failure.belongsToTheForm) return end(failure)
                    overlay = CloudOverlay.EnterKey(failure.problem, failure.retryAfterSeconds?.let { epochSeconds() + it }, overlay.refusals + 1)
                }
                CloudAnswer.Back -> return Step.Choose
                else -> return null
            }
        }
    }

    private suspend fun requestSignIn(): Step? {
        while (true) {
            show(CloudOverlay.SignInRequest())
            val end = try {
                val invitation = working { account.beginDeviceSignIn() }
                when (val first = first(CloudOverlay.SignInRequest(invitation)) { waitForSignIn() }) {
                    is First.Answer -> return stopSignInRequest(first.answer)
                    is First.Work -> {
                        (first.value as? CloudSignIn)?.let {
                            connected(it)
                            return null
                        }
                        throw first.value as CloudAccountFailure
                    }
                }
            } catch (failure: CloudAccountFailure) {
                when (failure.problem) {
                    CloudProblem.DEVICE_SIGN_IN_EXPIRED -> CloudRequestEnd.Expired
                    CloudProblem.DEVICE_SIGN_IN_REJECTED -> CloudRequestEnd.Rejected
                    CloudProblem.DEVICE_SIGN_IN_UNAVAILABLE -> CloudRequestEnd.Unsupported
                    CloudProblem.UNAVAILABLE, CloudProblem.RATE_LIMITED -> CloudRequestEnd.Failed
                    else -> return end(failure)
                }
            }
            when (ask(CloudOverlay.SignInRequest(end = end))) {
                CloudAnswer.StartAgain -> Unit
                CloudAnswer.UseKey -> return Step.Key
                CloudAnswer.Back -> return Step.Choose
                else -> return null
            }
        }
    }

    private suspend fun waitForSignIn(): Any = try {
        account.awaitDeviceSignIn(chooser)
    } catch (failure: CloudAccountFailure) {
        failure
    }

    /** Only `Back` gives the request up. One that content from outside has closed is shown again when asked for. */
    private suspend fun stopSignInRequest(answer: CloudAnswer): Step? {
        if (answer != CloudAnswer.Back) return null
        try {
            working { account.cancelDeviceSignIn() }
        } catch (_: CloudAccountFailure) {
            // It runs out by itself.
        }
        return Step.Choose
    }

    private suspend fun connected(signIn: CloudSignIn) {
        signIn.newAccountKey?.let { key ->
            // It can be shown again from the account screen, so nothing is lost when this is closed from outside.
            if (ask(CloudOverlay.SaveKey(key)) != CloudAnswer.Confirm) return
            keyIsSaved()
        }
        signIn.setupFailure?.let { return report(it) }
        goOn()
    }

    // Unlocking the library

    private suspend fun resumeNow() {
        close()
        if (attempt { account.resumeSetup() }) goOn()
    }

    private suspend fun verifyNow() {
        while (account.state.value.stage == CloudStage.UNAVAILABLE) {
            if (ask(CloudOverlay.Unverified) != CloudAnswer.Confirm) return
            try {
                working { account.refresh() }
            } catch (_: CloudAccountFailure) {
                // Asked again.
            }
        }
    }

    /** After every step that may have connected this device: to the next one that is missing. */
    private suspend fun goOn() {
        when (account.state.value.stage) {
            CloudStage.READY -> opened()
            CloudStage.KEY_REQUIRED, CloudStage.WAITING_FOR_APPROVAL -> unlockNow()
            CloudStage.SETUP_UNFINISHED -> report(CloudAccountFailure(CloudProblem.SETUP_INCOMPLETE))
            else -> Unit
        }
    }

    private suspend fun opened() {
        if (account.state.value.hasUnsavedKit && !showKitNow()) return
        close()
        if (account.state.value.stage == CloudStage.READY && !sync.status.value.isActive(SyncProviderKind.SnippetsCloud)) useForSync()
    }

    private suspend fun unlockNow() {
        while (true) {
            when (ask(CloudOverlay.Unlock)) {
                CloudAnswer.UseApprovedDevice -> return pair()
                CloudAnswer.EnterCode -> return enterKit()
                CloudAnswer.HaveNeither -> {
                    ask(CloudOverlay.Neither)
                    return
                }
                CloudAnswer.Scan -> {
                    close()
                    when (val scan = scanner?.scan()) {
                        null -> return enterKit()
                        is QrScan.Found -> return if (attempt { account.restore(scan.text) }) opened() else Unit
                        QrScan.Cancelled -> Unit
                        QrScan.Downloading, QrScan.Unavailable -> return if (ask(CloudOverlay.NoCamera(isForKit = true)) == CloudAnswer.Confirm) enterKit() else Unit
                    }
                }
                else -> return
            }
        }
    }

    private suspend fun enterKit() {
        var overlay = CloudOverlay.EnterKit()
        while (true) {
            val kit = when (val answer = ask(overlay)) {
                is CloudAnswer.Text -> answer.text
                CloudAnswer.Scan -> when (val scan = scanner?.scan()) {
                    is QrScan.Found -> scan.text
                    null, QrScan.Cancelled -> continue
                    QrScan.Downloading, QrScan.Unavailable -> {
                        ask(overlay.copy(hasNoCamera = true))
                        continue
                    }
                }
                else -> return
            }
            try {
                working { account.restore(kit) }
                return opened()
            } catch (failed: CloudAccountFailure) {
                if (failed.problem == CloudProblem.SIGN_IN_REQUIRED) return report(failed)
                overlay = CloudOverlay.EnterKit(failureOf(failed), refusals = overlay.refusals + 1)
            }
        }
    }

    // Asking another device for the key

    private sealed interface Wait {
        data object Opened : Wait
        data object Expired : Wait
        class Left(val answer: CloudAnswer) : Wait
        class Failed(val failure: CloudAccountFailure) : Wait
    }

    private suspend fun pair() {
        while (true) {
            show(CloudOverlay.Pairing())
            val invitation = try {
                working { account.beginPairing() }
            } catch (failure: CloudAccountFailure) {
                return report(failure)
            }
            val answer = when (val end = waitForKey(invitation)) {
                Wait.Opened -> return opened()
                is Wait.Failed -> return report(end.failure)
                is Wait.Left -> end.answer
                Wait.Expired -> ask(CloudOverlay.Pairing(isExpired = true))
            }
            when {
                // It came while the user gave up.
                account.state.value.stage == CloudStage.READY -> return opened()
                answer == CloudAnswer.StartAgain -> Unit
                else -> {
                    if (answer == CloudAnswer.Back) {
                        close()
                        attempt { account.cancelPairing() }
                    }
                    return
                }
            }
        }
    }

    private suspend fun waitForKey(invitation: CloudInvitation): Wait {
        var overlay = CloudOverlay.Pairing(invitation)
        var pause = POLL_SECONDS
        while (true) {
            if (epochSeconds() >= invitation.expiresAtEpochSeconds) return Wait.Expired
            val waited = first(overlay) { delay(pause * 1_000) }
            val byHand = when ((waited as? First.Answer)?.answer) {
                null -> false
                CloudAnswer.CheckNow -> true
                else -> return Wait.Left((waited as First.Answer).answer)
            }
            // Also while the other side is asked, the user can still give up.
            val answered = first(overlay.copy(isChecking = byHand)) {
                try {
                    account.checkPairing()
                } catch (failure: CloudAccountFailure) {
                    failure
                }
            }
            when (val result = if (answered is First.Work) answered.value else (answered as First.Answer).answer) {
                true -> return Wait.Opened
                false -> {
                    pause = POLL_SECONDS
                    overlay = overlay.copy(hasPollError = false)
                }
                CloudAnswer.CheckNow -> Unit
                is CloudAnswer -> return Wait.Left(result)
                is CloudAccountFailure -> when (result.problem) {
                    CloudProblem.PAIRING_EXPIRED, CloudProblem.PAIRING_MISSING -> return Wait.Expired
                    CloudProblem.UNAVAILABLE, CloudProblem.INVALID_ANSWER, CloudProblem.RATE_LIMITED -> {
                        pause = maxOf(result.retryAfterSeconds?.toLong() ?: 0, minOf(pause * 2, LONGEST_POLL_SECONDS))
                        overlay = overlay.copy(hasPollError = result.problem != CloudProblem.RATE_LIMITED)
                    }
                    else -> return Wait.Failed(result)
                }
            }
        }
    }

    // Letting another device in

    private suspend fun pasteNow() {
        (ask(CloudOverlay.Paste) as? CloudAnswer.Text)?.let { approve(it.text) }
    }

    private suspend fun approve(payload: String) {
        val approval = try {
            working { account.prepareApproval(payload) }
        } catch (failure: CloudAccountFailure) {
            return report(failure, CloudFailureUi.Origin.Approval)
        }
        confirm(approval)
    }

    private suspend fun confirm(approval: CloudApproval) {
        if (ask(CloudOverlay.Approve(approval)) != CloudAnswer.Confirm) {
            close()
            return forgetApproval()
        }
        close()
        try {
            working { account.approve(approval) }
            notice(if (approval.kind == CloudApproval.Kind.PAIRING) R.string.cloud_approved else R.string.cloud_approved_sign_in)
        } catch (failure: CloudAccountFailure) {
            // Nothing was given away, and nothing waits to be. After a broken connection it does: some of it may have arrived.
            if (failure.problem == CloudProblem.OWNER_NOT_CONFIRMED) forgetApproval()
            report(failure, CloudFailureUi.Origin.Approval)
        }
    }

    private suspend fun forgetApproval() {
        try {
            account.cancelApproval()
        } catch (_: CloudAccountFailure) {
            // It is asked about again when the screen opens.
        }
    }

    // The recovery kit

    /** @return false when it was closed from outside. */
    private suspend fun showKitNow(): Boolean {
        val kit = try {
            try {
                working { account.revealKit() }
            } catch (failure: CloudAccountFailure) {
                if (failure.problem != CloudProblem.KIT_UNCONFIRMED) throw failure
                // The answer to its upload was lost. Sending it again finds out.
                working {
                    account.replaceKit()
                    account.revealKit()
                }
            }
        } catch (failure: CloudAccountFailure) {
            report(failure)
            return true
        }
        var overlay: CloudOverlay = CloudOverlay.ShowKit(kit)
        while (true) {
            val answer = ask(overlay)
            overlay = when {
                answer == CloudAnswer.Closed -> return false
                // `Save Later` on either step: the kit is still here, and what comes next does not wait for it.
                answer == CloudAnswer.Dismiss -> return true
                overlay is CloudOverlay.ShowKit -> if (answer == CloudAnswer.Confirm) CloudOverlay.CheckKit() else return true
                answer is CloudAnswer.Text -> try {
                    working { account.confirmKit(answer.text) }
                    return true
                } catch (failure: CloudAccountFailure) {
                    if (failure.problem != CloudProblem.KIT_CHECK_MISMATCH) {
                        report(failure)
                        return true
                    }
                    CloudOverlay.CheckKit(((overlay as? CloudOverlay.CheckKit)?.mismatches ?: 0) + 1)
                }
                else -> CloudOverlay.ShowKit(kit)
            }
        }
    }

    private fun checkKitLater() {
        kitCheck = scope.launch {
            try {
                account.refreshKitStatus()
            } catch (_: CloudAccountFailure) {
                // It stays unconfirmed, and its row says so.
            }
        }
    }

    // Plumbing

    private val chooser = chooser { library, options -> askForLibrary(CloudChoice(library, options)) }

    /** However the user gets to another library, what is lost by it is asked in one way. */
    private fun chooser(choose: suspend (CloudLibraryOption?, List<CloudLibraryOption>) -> UUID?) = object : CloudLibraryChooser {
        override suspend fun choose(current: CloudLibraryOption?, options: List<CloudLibraryOption>) = choose(current, options)
        override suspend fun acceptsLoss(loss: CloudAccountFailure) = askMeanwhile(lossOf(loss, isSwitch = true)) == CloudAnswer.Confirm
    }

    /** Asks while something else is shown and perhaps answered, which goes on afterwards. */
    private suspend fun askMeanwhile(overlay: CloudOverlay): CloudAnswer {
        val before = pending
        val shown = current.value
        current.update { it.copy(isWorking = false) }
        try {
            return ask(overlay)
        } finally {
            pending = before
            current.update { it.copy(overlay = shown.overlay, isWorking = shown.isWorking) }
        }
    }

    private suspend fun askForLibrary(choice: CloudChoice): UUID? {
        val question = Choosing(choice)
        choosing = question
        current.update { it.copy(choice = choice) }
        try {
            return question.answer.await()
        } finally {
            choosing = null
            current.update { it.copy(choice = null) }
        }
    }

    private fun run(block: suspend () -> Unit) {
        if (session?.isActive == true) return
        // What the user wants does not wait for what the screen asks by itself.
        opening?.cancel()
        session = scope.launch {
            kitCheck?.cancel()
            current.update { it.copy(failure = null) }
            try {
                block()
            } finally {
                pending = null
                current.update { it.copy(overlay = null, isWorking = false) }
            }
        }
    }

    private fun show(overlay: CloudOverlay?) = current.update { it.copy(overlay = overlay) }
    private fun close() = show(null)

    /** The overlay stays until the next one or [close]: what was entered in it is still there after a refusal. */
    private suspend fun ask(overlay: CloudOverlay): CloudAnswer {
        val question = Question(overlay)
        pending = question
        show(overlay)
        try {
            return question.answer.await()
        } finally {
            pending = null
        }
    }

    private sealed interface First<out T> {
        class Answer(val answer: CloudAnswer) : First<Nothing>
        class Work<T>(val value: T) : First<T>
    }

    /** Whichever comes first, an answer to [overlay] or the end of [work], which is then given up. */
    private suspend fun <T> first(overlay: CloudOverlay, work: suspend () -> T): First<T> = coroutineScope {
        val question = Question(overlay)
        pending = question
        show(overlay)
        val running = async { work() }
        try {
            select {
                running.onAwait { First.Work(it) }
                question.answer.onAwait { First.Answer(it) }
            }
        } finally {
            pending = null
            running.cancel()
        }
    }

    private suspend fun <T> working(block: suspend () -> T): T {
        current.update { it.copy(isWorking = true) }
        try {
            return overlays.whileWorking(block)
        } finally {
            current.update { it.copy(isWorking = false) }
        }
    }

    /** @return whether it succeeded; what went wrong was said. */
    private suspend fun attempt(block: suspend () -> Unit): Boolean = try {
        working(block)
        true
    } catch (failure: CloudAccountFailure) {
        report(failure)
        false
    }

    private suspend fun end(failure: CloudAccountFailure): Step? {
        report(failure)
        return null
    }

    private suspend fun report(failure: CloudAccountFailure, origin: CloudFailureUi.Origin = CloudFailureUi.Origin.Other) {
        close()
        if (failure.problem != CloudProblem.OWNER_NOT_CONFIRMED) {
            return current.update { it.copy(failure = failureOf(failure, origin)) }
        }
        if (failure.authentication == VaultAuthenticationResult.CANCELLED) return
        when (val prompt = lastPrompt()) {
            AuthResult.NoScreenLock ->
                if (ask(CloudOverlay.ScreenLockRequired) == CloudAnswer.Confirm) noticeChannel.send(CloudNotice.OpenSecuritySettings)
            is AuthResult.Blocked -> noticeChannel.send(CloudNotice.Message(UiText.Raw(prompt.systemMessage)))
            else -> notice(R.string.error_auth_not_approved)
        }
    }

    private fun failureOf(failure: CloudAccountFailure, origin: CloudFailureUi.Origin = CloudFailureUi.Origin.Other): CloudFailureUi {
        val lasting = when {
            failure.isLibraryGone -> account.state.value.library?.displayId?.let { CloudFailureUi.Problem.LibraryGone(it) }
            failure.isAccountRefused -> CloudFailureUi.Problem.AccountRefused
            else -> null
        }
        return CloudFailureUi(lasting ?: CloudFailureUi.Problem.Account(failure.problem), origin, failure.retryAfterSeconds)
    }

    private fun notice(text: Int) = noticeChannel.send(CloudNotice.Message(uiText(text)))

    private companion object {
        /** The user may leave all the same, after being told what that means. */
        val LOSSES = setOf(CloudProblem.KIT_NOT_SAVED, CloudProblem.KIT_CHANGED, CloudProblem.LIBRARY_UNFINISHED, CloudProblem.SIGN_IN_REQUIRED)

        val CloudAccountFailure.canBeAccepted: Boolean get() = isAccountRefused || problem in LOSSES

        const val POLL_SECONDS = 2L
        const val LONGEST_POLL_SECONDS = 30L

        /** Said under the field: the user corrects the key or tries again right there. */
        val CloudAccountFailure.belongsToTheForm: Boolean
            get() = when (problem) {
                CloudProblem.ACCOUNT_KEY_MALFORMED, CloudProblem.ACCOUNT_KEY_NOT_ACCEPTED, CloudProblem.RATE_LIMITED,
                CloudProblem.UNAVAILABLE, CloudProblem.INVALID_ANSWER, CloudProblem.REFUSED,
                -> true
                else -> false
            }
    }
}
