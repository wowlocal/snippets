package com.khm.snippets.android.feature.git

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.R
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.FakeGitLibrarySetup
import com.khm.snippets.android.data.fake.FakeGitLibrarySetup.Branch
import com.khm.snippets.android.data.fake.GitCall
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.SwitchState
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.sync.GitFlowStore
import com.khm.snippets.android.platform.sync.GitFormDraft
import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.SourceStrings
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.android.ui.model.StepState
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitRecoveryCode
import com.khm.snippets.core.git.GitRepositoryVisibility
import com.khm.snippets.core.git.GitSecureSnippetsStatus
import com.khm.snippets.core.git.GitSetupFailure
import com.khm.snippets.core.git.GitSshPresentedHostKey
import com.khm.snippets.core.vault.VaultAuthenticationResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The connect sequence and the management of a library, as the Git screen drives them. */
class GitFlowTest {
    @get:Rule val main = MainDispatcherRule()

    @get:Rule val folder = TemporaryFolder()

    private inner class Harness(val scope: TestScope, val store: GitFlowStore = GitFlowStore(java.io.File(folder.root, "setup.json"))) {
        val clock = scope.testScheduler.monotonicClock()

        /** The process: `advanceUntilIdle` does not wait for what only `backgroundScope` does. */
        val app = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scope.testScheduler))
        val fakes = FakeBackends(app, clock)
        val git = fakes.git
        val overlays = Overlays()
        val clipboard = FakeClipboard()
        val switcher = ProviderSwitcher(fakes.sync, fakes.library, overlays, app)
        val codes = GitCodePresenter()
        private val io = StandardTestDispatcher(scope.testScheduler)
        var isDeviceSecure = true
        val flow = GitFlow(git, fakes.sync, switcher, codes, store, overlays, app, io) { isDeviceSecure }
        val effects = mutableListOf<GitEffect>()

        fun viewModel(saved: SavedStateHandle = SavedStateHandle()): GitViewModel {
            val viewModel = GitViewModel(
                saved, git, flow, fakes.sync, switcher, fakes.offer, store,
                ClipboardService(clipboard, clock, app, RecordingScheduler()), FakeTimeFormatter(), io, app,
            )
            app.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.effects.collect { effects += it } }
            settle()
            return viewModel
        }

        fun settle() = scope.advanceUntilIdle()

        fun answer(answer: GitAnswer) {
            flow.answer(answer)
            settle()
        }

        val decision get() = flow.state.value.decision
        val shownCode get() = codes.request.value?.code?.text
        fun outcome() = flow.state.value.outcome?.let(SourceStrings::resolve)
        fun steps() = flow.state.value.steps.map { it.step to it.state }

        /** Connected to a library Git syncs with. */
        fun connected(): GitViewModel {
            git.branches["main"] = Branch.Library(keyHere = true)
            val viewModel = viewModel()
            viewModel.type()
            viewModel.onConnect()
            settle()
            switcher.confirm()
            settle()
            assertTrue(fakes.sync.status.value.isActive(SyncProviderKind.Git))
            return viewModel
        }
    }

    private fun GitViewModel.type(address: String = "https://github.com/me/library", token: String = "fictional-token") {
        onFieldChange(GitField.Repository, address)
        if (token.isNotEmpty()) onFieldChange(GitField.Token, token)
    }

    // region Creating

    @Test
    fun creatingShowsTheCodeOnceAndOffersTheSwitch() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        assertNull(viewModel.uiState.value.connected)
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        assertEquals(GitDecision.ChooseMode, h.decision)
        assertEquals(listOf(GitStep.CheckRepository to StepState.Done), h.steps())
        h.answer(GitAnswer.Confirm)
        assertEquals(FakeGitLibrarySetup.CODE, h.shownCode)
        assertNull(h.codes.request.value!!.warning)
        assertTrue("a killed process knows that there was a code", h.store.isCodeUnseen)
        assertTrue(h.flow.state.value.isRunning)
        h.codes.request.value!!.acknowledge()
        h.settle()
        assertNull(h.shownCode)
        assertFalse(h.store.isCodeUnseen)
        assertEquals("Connected.", h.outcome())
        assertEquals(listOf(GitStep.CheckRepository, GitStep.Create, GitStep.Open).map { it to StepState.Done }, h.steps())
        assertEquals("the outcome says it instead", emptyList<GitStepState>(), h.flow.state.value.visibleSteps)
        val summary = viewModel.uiState.value.connected!!
        assertEquals("github.com/me/library · main", SourceStrings.resolve(summary.title))
        assertEquals("Encrypted · HTTPS", SourceStrings.resolve(summary.mode))
        assertEquals("Not syncing with it yet: tap Switch and Sync.", SourceStrings.resolve(summary.status))
        assertEquals("", viewModel.token)
        assertNull(h.store.draft)
        // Declining leaves the library connected.
        assertTrue(h.switcher.state.value is SwitchState.Confirm)
        h.switcher.dismiss()
        assertFalse(viewModel.uiState.value.rows!!.isActive)
    }

    /** The library's vault needs a key the Keystore only keeps behind a screen lock. */
    @Test
    fun withoutAScreenLockTheCardAsksForOne() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.isDeviceSecure = false
        h.git.fail(GitCall.Create, GitSetupFailure.KeyUnavailable())
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        h.answer(GitAnswer.Confirm)
        val card = viewModel.uiState.value.card!!
        assertEquals("Set a Screen Lock First", SourceStrings.resolve(card.title))
        assertEquals(listOf(GitCardAction.OpenSecuritySettings, GitCardAction.TryAgain), card.actions)
        viewModel.onCardAction(GitCardAction.OpenSecuritySettings)
        h.settle()
        assertTrue(GitEffect.OpenSecuritySettings in h.effects)

        h.isDeviceSecure = true
        viewModel.onCardAction(GitCardAction.TryAgain)
        h.settle()
        h.answer(GitAnswer.Confirm)
        assertEquals(FakeGitLibrarySetup.CODE, h.shownCode)
        h.codes.request.value!!.acknowledge()
        h.settle()

        // With a screen lock a missing key is what it says.
        h.git.fail(GitCall.NewCode, GitSetupFailure.KeyUnavailable())
        viewModel.onNewRecoveryCode()
        h.settle()
        h.answer(GitAnswer.Confirm)
        assertEquals("Library Key Missing", SourceStrings.resolve(viewModel.uiState.value.card!!.title))
    }

    /** The activity, and with it the ViewModel, may be gone at any moment; the flow goes on without it. */
    @Test
    fun theCodeIsShownAlsoWhenNobodyIsLeftOnTheScreen() = runTest {
        val h = Harness(this)
        val saved = SavedStateHandle()
        val store = androidx.lifecycle.ViewModelStore()
        val viewModel = h.viewModel(saved)
        store.put("git", viewModel)
        val gate = CompletableDeferred<Unit>()
        h.git.before = { if (it == GitCall.Create) gate.await() }
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        h.answer(GitAnswer.Confirm)
        assertEquals(listOf(GitCall.Inspect, GitCall.Create), h.git.calls)
        store.clear()
        // Nothing from outside gets in between either.
        val waiting = h.app.launch { h.overlays.awaitIdle() }
        gate.complete(Unit)
        h.settle()
        assertEquals(FakeGitLibrarySetup.CODE, h.shownCode)
        assertTrue(waiting.isActive)
        val again = h.viewModel(saved)
        assertTrue(again.uiState.value.flow.isRunning)
        h.codes.request.value!!.acknowledge()
        h.settle()
        assertEquals("Connected.", h.outcome())
        assertNotNull(again.uiState.value.connected)
        assertTrue(waiting.isCompleted)
    }

    @Test
    fun anUncertainCreationShowsItsCodeBeforeItsProblem() = runTest {
        for (failure in listOf(GitSetupFailure.CreationUncertain(GitRecoveryCode("ABCD")), GitSetupFailure.CreatedButNotSaved(GitRecoveryCode("ABCD")))) {
            val h = Harness(this)
            h.git.fail(GitCall.Create, failure)
            val viewModel = h.viewModel()
            viewModel.type()
            viewModel.onConnect()
            h.settle()
            h.answer(GitAnswer.Confirm)
            assertEquals("ABCD", h.shownCode)
            assertEquals(GitFailureText.message(failure), h.codes.request.value!!.warning)
            assertNull(viewModel.uiState.value.card)
            h.codes.request.value!!.acknowledge()
            h.settle()
            assertEquals(failure.code, viewModel.uiState.value.card!!.code)
            assertEquals(StepState.Failed, h.steps().last { it.second != StepState.Pending }.second)
            assertEquals("what failed stays", h.flow.state.value.steps, h.flow.state.value.visibleSteps)
        }
    }

    @Test
    fun aCodeLostWithTheProcessIsReportedOnceTheLibraryIsConnected() = runTest {
        val first = Harness(this)
        val viewModel = first.viewModel()
        viewModel.type()
        viewModel.onConnect()
        first.settle()
        first.answer(GitAnswer.Confirm)
        assertNotNull(first.shownCode)
        // The process ends here. The next one has the same files and nothing else.
        val next = Harness(this)
        next.git.saved = first.git.saved
        val after = next.viewModel()
        assertNull(next.shownCode)
        val card = after.uiState.value.card!!
        assertEquals("Recovery Code Not Shown", SourceStrings.resolve(card.title))
        after.onCardAction(card.actions.single())
        next.settle()
        assertEquals(GitDecision.NewCode(isActive = false), next.decision)
        next.answer(GitAnswer.Confirm)
        next.codes.request.value!!.acknowledge()
        next.settle()
        assertNull(after.uiState.value.card)
        assertFalse(next.store.isCodeUnseen)
    }

    @Test
    fun plainTextIsCheckedAndConfirmed() = runTest {
        val h = Harness(this)
        h.git.visibility = GitRepositoryVisibility.PUBLIC
        val viewModel = h.viewModel()
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        h.answer(GitAnswer.Alternative)
        assertEquals(GitDecision.ConfirmPlainText, h.decision)
        // `Back` returns to the choice.
        h.answer(GitAnswer.Dismiss)
        assertEquals(GitDecision.ChooseMode, h.decision)
        h.answer(GitAnswer.Alternative)
        h.answer(GitAnswer.Confirm)
        assertEquals(GitDecision.PublicRepository, h.decision)
        h.answer(GitAnswer.Dismiss)
        assertEquals(GitDecision.ChooseMode, h.decision)
        h.git.visibility = GitRepositoryVisibility.UNKNOWN
        h.answer(GitAnswer.Alternative)
        h.answer(GitAnswer.Confirm)
        assertEquals(GitDecision.VisibilityUnknown, h.decision)
        h.answer(GitAnswer.Confirm)
        h.codes.request.value!!.acknowledge()
        h.settle()
        assertEquals(GitLibraryMode.PLAIN_TEXT, h.git.saved!!.mode)
        assertEquals(
            listOf(GitStep.CheckRepository, GitStep.CheckPrivate, GitStep.Create, GitStep.Open).map { it to StepState.Done }, h.steps(),
        )
        assertEquals("Plain text · HTTPS", SourceStrings.resolve(viewModel.uiState.value.connected!!.mode))
    }

    @Test
    fun cancellingADecisionChangesNothing() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        h.answer(GitAnswer.Dismiss)
        assertEquals("Nothing was created.", h.outcome())
        assertFalse(h.flow.state.value.isRunning)
        assertNull(viewModel.uiState.value.card)
        // Content from outside closes a question the same way.
        viewModel.onConnect()
        h.settle()
        h.overlays.dismissAll()
        h.settle()
        assertEquals("Nothing was created.", h.outcome())
        assertEquals("fictional-token", viewModel.token)
    }

    @Test
    fun aDismissedPromptIsSilent() = runTest {
        val h = Harness(this)
        h.git.fail(GitCall.Create, GitSetupFailure.VaultAuthentication(VaultAuthenticationResult.CANCELLED))
        val viewModel = h.viewModel()
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        h.answer(GitAnswer.Confirm)
        assertNull(viewModel.uiState.value.card)
        assertEquals("Nothing was created.", h.outcome())
        assertFalse(h.store.isCodeUnseen)
    }

    // endregion

    // region Joining

    @Test
    fun joiningAsksForTheCodeUntilItOpens() = runTest {
        val h = Harness(this)
        h.git.branches["main"] = Branch.Library()
        val viewModel = h.viewModel()
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        assertEquals(GitDecision.CodeEntry(CodePurpose.Connect), h.decision)
        h.answer(GitAnswer.Code("AAAA"))
        val invalid = uiText(R.string.git_error_invalid_recovery_code)
        assertEquals(GitDecision.CodeEntry(CodePurpose.Connect, invalid, refusals = 1), h.decision)
        h.answer(GitAnswer.Code("AAAB"))
        assertEquals("the same again is news", GitDecision.CodeEntry(CodePurpose.Connect, invalid, refusals = 2), h.decision)
        h.answer(GitAnswer.Code(FakeGitLibrarySetup.CODE.reversed()))
        assertEquals(uiText(R.string.git_error_incorrect_recovery_code), (h.decision as GitDecision.CodeEntry).problem)
        val gate = CompletableDeferred<Unit>()
        h.git.before = { if (it == GitCall.Connect) gate.await() }
        h.flow.answer(GitAnswer.Code(FakeGitLibrarySetup.CODE))
        runCurrent()
        assertEquals(GitDecision.CodeEntry(CodePurpose.Connect, isChecking = true, refusals = 3), h.decision)
        gate.complete(Unit)
        h.settle()
        assertNull(h.decision)
        assertEquals("Connected.", h.outcome())
        assertNull("a code that was typed is not shown again", h.shownCode)
    }

    @Test
    fun givingUpAtTheCodeSaysWhatIsMissing() = runTest {
        val h = Harness(this)
        h.git.branches["main"] = Branch.Library()
        val viewModel = h.viewModel()
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        h.answer(GitAnswer.Dismiss)
        assertEquals("Not connected. This device needs the library’s recovery code.", h.outcome())
        h.git.branches["main"] = Branch.Library(hasEnvelope = false)
        viewModel.onConnect()
        h.settle()
        assertEquals("recovery_unavailable", viewModel.uiState.value.card!!.code)
    }

    @Test
    fun aForeignBranchOffersAnother() = runTest {
        val h = Harness(this)
        h.git.branches["main"] = Branch.Foreign
        val viewModel = h.viewModel()
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        assertEquals(GitDecision.ForeignBranch, h.decision)
        h.answer(GitAnswer.Confirm)
        assertEquals(GitDecision.ChooseMode, h.decision)
        assertEquals("snippets", viewModel.branch)
        assertEquals(listOf("main", "snippets"), h.git.forms.map { it.branch })
        // That one can hold other files as well: then there is nothing left to offer.
        h.answer(GitAnswer.Dismiss)
        h.git.branches["snippets"] = Branch.Foreign
        viewModel.onConnect()
        h.settle()
        assertEquals("foreign_branch", viewModel.uiState.value.card!!.code)
    }

    @Test
    fun aPlainTextLibraryIsJoinedOnlyWithConsent() = runTest {
        val h = Harness(this)
        h.git.branches["main"] = Branch.Library(mode = GitLibraryMode.PLAIN_TEXT, keyHere = true)
        val viewModel = h.viewModel()
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        assertEquals(GitDecision.JoinPlainText, h.decision)
        h.answer(GitAnswer.Dismiss)
        assertEquals("Not connected.", h.outcome())
        assertNull(h.git.saved)
    }

    @Test
    fun aReplacedLibraryIsReconnectedAfterAWord() = runTest {
        val h = Harness(this)
        val viewModel = h.connected()
        h.git.branches["main"] = Branch.Library(datasetId = java.util.UUID.randomUUID())
        h.git.needsReconnect = true
        h.fakes.sync.setStatus(h.fakes.sync.status.value.copy(state = SyncState.NeedsAttention(SyncFailureCode("git_library_replaced"))))
        h.settle()
        assertTrue(viewModel.uiState.value.rows!!.reconnect)
        assertEquals("git_library_replaced", viewModel.uiState.value.card!!.code)
        viewModel.onCardAction(GitCardAction.Reconnect)
        h.settle()
        assertEquals(GitDecision.ReplacedLibrary, h.decision)
        h.answer(GitAnswer.Confirm)
        assertEquals(GitDecision.CodeEntry(CodePurpose.Connect), h.decision)
        val rounds = h.fakes.sync.manualRounds
        h.answer(GitAnswer.Code(FakeGitLibrarySetup.CODE))
        assertEquals("Connected.", h.outcome())
        assertEquals("the active library is synced at once", rounds + 1, h.fakes.sync.manualRounds)
        assertNull(h.switcher.state.value)
        assertNull(viewModel.uiState.value.card)
    }

    // endregion

    // region SSH

    private val key = GitSshPresentedHostKey("ecdsa-sha2-nistp256 AAAA", "SHA256:new", replacesTrustedKey = false)

    @Test
    fun anUnknownHostKeyIsConfirmedAndTheStepsRunAgain() = runTest {
        val h = Harness(this)
        h.git.hostKey = key.copy(publishedBy = "GitHub")
        val viewModel = h.viewModel()
        viewModel.type("git@github.com:me/library.git", token = "")
        h.settle()
        assertTrue(viewModel.usesSsh && !viewModel.showsUsername)
        assertTrue(viewModel.uiState.value.publicKey is PublicKeyUi.Available)
        viewModel.onConnect()
        h.settle()
        assertEquals(GitDecision.HostKey(HostKeyKind.Published, "github.com", "ECDSA", "SHA256:new", "GitHub"), h.decision)
        h.answer(GitAnswer.Confirm)
        assertEquals(GitDecision.ChooseMode, h.decision)
        assertEquals("SHA256:new", h.git.trustedFingerprint)
    }

    /** A host that was confirmed before is new again, and nobody can tell whether its key has changed. */
    @Test
    fun aLostListOfHostsIsToldWithTheKey() = runTest {
        val h = Harness(this)
        h.git.hostKey = key
        h.git.areHostKeysLost = true
        val viewModel = h.viewModel()
        viewModel.type("git@git.example.com:me/library.git", token = "")
        viewModel.onConnect()
        h.settle()
        val decision = h.decision as GitDecision.HostKey
        assertEquals(HostKeyKind.New, decision.kind)
        assertTrue(decision.isListLost)
    }

    @Test
    fun aChangedHostKeyShowsBothAndIsNeverTakenSilently() = runTest {
        val h = Harness(this)
        h.git.hostKey = key.copy(replacesTrustedKey = true, publishedBy = "GitHub")
        h.git.trustedFingerprint = "SHA256:old"
        val viewModel = h.viewModel()
        viewModel.type("ssh://git@git.example.com:2222/me/library.git", token = "")
        viewModel.onConnect()
        h.settle()
        val decision = h.decision as GitDecision.HostKey
        assertEquals(HostKeyKind.Changed, decision.kind)
        assertEquals("[git.example.com]:2222", decision.host)
        assertEquals("SHA256:old", decision.previousFingerprint)
        h.answer(GitAnswer.Dismiss)
        assertEquals("Not connected.", h.outcome())
        assertEquals("SHA256:old", h.git.trustedFingerprint)
        val card = viewModel.uiState.value.card!!
        assertEquals("ssh_host_key_changed", card.code)
        viewModel.onCardAction(card.actions.single())
        h.settle()
        assertEquals(decision, h.decision)
    }

    // endregion

    // region The form

    @Test
    fun theFormIsCheckedBeforeAnythingIsSent() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        viewModel.onConnect()
        h.settle()
        assertEquals(emptyList<GitCall>(), h.git.calls)
        assertEquals(uiText(R.string.git_error_invalid_url), viewModel.errorOf(GitField.Repository))
        assertEquals(uiText(R.string.git_error_missing_token), viewModel.errorOf(GitField.Token))
        assertTrue(GitEffect.Focus(GitField.Repository) in h.effects)
        // Errors go with the first change of the address.
        viewModel.onFieldChange(GitField.Repository, "git.example.com/me/library")
        assertNull(viewModel.errorOf(GitField.Repository))
        assertTrue("a host we do not know asks for a name", viewModel.showsUsername)
        viewModel.onFieldLeft(GitField.Repository)
        assertEquals("https://git.example.com/me/library", viewModel.repository)
        assertNull(viewModel.errorOf(GitField.Repository))
        viewModel.onFieldChange(GitField.Repository, "http://git.example.com/me/library")
        viewModel.onFieldLeft(GitField.Repository)
        assertEquals("plain http is refused", uiText(R.string.git_error_invalid_url), viewModel.errorOf(GitField.Repository))
        viewModel.onFieldChange(GitField.Branch, "a..b")
        viewModel.onFieldLeft(GitField.Branch)
        assertEquals(uiText(R.string.git_error_invalid_branch), viewModel.errorOf(GitField.Branch))
        // Left without having been touched: no complaint.
        viewModel.onFieldLeft(GitField.Token)
        assertNull(viewModel.errorOf(GitField.Token))
    }

    @Test
    fun theDraftSurvivesTheProcessWithoutTheToken() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        viewModel.type("https://git.example.com/me/library", token = "fictional-token")
        viewModel.onFieldChange(GitField.Username, "tester")
        h.settle()
        assertEquals(GitFormDraft("https://git.example.com/me/library", "main", "tester"), h.store.draft)
        assertFalse(java.io.File(folder.root, "setup.json").readText().contains("fictional-token"))
        val after = Harness(this).viewModel()
        assertEquals("https://git.example.com/me/library", after.repository)
        assertEquals("tester", after.username)
        assertEquals("", after.token)
    }

    @Test
    fun aRefusedTokenMarksItsFieldAndTheCardLeadsThere() = runTest {
        val h = Harness(this)
        h.git.fail(GitCall.Inspect, GitSetupFailure.Authentication())
        val viewModel = h.viewModel()
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        val card = viewModel.uiState.value.card!!
        assertEquals("authentication", card.code)
        assertNotNull(viewModel.errorOf(GitField.Token))
        assertEquals(listOf(GitStep.CheckRepository to StepState.Failed), h.steps())
        viewModel.onCardAction(card.actions.first())
        assertEquals(GitEffect.Focus(GitField.Token), h.effects.last())
        viewModel.onCardAction(card.actions[1])
        assertEquals(GitEffect.OpenPage("https://github.com/settings/personal-access-tokens/new"), h.effects.last())
    }

    // endregion

    // region Managing

    @Test
    fun replacingTheKeysShowsTheNewCodeAndSyncs() = runTest {
        val h = Harness(this)
        val viewModel = h.connected()
        assertTrue(viewModel.uiState.value.rows!!.isActive)
        val rounds = h.fakes.sync.manualRounds
        h.git.nextCode = "NEWC-ODE"
        viewModel.onReplaceKeys()
        h.settle()
        assertEquals(GitDecision.ReplaceKeys, h.decision)
        h.answer(GitAnswer.Confirm)
        assertEquals("NEWC-ODE", h.shownCode)
        h.codes.request.value!!.acknowledge()
        h.settle()
        assertEquals("Keys replaced. Reconnect your other devices with the new recovery code.", h.outcome())
        assertEquals(rounds + 1, h.fakes.sync.manualRounds)

        h.git.fail(GitCall.Rotate, GitSetupFailure.RotationUncertain(GitRecoveryCode("MAYBE")))
        viewModel.onReplaceKeys()
        h.settle()
        h.answer(GitAnswer.Confirm)
        assertEquals("MAYBE", h.shownCode)
        h.codes.request.value!!.acknowledge()
        h.settle()
        assertEquals("rotation_uncertain", viewModel.uiState.value.card!!.code)
        assertEquals("a round tells what the repository holds", rounds + 2, h.fakes.sync.manualRounds)
    }

    @Test
    fun secureSnippetsAreSetUpWithTheCodeOrMakeOne() = runTest {
        val h = Harness(this)
        h.git.secureSnippets = GitSecureSnippetsStatus.NEEDS_RECOVERY_CODE
        val viewModel = h.connected()
        assertTrue(viewModel.uiState.value.rows!!.secureSetup)
        viewModel.onSetUpSecureSnippets()
        h.settle()
        assertEquals("the first question is no mistake", GitDecision.CodeEntry(CodePurpose.Secure), h.decision)
        h.answer(GitAnswer.Code(FakeGitLibrarySetup.CODE.reversed()))
        assertEquals(uiText(R.string.git_error_incorrect_vault_recovery_code), (h.decision as GitDecision.CodeEntry).problem)
        h.answer(GitAnswer.Dismiss)
        assertEquals("Secure snippets are still locked on this device.", h.outcome())
        viewModel.onSetUpSecureSnippets()
        h.settle()
        h.answer(GitAnswer.Code(FakeGitLibrarySetup.CODE))
        assertEquals("Secure snippets are ready on this device.", h.outcome())
        assertFalse(viewModel.uiState.value.rows!!.secureSetup)

        h.git.secureSnippets = GitSecureSnippetsStatus.NEEDS_SETUP
        viewModel.onSetUpSecureSnippets()
        h.settle()
        assertEquals(FakeGitLibrarySetup.CODE, h.shownCode)
    }

    @Test
    fun removingForgetsTheConnectionAndIsRefusedWhileGitSyncs() = runTest {
        val h = Harness(this)
        val viewModel = h.connected()
        assertEquals(uiText(R.string.git_row_remove_blocked), viewModel.uiState.value.rows!!.removeBlocked)
        h.fakes.sync.setEnabled(false)
        h.settle()
        assertNull(viewModel.uiState.value.rows!!.removeBlocked)
        viewModel.onRemove()
        h.settle()
        h.answer(GitAnswer.Confirm)
        assertNull(viewModel.uiState.value.connected)
        assertTrue(viewModel.uiState.value.showsForm)
        assertEquals("", viewModel.repository)
        assertEquals("Removed from this device.", h.outcome())
        assertNull(h.fakes.sync.status.value.provider)
    }

    /** The form that comes up then is for another library; an old draft in it would be a surprise. */
    @Test
    fun removingForgetsTheHalfFilledForm() = runTest {
        val h = Harness(this)
        val viewModel = h.connected()
        h.fakes.sync.setEnabled(false)
        viewModel.onToggleChange()
        viewModel.onFieldChange(GitField.Repository, "https://example.com/other")
        h.settle()
        assertEquals("https://example.com/other", h.store.draft!!.repository)
        viewModel.onRemove()
        h.settle()
        h.answer(GitAnswer.Confirm)
        assertNull(h.store.draft)
        assertEquals("", h.viewModel().repository)
    }

    @Test
    fun removingSaysWhetherTheCodeWillBeNeeded() = runTest {
        val h = Harness(this)
        val viewModel = h.connected()
        h.fakes.sync.setEnabled(false)
        viewModel.onRemove()
        h.settle()
        assertEquals(GitDecision.Remove(hasLibraryKey = true), h.decision)
        h.answer(GitAnswer.Dismiss)
        h.git.hasKey = false
        viewModel.onRemove()
        h.settle()
        assertEquals(GitDecision.Remove(hasLibraryKey = false), h.decision)
    }

    @Test
    fun whatWasLostIsSaid() = runTest {
        val h = Harness(this)
        h.git.isConnectionLost = true
        val viewModel = h.viewModel()
        assertTrue(viewModel.uiState.value.showsForm)
        assertEquals("connection_lost", viewModel.uiState.value.card?.code)
        h.git.isConnectionLost = false
        h.git.branches["main"] = Branch.Library(keyHere = true)
        viewModel.type()
        viewModel.onConnect()
        h.settle()
        assertNull(viewModel.uiState.value.card)
    }

    @Test
    fun foldingTheFormAwayForgetsWhatWasTyped() = runTest {
        val h = Harness(this)
        val viewModel = h.connected()
        assertFalse(viewModel.uiState.value.showsForm)
        viewModel.onToggleChange()
        h.settle()
        assertTrue(viewModel.uiState.value.showsForm && viewModel.uiState.value.hasSavedToken)
        viewModel.onFieldChange(GitField.Repository, "https://example.com/other")
        viewModel.onToggleChange()
        h.settle()
        assertEquals("https://github.com/me/library", viewModel.repository)
        // The saved token may stay: an empty field is no mistake now.
        viewModel.onToggleChange()
        viewModel.onConnect()
        h.settle()
        assertEquals("Connected.", h.outcome())
        assertEquals("", h.git.forms.last().token)
    }

    @Test
    fun theMissingTokenOpensTheForm() = runTest {
        val first = Harness(this)
        first.connected()
        val h = Harness(this)
        h.git.saved = first.git.saved
        h.git.hasCredential = false
        val state = h.viewModel().uiState.value
        assertTrue(state.showsForm)
        assertEquals(listOf("Access token missing. Enter it below and tap Update."), state.connected!!.attention.map(SourceStrings::resolve))
    }

    // endregion
}
