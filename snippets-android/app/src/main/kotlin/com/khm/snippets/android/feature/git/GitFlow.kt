package com.khm.snippets.android.feature.git

import com.khm.snippets.android.R
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.GitLibrarySetup
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.sync.GitFlowStore
import com.khm.snippets.android.ui.model.StepState
import com.khm.snippets.core.git.GitHostGuide
import com.khm.snippets.core.git.GitInspection
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitRecoveryCode
import com.khm.snippets.core.git.GitRepositoryVisibility
import com.khm.snippets.core.git.GitSecureSnippetsStatus
import com.khm.snippets.core.git.GitSetupFailure
import com.khm.snippets.core.git.GitSetupForm
import com.khm.snippets.core.git.GitSetupStep
import com.khm.snippets.core.vault.VaultAuthenticationResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Runs the operations of the Git screen (screens-git.md §4 to §8): the order of the questions is
 * that of `GitSyncSettingsViewController.swift`.
 *
 * It lives as long as the process and not with the screen. Once an operation has written to the
 * repository it cannot be taken back, and the only copy of a recovery code may be on its way; the
 * activity can be recreated, sent to the background or closed meanwhile, and whoever comes back
 * finds the operation, its question or its code. If the process ends, [GitFlowStore] still knows
 * that there was a code.
 *
 * One operation at a time; everything here runs on the main thread.
 *
 * @param codes Shows a code over whatever is on screen.
 * @param isDeviceSecure Whether there is a screen lock, without which no vault key can be kept.
 */
class GitFlow(
    private val setup: GitLibrarySetup,
    private val sync: SyncController,
    private val switcher: ProviderSwitcher,
    private val codes: GitCodePresenter,
    private val store: GitFlowStore,
    private val overlays: Overlays,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val isDeviceSecure: () -> Boolean,
) {
    private val current = MutableStateFlow(GitFlowState())
    private var pending: CompletableDeferred<GitAnswer>? = null

    val state: StateFlow<GitFlowState> = current.asStateFlow()

    init {
        // Content from outside closes dialogs; a code that is being checked is work, not a dialog.
        scope.launch {
            overlays.dismissals.collect {
                if ((current.value.decision as? GitDecision.CodeEntry)?.isChecking != true) answer(GitAnswer.Dismiss)
            }
        }
        scope.launch {
            setup.step.collect { step ->
                // The library is on the way in: what is left is this device's part.
                if (step == GitSetupStep.SAVING || step == GitSetupStep.UPDATING_SECURE_SNIPPETS) {
                    val running = current.value.steps.lastOrNull { it.state == StepState.Running }?.step
                    if (running == GitStep.Create || running == GitStep.Connect) begin(GitStep.Open)
                }
            }
        }
        scope.launch {
            val unseen = isCodeOfConnectedLibraryUnseen()
            // Not if a code has been made since.
            current.update { if (it.isRunning) it else it.copy(isCodeUnseen = unseen) }
        }
    }

    /** Answers [GitFlowState.decision]. Without one, or after it was answered, nothing happens. */
    fun answer(answer: GitAnswer) {
        pending?.complete(answer)
    }

    /** The screen has opened: what an earlier operation said is not news any more. */
    fun onScreenOpened() {
        if (!current.value.isRunning) clearResult()
    }

    /** The status area starts empty: before an attempt, and when the form was changed. */
    fun clearResult() = current.update { it.copy(steps = emptyList(), outcome = null, problem = null) }

    fun onBranchTaken() = current.update { it.copy(changedBranch = null) }

    // region Operations

    /** `Connect` and `Update`. */
    fun connect(form: GitSetupForm) = run(GitOperation.Connect) { connectAndSync(form) }

    /** `Reconnect…`: the saved address, never a half-edited one. */
    fun reconnect() = run(GitOperation.Connect) { connectAndSync(setup.savedForm() ?: throw GitSetupFailure.NotConfigured()) }

    fun newRecoveryCode() = run(GitOperation.NewCode) {
        if (ask(GitDecision.NewCode(isActive())) != GitAnswer.Confirm) return@run
        begin(GitStep.NewCode)
        issue(connectedLibrary()) { setup.replaceRecoveryCode() }
        finishSteps()
    }

    fun replaceKeys() = run(GitOperation.ReplaceKeys) {
        if (ask(GitDecision.ReplaceKeys) != GitAnswer.Confirm) return@run
        begin(GitStep.ReplaceKeys)
        try {
            issue(connectedLibrary()) { setup.rotateKeys() }
        } catch (failure: GitSetupFailure) {
            // A round shows whether the repository took the new keys, and with that whether this
            // screen has to offer Reconnect.
            if (failure.undeliveredRecoveryCode != null) scope.launch { sync.syncNow() }
            throw failure
        }
        finishSteps()
        sync.connectionsChanged()
        finish(R.string.git_outcome_keys_replaced)
    }

    fun setUpSecureSnippets() = run(GitOperation.SecureSetup) {
        begin(GitStep.CheckLibrary)
        var code: String? = null
        var problem: UiText? = null
        while (true) {
            try {
                // With a code the vault is opened and none is made, so there is none to be missed.
                issue(if (code == null) connectedLibrary() else null) { setup.setUpSecureSnippets(code) }
                if (code != null) codeWasTyped(connectedLibrary())
                break
            } catch (failure: GitSetupFailure) {
                if (!failure.asksForVaultCode) throw failure
                if (code != null) problem = GitFailureText.message(failure)
            }
            code = when (val answer = askForCode(CodePurpose.Secure, problem)) {
                is GitAnswer.Code -> answer.text
                else -> {
                    closeCodeEntry()
                    finish(R.string.git_outcome_secure_locked)
                    return@run
                }
            }
            begin(GitStep.OpenSecure)
        }
        closeCodeEntry()
        finishSteps()
        finish(R.string.git_outcome_secure_ready)
        if (isActive()) scope.launch { sync.syncNow() }
    }

    /** Whether a code was seen is remembered of the library: its key stays here, and reconnecting asks for no code. */
    fun remove() = run(GitOperation.Remove) {
        val hasLibraryKey = try {
            setup.status()?.hasLibraryKey == true
        } catch (_: GitSetupFailure) {
            // Not known. Whoever keeps the code for nothing has lost nothing.
            false
        }
        if (ask(GitDecision.Remove(hasLibraryKey)) != GitAnswer.Confirm) return@run
        working { setup.disconnect() }
        forgetForm()
        sync.connectionsChanged()
        current.update { it.copy(connections = it.connections + 1, isCodeUnseen = false) }
        finish(R.string.git_outcome_removed)
    }

    // endregion

    // region Connecting

    private suspend fun connectAndSync(form: GitSetupForm) {
        if (!connect(form, attempt = 1)) return
        finishSteps()
        forgetForm()
        sync.connectionsChanged()
        val isUnseen = isCodeOfConnectedLibraryUnseen()
        current.update { it.copy(connections = it.connections + 1, isCodeUnseen = isUnseen) }
        val needsCode = try {
            setup.status()?.secureSnippets == GitSecureSnippetsStatus.NEEDS_RECOVERY_CODE
        } catch (_: GitSetupFailure) {
            false
        }
        finish(if (needsCode) R.string.git_outcome_connected_needs_code else R.string.git_outcome_connected)
        if (!isActive()) {
            setup.finish()
            switcher.request(SyncProviderKind.Git)
        }
    }

    /**
     * An SSH host that is not trusted yet stops the first attempt; once the user has confirmed its
     * key, the same steps run again. A branch with other files is swapped the same way.
     *
     * @return false when the user ended it; what there is to say has been said.
     */
    private suspend fun connect(form: GitSetupForm, attempt: Int): Boolean {
        current.update { it.copy(steps = emptyList()) }
        try {
            return connectOnce(form)
        } catch (failure: GitSetupFailure) {
            if (attempt >= MAXIMUM_ATTEMPTS) throw failure
            when {
                failure.isUntrustedSshHostKey -> {
                    if (!trustHostKey(form, failure)) {
                        finish(R.string.git_outcome_not_connected)
                        fail(failure)
                        return false
                    }
                    return connect(form, attempt + 1)
                }
                failure is GitSetupFailure.ForeignBranch && form.branch.trim() != GitHostGuide.SUGGESTED_BRANCH -> {
                    if (ask(GitDecision.ForeignBranch) != GitAnswer.Confirm) return finish(R.string.git_outcome_not_connected)
                    val elsewhere = form.copy(branch = GitHostGuide.SUGGESTED_BRANCH)
                    current.update { it.copy(changedBranch = elsewhere.branch) }
                    return connect(elsewhere, attempt + 1)
                }
                else -> throw failure
            }
        }
    }

    private suspend fun trustHostKey(form: GitSetupForm, failure: GitSetupFailure): Boolean {
        val presented = setup.presentedHostKey(form) ?: throw failure
        val host = when (failure) {
            is GitSetupFailure.SshHostKeyUnknown -> failure.host
            is GitSetupFailure.SshHostKeyChanged -> failure.host
            else -> null
        } ?: throw failure
        val decision = GitDecision.HostKey(
            kind = when {
                presented.replacesTrustedKey -> HostKeyKind.Changed
                presented.publishedBy != null -> HostKeyKind.Published
                else -> HostKeyKind.New
            },
            host = host.label,
            keyType = hostKeyTypeName(presented.openSshKey),
            fingerprint = presented.fingerprint,
            publisher = presented.publishedBy,
            previousFingerprint = if (presented.replacesTrustedKey) setup.trustedHostKeyFingerprint(form) else null,
            isListLost = setup.areHostKeysLost,
        )
        if (ask(decision) != GitAnswer.Confirm) return false
        // It trusts nothing when the host has shown another key meanwhile: the next attempt shows that one.
        working { setup.trustPresentedHostKey(form, presented.fingerprint) }
        return true
    }

    private suspend fun connectOnce(form: GitSetupForm): Boolean {
        begin(GitStep.CheckRepository)
        val found = working { setup.inspect(form) }
        finishSteps()
        return when (found) {
            GitInspection.Foreign -> throw GitSetupFailure.ForeignBranch()
            GitInspection.Empty -> create(form)
            is GitInspection.Library -> join(form, found)
        }
    }

    private suspend fun create(form: GitSetupForm): Boolean {
        while (true) {
            when (ask(GitDecision.ChooseMode)) {
                GitAnswer.Confirm -> {
                    createLibrary(form, GitLibraryMode.ENCRYPTED, confirmedPrivate = false)
                    return true
                }
                GitAnswer.Alternative -> Unit
                else -> return finish(R.string.git_outcome_nothing_created)
            }
            if (ask(GitDecision.ConfirmPlainText) != GitAnswer.Confirm) continue
            begin(GitStep.CheckPrivate)
            var confirmedPrivate = false
            val visibility = working { setup.repositoryVisibility(form) }
            finishSteps()
            when (visibility) {
                GitRepositoryVisibility.PRIVATE -> Unit
                GitRepositoryVisibility.PUBLIC -> {
                    explainPublicRepository()
                    continue
                }
                GitRepositoryVisibility.UNKNOWN -> {
                    if (ask(GitDecision.VisibilityUnknown) != GitAnswer.Confirm) return finish(R.string.git_outcome_nothing_created)
                    confirmedPrivate = true
                }
            }
            try {
                createLibrary(form, GitLibraryMode.PLAIN_TEXT, confirmedPrivate)
                return true
            } catch (_: GitSetupFailure.PublicRepository) {
                // It has become public since the check. Nothing was created.
                explainPublicRepository()
            }
        }
    }

    /** Back to the choice, whose first step is done. */
    private suspend fun explainPublicRepository() {
        ask(GitDecision.PublicRepository)
        current.update { it.copy(steps = listOf(GitStepState(GitStep.CheckRepository, StepState.Done))) }
    }

    private suspend fun createLibrary(form: GitSetupForm, mode: GitLibraryMode, confirmedPrivate: Boolean) {
        begin(GitStep.Create, then = GitStep.Open)
        issue(libraryId(form)) { setup.createLibrary(form, mode, confirmedPrivate) }
    }

    private suspend fun join(form: GitSetupForm, library: GitInspection.Library): Boolean {
        if (setup.needsPlainTextConsent(library.datasetId, library.mode, form) && ask(GitDecision.JoinPlainText) != GitAnswer.Confirm) {
            return finish(R.string.git_outcome_not_connected)
        }
        if (setup.replacesActiveLibrary(form, library.datasetId) && ask(GitDecision.ReplacedLibrary) != GitAnswer.Confirm) {
            return finish(R.string.git_outcome_not_connected)
        }
        if (library.keyAvailable) {
            begin(GitStep.Connect, then = GitStep.Open)
            try {
                working { setup.connect(form, library.datasetId, library.mode, null) }
                return true
            } catch (_: GitSetupFailure.RecoveryCodeRequired) {
                // The library key is here; moving secure snippets to the library's new key takes the code.
            }
        } else if (!library.recoveryAvailable) {
            throw GitSetupFailure.RecoveryUnavailable()
        }
        return joinWithCode(form, library)
    }

    private suspend fun joinWithCode(form: GitSetupForm, library: GitInspection.Library): Boolean {
        var problem: UiText? = null
        while (true) {
            val answer = askForCode(CodePurpose.Connect, problem)
            if (answer !is GitAnswer.Code) {
                closeCodeEntry()
                return finish(R.string.git_outcome_needs_code)
            }
            begin(GitStep.Connect, then = GitStep.Open)
            try {
                working { setup.connect(form, library.datasetId, library.mode, answer.text) }
                closeCodeEntry()
                codeWasTyped(libraryId(form))
                return true
            } catch (failure: GitSetupFailure) {
                if (!failure.asksForLibraryCode) throw failure
                problem = GitFailureText.message(failure)
            }
        }
    }

    // endregion

    // region Plumbing

    private fun run(operation: GitOperation, block: suspend () -> Unit) {
        if (current.value.isRunning) return
        current.update { GitFlowState(operation = operation, isCodeUnseen = it.isCodeUnseen, connections = it.connections) }
        scope.launch {
            try {
                block()
            } catch (failure: GitSetupFailure) {
                fail(failure)
            } finally {
                pending = null
                current.update { it.copy(operation = null, decision = null) }
            }
        }
    }

    private fun fail(failure: GitSetupFailure) {
        // A prompt the user dismissed is an answer, not a failure (D15).
        val dismissed = (failure as? GitSetupFailure.VaultAuthentication)?.result == VaultAuthenticationResult.CANCELLED
        val needsScreenLock = (failure is GitSetupFailure.KeyUnavailable || failure is GitSetupFailure.VaultKeyUnavailable) && !isDeviceSecure()
        current.update { state ->
            state.copy(
                steps = if (dismissed) emptyList() else state.steps.map { if (it.state == StepState.Running) it.copy(state = StepState.Failed) else it },
                outcome = when {
                    !dismissed -> state.outcome
                    state.steps.any { it.step == GitStep.Create } -> uiText(R.string.git_outcome_nothing_created)
                    state.operation == GitOperation.Connect -> uiText(R.string.git_outcome_not_connected)
                    else -> null
                },
                problem = if (dismissed) null else state.operation?.let { GitProblem(failure, it, needsScreenLock) },
            )
        }
    }

    /** Always false, for the callers that end the sequence with it. */
    private fun finish(outcome: Int): Boolean {
        current.update { state ->
            // A step the user left at a question has neither failed nor been done.
            state.copy(outcome = uiText(outcome), steps = state.steps.filter { it.state == StepState.Done })
        }
        return false
    }

    /** [step] runs now: what ran before it is done, and what is to come waits. */
    private fun begin(step: GitStep, then: GitStep? = null) = current.update { state ->
        val done = state.steps.filter { it.state != StepState.Pending && it.step != step && it.step != then }.map { it.copy(state = StepState.Done) }
        state.copy(steps = done + listOfNotNull(GitStepState(step, StepState.Running), then?.let { GitStepState(it, StepState.Pending) }))
    }

    private fun finishSteps() = current.update { state -> state.copy(steps = state.steps.map { it.copy(state = StepState.Done) }) }

    private suspend fun ask(decision: GitDecision): GitAnswer {
        val answer = CompletableDeferred<GitAnswer>()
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
    private suspend fun askForCode(purpose: CodePurpose, problem: UiText?): GitAnswer {
        val answer = CompletableDeferred<GitAnswer>()
        pending = answer
        val before = (current.value.decision as? GitDecision.CodeEntry)?.refusals ?: 0
        val refusals = if (problem == null) before else before + 1
        current.update { it.copy(decision = GitDecision.CodeEntry(purpose, problem, refusals = refusals)) }
        return answer.await().also {
            pending = null
            if (it is GitAnswer.Code) current.update { state -> state.copy(decision = GitDecision.CodeEntry(purpose, isChecking = true, refusals = refusals)) }
        }
    }

    private fun closeCodeEntry() = current.update { if (it.decision is GitDecision.CodeEntry) it.copy(decision = null) else it }

    private suspend fun <T> working(block: suspend () -> T): T = overlays.whileWorking(block)

    /** See [GitFlowStore.libraryId]. */
    private fun libraryId(form: GitSetupForm): String? = GitFlowStore.libraryId(form, setup.allowsLoopback)

    private suspend fun connectedLibrary(): String? = try {
        setup.savedForm()?.let(::libraryId)
    } catch (_: GitSetupFailure) {
        null
    }

    private suspend fun isCodeOfConnectedLibraryUnseen(): Boolean {
        val library = connectedLibrary() ?: return false
        return withContext(io) { store.isCodeUnseen(library) }
    }

    /** Only the newest code opens anything, so whoever typed it has it. */
    private suspend fun codeWasTyped(library: String?) {
        if (library != null) withContext(io) { store.setCodeUnseen(library, false) }
        current.update { it.copy(isCodeUnseen = false) }
    }

    /**
     * Runs an operation that may make a recovery code and shows the code before anything else,
     * also when the operation failed after the code had become the only way in.
     *
     * @param library Whose code it is, for the case that the process ends before it was seen. Null
     *   when no code is to be expected; one that comes nevertheless is shown.
     */
    private suspend fun issue(library: String?, operation: suspend () -> GitRecoveryCode?) = overlays.whileWorking {
        val wasUnseen = library != null && withContext(io) { store.isCodeUnseen(library).also { store.setCodeUnseen(library, true) } }
        var failure: GitSetupFailure? = null
        val code = try {
            operation()
        } catch (error: GitSetupFailure) {
            failure = error
            error.undeliveredRecoveryCode
        }
        if (code != null) {
            closeCodeEntry()
            codes.present(code, failure?.let(GitFailureText::message))
        }
        // An earlier code nobody saw is still a lost one, unless a new one has just replaced it.
        val isUnseen = wasUnseen && code == null
        if (library != null) {
            withContext(io) { store.setCodeUnseen(library, isUnseen) }
            current.update { it.copy(isCodeUnseen = isUnseen) }
        }
        failure?.let { throw it }
    }

    private suspend fun forgetForm() = withContext(io) { store.draft = null }

    private fun isActive(): Boolean = sync.status.value.isActive(SyncProviderKind.Git)

    // endregion

    private companion object {
        const val MAXIMUM_ATTEMPTS = 3

        val GitSetupFailure.asksForLibraryCode: Boolean
            get() = this is GitSetupFailure.InvalidRecoveryCode || this is GitSetupFailure.IncorrectRecoveryCode ||
                this is GitSetupFailure.RecoveryCodeRequired || this is GitSetupFailure.IncorrectVaultRecoveryCode

        val GitSetupFailure.asksForVaultCode: Boolean
            get() = this is GitSetupFailure.RecoveryCodeRequired || this is GitSetupFailure.InvalidRecoveryCode ||
                this is GitSetupFailure.IncorrectVaultRecoveryCode

        /** `ECDSA`, `RSA` or `ED25519`, as `ssh-keygen` names them. */
        fun hostKeyTypeName(openSshKey: String): String = when (val type = openSshKey.substringBefore(' ')) {
            "ssh-rsa" -> "RSA"
            "ssh-ed25519" -> "ED25519"
            else -> if (type.startsWith("ecdsa-")) "ECDSA" else type
        }
    }
}
