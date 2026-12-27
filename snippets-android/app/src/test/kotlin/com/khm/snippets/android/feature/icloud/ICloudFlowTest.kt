package com.khm.snippets.android.feature.icloud

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.FakeGitLibrarySetup
import com.khm.snippets.android.data.fake.FakeICloudLinking
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.SwitchState
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.nav.SettingsBackupRoute
import com.khm.snippets.android.nav.SettingsSyncGitRoute
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.SourceStrings
import com.khm.snippets.android.testing.appScope
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.android.ui.model.StepState
import com.khm.snippets.core.git.GitCoordinates
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitRepositoryLocation
import com.khm.snippets.core.icloud.ICloudFailureCode
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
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

/** Linking with iCloud, with a browser that a test plays. */
class ICloudFlowTest {
    @get:Rule val main = MainDispatcherRule()

    private inner class Harness(val scope: TestScope) {
        val app = scope.appScope()
        private val clock = scope.testScheduler.monotonicClock()
        val fakes = FakeBackends(app, clock, offer = SyncOffer(hasICloud = true, hasSnippetsCloud = false))
        val linking = fakes.iCloud
        val overlays = Overlays()
        val switcher = ProviderSwitcher(fakes.sync, fakes.library, overlays, app)
        val flow = ICloudFlow(linking, fakes.sync, switcher, overlays, clock, null, app)
        val opened = mutableListOf<Any>()
        val pages = mutableListOf<String>()

        fun viewModel(saved: SavedStateHandle = SavedStateHandle()): ICloudViewModel {
            val viewModel = ICloudViewModel(
                saved, linking, flow, fakes.sync, switcher, FakeTimeFormatter(),
                ClipboardService(FakeClipboard(), clock, app, RecordingScheduler()),
            )
            app.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.opens.collect { opened += it } }
            app.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.webPages.collect { pages += it } }
            settle()
            return viewModel
        }

        /** Not `advanceUntilIdle`, which would let the ten minutes of a waiting sign-in pass. */
        fun settle() = scope.advanceTimeBy(2_000)

        fun signIn(viewModel: ICloudViewModel) {
            viewModel.onPrimary()
            settle()
            assertEquals(FakeICloudLinking.PAGE, flow.state.value.page)
            flow.onPageOpened()
            assertTrue(flow.onCallback(FakeICloudLinking.CALLBACK))
            settle()
        }

        fun answer(answer: ICloudAnswer) {
            flow.answer(answer)
            settle()
        }

        val decision get() = flow.state.value.decision
    }

    @Test
    fun signingInAndLinkingEndsAtTheSwitch() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.signIn(viewModel)
        assertEquals(ICloudDecision.LinkCode(), h.decision)
        assertEquals(listOf(ICloudStep.SignIn, ICloudStep.FindLibrary).map { ICloudStepState(it, StepState.Done) }, h.flow.state.value.steps)
        h.answer(ICloudAnswer.Code("7K2M"))
        assertEquals(ICloudDecision.LinkCode(ICloudError.CodeInvalid, refusals = 1), h.decision)
        h.answer(ICloudAnswer.Code("7K2N"))
        assertEquals("the same again is news", ICloudDecision.LinkCode(ICloudError.CodeInvalid, refusals = 2), h.decision)
        h.answer(ICloudAnswer.Code(FakeICloudLinking.CODE.reversed()))
        assertEquals(ICloudDecision.LinkCode(ICloudError.CodeIncorrect, refusals = 3), h.decision)
        h.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        assertNull(h.decision)
        assertEquals(ICloudStep.entries.map { ICloudStepState(it, StepState.Done) }, h.flow.state.value.steps)
        assertEquals(SyncProvider.ICloud, (h.switcher.state.value as SwitchState.Confirm).provider)
        h.switcher.dismiss()
        val linked = viewModel.uiState.value.linked!!
        assertEquals("Not syncing with iCloud yet: tap Switch and Sync.", SourceStrings.resolve(linked.status))
        assertEquals("Secure snippets are ready on this device.", SourceStrings.resolve(linked.vault))
    }

    /** §4: the app cannot tell Advanced Data Protection from a changed mind, so it says both and blames nobody. */
    @Test
    fun comingBackWithoutASignInShowsTheChecklist() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        viewModel.onPrimary()
        h.settle()
        h.flow.onPageOpened()
        assertFalse("nothing is blocked while the browser is open", h.flow.state.value.isBlocking)
        h.flow.onBrowserClosed()
        h.settle()
        val card = viewModel.uiState.value.card!!
        assertEquals("sign_in_incomplete", card.code)
        assertEquals(emptyList<ICloudStepState>(), h.flow.state.value.steps)
        val message = SourceStrings.resolve(card.message)
        assertTrue(message.lines()[1].startsWith("• Advanced Data Protection is on."))
        assertEquals(4, message.lines().size)
        viewModel.onCardAction(card.actions[1])
        assertEquals(listOf<Any>(SettingsSyncGitRoute), h.opened)
    }

    @Test
    fun aCallbackCountsOnceForTenMinutesAndOnlyWhenAsked() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        assertFalse(h.flow.onCallback(FakeICloudLinking.CALLBACK))
        viewModel.onPrimary()
        h.settle()
        advanceTimeBy(10 * 60_000)
        runCurrent()
        assertFalse(h.flow.onCallback(FakeICloudLinking.CALLBACK))
        assertEquals("sign_in_incomplete", viewModel.uiState.value.card!!.code)
        h.signIn(viewModel)
        assertFalse(h.flow.onCallback(FakeICloudLinking.CALLBACK))
    }

    @Test
    fun aStoredSignInGoesOnAtTheLibrary() = runTest {
        val h = Harness(this)
        h.linking.setState(ICloudState.NotLinked(isSignedIn = true))
        h.linking.hasLibrary = false
        val viewModel = h.viewModel()
        val card = viewModel.uiState.value.card!!
        assertEquals("library_missing", card.code)
        assertEquals(listOf(ICloudCardAction.CheckAgain, ICloudCardAction.SignInOther, ICloudCardAction.UseGit), card.actions)
        h.linking.hasLibrary = true
        viewModel.onCardAction(ICloudCardAction.CheckAgain)
        h.settle()
        assertEquals(ICloudDecision.LinkCode(), h.decision)
        h.answer(ICloudAnswer.Dismiss)
        assertEquals("Not linked. You are still signed in to iCloud.", SourceStrings.resolve(h.flow.state.value.outcome!!))
    }

    @Test
    fun aScannedCodeWaitsForTheSignIn() = runTest {
        val h = Harness(this)
        h.flow.offerCode(FakeICloudLinking.CODE.lowercase())
        val viewModel = h.viewModel()
        assertEquals("Sign in first. Your code is ready.", SourceStrings.resolve(h.flow.state.value.outcome!!))
        h.signIn(viewModel)
        assertEquals(ICloudDecision.LinkCode(), h.decision)
        assertEquals(FakeICloudLinking.CODE.replace("-", ""), viewModel.code)
        advanceTimeBy(10 * 60_000)
        assertNull(h.flow.readyCode())
    }

    /** Without an Auth Tab the way back would be an intent, which anybody can send. */
    @Test
    fun withoutABrowserThatCanBringTheSignInBackThereIsNone() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        viewModel.onPrimary()
        h.settle()
        h.flow.onPageOpened()
        h.flow.onNoBrowser()
        h.settle()
        assertFalse(h.flow.state.value.isRunning)
        assertFalse(h.flow.onCallback(FakeICloudLinking.CALLBACK))
        assertEquals(ICloudState.NotLinked(), h.linking.state.value)
        val card = viewModel.uiState.value.card!!
        assertEquals("no_browser", card.code)
        assertEquals(listOf(ICloudCardAction.GetBrowser, ICloudCardAction.UseGit), card.actions)
        viewModel.onCardAction(ICloudCardAction.GetBrowser)
        h.settle()
        assertEquals(listOf(ICloudViewModel.CHROME_URL), h.pages)
        viewModel.onCardAction(ICloudCardAction.UseGit)
        assertEquals(listOf<Any>(SettingsSyncGitRoute), h.opened)
        // With the new browser the screen's own button goes on.
        h.signIn(viewModel)
        assertEquals(ICloudDecision.LinkCode(), h.decision)
    }

    /** How that sign-in was made is no question: there is one way only. */
    @Test
    fun aScannedCodeGoesOnWithTheStoredSignIn() = runTest {
        val h = Harness(this)
        h.linking.setState(ICloudState.NotLinked(isSignedIn = true))
        h.flow.offerCode(FakeICloudLinking.CODE)
        h.settle()
        assertEquals(ICloudDecision.LinkCode(), h.decision)
        assertEquals(FakeICloudLinking.CODE.replace("-", ""), h.flow.readyCode())
    }

    @Test
    fun aCodeScannedAfterTheOwnSignInFillsTheField() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.signIn(viewModel)
        h.flow.offerCode(FakeICloudLinking.CODE)
        // The link that brings it closes the code screen, which comes back with it.
        h.overlays.dismissAll()
        h.settle()
        assertEquals(ICloudDecision.LinkCode(), h.decision)
        assertEquals(FakeICloudLinking.CODE.replace("-", ""), viewModel.code)
        assertTrue("it never submits itself", h.linking.state.value is ICloudState.NotLinked)
    }

    @Test
    fun theWrongAccountIsNoDeadEnd() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        assertFalse(viewModel.uiState.value.canChangeAccount)
        h.signIn(viewModel)
        assertTrue("signed in, not linked", viewModel.uiState.value.canChangeAccount)
        h.linking.nextLinkError = ICloudError.CodeMissing
        h.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        assertEquals(ICloudDecision.LinkCode(ICloudError.CodeMissing, refusals = 1), h.decision)
        h.answer(ICloudAnswer.SignInAgain)
        assertEquals(FakeICloudLinking.PAGE, h.flow.state.value.page)
        assertTrue("not the account the browser remembers", h.flow.state.value.asksForAccount)
        h.flow.onPageOpened()
        h.flow.onCallback(FakeICloudLinking.CALLBACK)
        h.settle()
        h.answer(ICloudAnswer.Dismiss)
        // And from the screen itself, whenever the user comes back to it.
        viewModel.onUseAnotherAccount()
        h.settle()
        assertTrue(h.flow.state.value.page != null && h.flow.state.value.asksForAccount)
        h.flow.onPageOpened()
        h.flow.onCallback(FakeICloudLinking.CALLBACK)
        h.settle()
        h.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        assertFalse(viewModel.uiState.value.canChangeAccount)
    }

    /** Content from another app closes dialogs, but not the one that is at work. */
    @Test
    fun aDismissalDoesNotInterruptTheCheckOfACode() = runTest {
        val h = Harness(this)
        h.signIn(h.viewModel())
        h.fakes.controls.latencyMillis = 500
        h.flow.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        advanceTimeBy(100)
        assertTrue((h.decision as ICloudDecision.LinkCode).isChecking)
        h.overlays.dismissAll()
        advanceTimeBy(100)
        assertTrue((h.decision as ICloudDecision.LinkCode).isChecking)
        h.settle()
        assertTrue(h.linking.state.value is ICloudState.Linked)
        h.fakes.controls.latencyMillis = 0
    }

    @Test
    fun theStepsAreShownWhileTheyRunAndGoWhenAllAreDone() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.signIn(viewModel)
        assertEquals("more is to come", 2, h.flow.state.value.visibleSteps.size)
        h.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        assertEquals(ICloudStep.entries.size, h.flow.state.value.steps.size)
        assertEquals(emptyList<ICloudStepState>(), h.flow.state.value.visibleSteps)
        assertNotNull("the page says it instead", viewModel.uiState.value.linked)
    }

    @Test
    fun aFailedStepStaysWithTheOnesBeforeIt() = runTest {
        val h = Harness(this)
        h.linking.nextFindError = ICloudError.LibraryMissing
        h.signIn(h.viewModel())
        assertFalse(h.flow.state.value.isRunning)
        assertEquals(
            listOf(ICloudStepState(ICloudStep.SignIn, StepState.Done), ICloudStepState(ICloudStep.FindLibrary, StepState.Failed)),
            h.flow.state.value.visibleSteps,
        )
    }

    @Test
    fun aDeviceThatCannotOpenSecureSnippetsSaysSo() = runTest {
        for (hasVault in listOf(true, false)) {
            val h = Harness(this)
            h.linking.setState(ICloudState.Linked(hasVault = hasVault))
            val linked = h.viewModel().uiState.value.linked!!
            assertEquals(!hasVault, linked.isVaultMissing)
            val text = SourceStrings.resolve(linked.vault)
            assertTrue(text, text.startsWith(if (hasVault) "Secure snippets are ready" else "This device can’t open secure snippets"))
        }
    }

    @Test
    fun secureSnippetsOfThisDeviceMoveOnlyWithAWord() = runTest {
        val h = Harness(this)
        h.linking.secureToMove = 2
        h.signIn(h.viewModel())
        h.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        assertEquals(ICloudDecision.MoveVault(2), h.decision)
        h.answer(ICloudAnswer.Dismiss)
        assertEquals("Not linked. Nothing on this device was changed.", SourceStrings.resolve(h.flow.state.value.outcome!!))
        assertTrue(h.linking.state.value is ICloudState.NotLinked)
        h.flow.relink()
        h.settle()
        h.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        h.answer(ICloudAnswer.Confirm)
        assertTrue(h.linking.state.value is ICloudState.Linked)
    }

    @Test
    fun everyErrorHasACardOrAFieldMessage() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        val git = SyncProvider.Git("github.com/me/library", "main")
        val all = listOf(
            ICloudError.SignInRequired, ICloudError.SignInIncomplete, ICloudError.NoBrowser, ICloudError.OtherAccount, ICloudError.Blocked,
            ICloudError.AppToken, ICloudError.Offline, ICloudError.LibraryMissing, ICloudError.KeyMismatch, ICloudError.DifferentVault(2),
            ICloudError.VaultSetupRequired(1), ICloudError.SaveFailed, ICloudError.StillSyncing, ICloudError.UnlinkFailed,
        )
        assertEquals(all.size, all.map { SourceStrings.resolve(ICloudText.card(it, git).title) + it.code }.distinct().size)
        assertEquals("icloud_error_vault(2, Git)", SourceStrings.resolve(ICloudText.card(ICloudError.DifferentVault(2), git).message))
        viewModel.onCardAction(ICloudText.card(ICloudError.DifferentVault(2), git).actions.single())
        assertEquals(listOf<Any>(SettingsBackupRoute), h.opened)
        val codes = listOf(
            ICloudError.CodeInvalid, ICloudError.CodeIncorrect, ICloudError.CodeMissing, ICloudError.CodeExpired, ICloudError.CodeTooNew,
            ICloudError.CodeOtherAccount, ICloudError.ScannedSomethingElse, ICloudError.ScannerDownloading, ICloudError.ScannerUnavailable,
        )
        assertEquals(codes.size, codes.map { SourceStrings.resolve(ICloudText.codeProblem(it)) }.distinct().size)
    }

    @Test
    fun anEndedSignInIsRenewedWithoutACode() = runTest {
        val h = Harness(this)
        h.linking.setState(ICloudState.Linked())
        h.fakes.sync.connect(SyncProvider.ICloud)
        h.fakes.sync.setStatus(h.fakes.sync.status.value.copy(state = SyncState.NeedsAuthentication(SyncFailureCode(ICloudFailureCode.SIGN_IN))))
        val viewModel = h.viewModel()
        assertTrue(viewModel.uiState.value.linked!!.needsSignIn)
        assertTrue("one warning, one button", viewModel.uiState.value.isCardTheStatus)
        val rounds = h.fakes.sync.manualRounds
        viewModel.onSignInAgain()
        h.settle()
        h.flow.onCallback(FakeICloudLinking.CALLBACK)
        h.settle()
        assertNull(h.decision)
        assertFalse(viewModel.uiState.value.linked!!.needsSignIn)
        assertFalse(viewModel.uiState.value.isCardTheStatus)
        assertEquals(rounds + 1, h.fakes.sync.manualRounds)
    }

    @Test
    fun unlinkingTurnsSyncOffFirst() = runTest {
        val h = Harness(this)
        h.linking.setState(ICloudState.Linked())
        h.fakes.sync.connect(SyncProvider.ICloud)
        val viewModel = h.viewModel()
        viewModel.onUnlink()
        h.settle()
        h.answer(ICloudAnswer.Confirm)
        assertFalse(h.fakes.sync.status.value.isEnabled)
        assertNull(viewModel.uiState.value.linked)
        assertNull(h.fakes.sync.status.value.connections.of(SyncProviderKind.ICloud))
        assertEquals("Unlinked. Your snippets are still on this device.", SourceStrings.resolve(h.flow.state.value.outcome!!))
        h.app.launch { }
        advanceUntilIdle()
    }

    /** The fake forgets a connection that has gone, so the state at the end does not show the order. */
    @Test
    fun syncIsOffBeforeTheKeyGoes() = runTest {
        val h = Harness(this)
        val wasEnabled = mutableListOf<Boolean>()
        val linking = object : ICloudLinking by h.linking {
            override suspend fun unlink(): Outcome<Unit, ICloudError> {
                wasEnabled += h.fakes.sync.status.value.isEnabled
                return h.linking.unlink()
            }
        }
        h.linking.setState(ICloudState.Linked())
        h.fakes.sync.connect(SyncProvider.ICloud)
        val flow = ICloudFlow(linking, h.fakes.sync, h.switcher, h.overlays, testScheduler.monotonicClock(), null, h.app)
        flow.unlink()
        h.settle()
        flow.answer(ICloudAnswer.Confirm)
        h.settle()
        assertEquals(listOf(false), wasEnabled)
        assertEquals(ICloudState.NotLinked(), h.linking.state.value)
    }

    /** Sync with another provider is none of its business. */
    @Test
    fun unlinkingLeavesSyncWithGitOn() = runTest {
        val h = Harness(this)
        h.linking.setState(ICloudState.Linked())
        h.fakes.git.saved = GitCoordinates(
            GitRepositoryLocation.parse("https://github.com/me/library"), "main", "x-access-token", FakeGitLibrarySetup.DATASET, GitLibraryMode.ENCRYPTED,
        )
        h.fakes.sync.connect(SyncProvider.Git("github.com/me/library", "main"))
        h.viewModel().onUnlink()
        h.settle()
        h.answer(ICloudAnswer.Confirm)
        assertEquals(ICloudState.NotLinked(), h.linking.state.value)
        assertTrue(h.fakes.sync.status.value.isActive(SyncProviderKind.Git))
    }

    @Test
    fun aFailedUnlinkIsTriedAgainWithoutAskingAgain() = runTest {
        val h = Harness(this)
        h.linking.setState(ICloudState.Linked())
        h.linking.nextUnlinkError = ICloudError.SaveFailed
        val viewModel = h.viewModel()
        viewModel.onUnlink()
        h.settle()
        h.answer(ICloudAnswer.Confirm)
        val card = viewModel.uiState.value.card!!
        assertEquals("unlink_failed", card.code)
        assertEquals("Try Again", SourceStrings.resolve(uiText(card.actions.single().label)))
        assertNull("not linked any more, whatever is left", viewModel.uiState.value.linked)
        viewModel.onCardAction(card.actions.single())
        h.settle()
        assertNull(h.decision)
        assertEquals(ICloudState.NotLinked(), h.linking.state.value)
        assertNull(viewModel.uiState.value.card)
        assertEquals("Unlinked. Your snippets are still on this device.", SourceStrings.resolve(h.flow.state.value.outcome!!))
    }

    @Test
    fun whatAnEarlierLinkLeftCanBeReset() = runTest {
        val h = Harness(this)
        h.linking.setState(ICloudState.NotLinked(needsReset = true))
        val viewModel = h.viewModel()
        val card = viewModel.uiState.value.card!!
        assertEquals("reset_required", card.code)
        viewModel.onCardAction(card.actions.single())
        h.settle()
        assertEquals(ICloudDecision.Unlink, h.decision)
        h.answer(ICloudAnswer.Confirm)
        assertEquals(ICloudState.NotLinked(), h.linking.state.value)
        assertNull(viewModel.uiState.value.card)
    }
}
