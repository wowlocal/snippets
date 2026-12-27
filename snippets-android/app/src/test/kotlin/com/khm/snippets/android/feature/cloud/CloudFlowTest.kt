package com.khm.snippets.android.feature.cloud

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.R
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.FakeSnippetsCloud
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.SwitchState
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.QrScan
import com.khm.snippets.android.platform.QrScanner
import com.khm.snippets.android.platform.ShareSheet
import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.SourceStrings
import com.khm.snippets.android.testing.appScope
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.core.cloud.CloudAccountFailure
import com.khm.snippets.core.cloud.CloudAccountState
import com.khm.snippets.core.cloud.CloudApproval
import com.khm.snippets.core.cloud.CloudKitStatus
import com.khm.snippets.core.cloud.CloudLibraryOption
import com.khm.snippets.core.cloud.CloudProblem
import com.khm.snippets.core.cloud.CloudStage
import com.khm.snippets.core.cloud.CloudUnfinishedLibrary
import com.khm.snippets.core.vault.VaultAuthenticationResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The steps of [CloudFlow] and what the account screen makes of them, without a server. */
class CloudFlowTest {
    @get:Rule val main = MainDispatcherRule()

    private inner class Harness(val scope: TestScope, state: CloudAccountState = FakeSnippetsCloud.SIGNED_OUT, canScan: Boolean = true) {
        val app = scope.appScope()
        private val clock = scope.testScheduler.monotonicClock()
        val fakes = FakeBackends(app, clock, offer = SyncOffer(hasICloud = false, hasSnippetsCloud = true))
        val account = fakes.snippetsCloud.also { it.setState(state) }
        val overlays = Overlays()
        val switcher = ProviderSwitcher(fakes.sync, fakes.library, overlays, app)
        var scan: QrScan = QrScan.Unavailable
        var prompt: AuthResult? = null
        val epoch = System.currentTimeMillis() / 1_000
        private val now = { epoch + scope.testScheduler.currentTime / 1_000 }
        val flow = CloudFlow(account, fakes.sync, switcher, if (canScan) QrScanner { scan } else null, overlays, app, { prompt }, now)
        val clipboard = FakeClipboard()

        init {
            account.epochSeconds = now
        }

        val shared = mutableListOf<String>()
        val notices = mutableListOf<CloudNotice>()

        fun viewModel(saved: SavedStateHandle = SavedStateHandle()): CloudViewModel {
            val sheet = object : ShareSheet {
                override fun shareText(text: String, title: String?) { shared += text }
                override fun shareDocument(uri: String, mimeType: String) = Unit
            }
            val viewModel = CloudViewModel(
                saved, account, flow, fakes.sync, fakes.library, FakeTimeFormatter(), ClipboardService(clipboard, clock, app, RecordingScheduler()), sheet,
            )
            app.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.notices.collect { notices += it } }
            settle()
            return viewModel
        }

        /** Less than two polls, and never until everything has expired. */
        fun settle() {
            scope.advanceTimeBy(1_000)
            scope.runCurrent()
        }

        fun answer(answer: CloudAnswer) {
            flow.answer(answer)
            settle()
        }

        fun act(viewModel: CloudViewModel, action: CloudAction) {
            assertTrue("$action in ${viewModel.uiState.value.actions}", action in viewModel.uiState.value.actions)
            viewModel.onAction(action)
            settle()
        }

        val overlay get() = flow.state.value.overlay
        fun refuse(problem: CloudProblem, retryAfter: Int? = null, prompt: VaultAuthenticationResult? = null) {
            account.nextFailure = CloudAccountFailure(problem, retryAfter, prompt)
        }

        suspend fun useCloud() {
            fakes.sync.connectionsChanged()
            assertTrue(fakes.sync.switchTo(SyncProviderKind.SnippetsCloud) is Outcome.Success)
            settle()
        }
    }

    private val CloudViewModel.card get() = uiState.value.card
    private val key = CloudAnswer.Text(FakeSnippetsCloud.ACCOUNT_KEY)

    @Test
    fun aNewAccountEndsWithASavedKeyACheckedKitAndTheSwitch() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        assertEquals(listOf(CloudAction.SignIn), viewModel.uiState.value.actions)
        assertEquals("Sign in to connect your encrypted library.", SourceStrings.resolve(viewModel.uiState.value.stage.text))
        h.act(viewModel, CloudAction.SignIn)
        assertEquals(CloudOverlay.Choose(offersDevice = true), h.overlay)
        h.answer(CloudAnswer.CreateAccount)
        assertEquals(FakeSnippetsCloud.ACCOUNT_KEY, (h.overlay as CloudOverlay.SaveKey).key.canonical)
        assertNull("not before the key is saved", h.switcher.state.value)
        assertTrue(viewModel.uiState.value.isAccountKeyUnsaved)
        h.answer(CloudAnswer.Confirm)
        assertFalse(viewModel.uiState.value.isAccountKeyUnsaved)
        assertTrue(h.overlay is CloudOverlay.ShowKit)
        h.answer(CloudAnswer.Confirm)
        h.answer(CloudAnswer.Text("WRNGWRNG"))
        assertEquals(CloudOverlay.CheckKit(mismatches = 1), h.overlay)
        h.answer(CloudAnswer.Back)
        assertTrue(h.overlay is CloudOverlay.ShowKit)
        h.answer(CloudAnswer.Confirm)
        h.answer(CloudAnswer.Text(FakeSnippetsCloud.KIT.takeLast(8)))
        assertNull(h.overlay)
        assertTrue((h.switcher.state.value as SwitchState.Confirm).provider is SyncProvider.SnippetsCloud)
        assertNull(viewModel.card)
    }

    /** The server is asked about the account when the screen opens. On a slow connection the user does not wait for that. */
    @Test
    fun aTapWinsOverWhatTheScreenAsksByItself() = runTest {
        val h = Harness(this)
        h.fakes.controls.latencyMillis = 60_000
        val viewModel = h.viewModel()
        h.fakes.controls.latencyMillis = 0
        h.act(viewModel, CloudAction.SignIn)
        assertEquals(CloudOverlay.Choose(offersDevice = true), h.overlay)
        advanceTimeBy(120_000)
        assertEquals(CloudOverlay.Choose(offersDevice = true), h.overlay)
    }

    @Test
    fun saveLaterKeepsTheKitForAnotherTime() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.SignIn)
        h.answer(CloudAnswer.CreateAccount)
        h.answer(CloudAnswer.Confirm)
        h.answer(CloudAnswer.Back)
        assertTrue("sync does not wait for it", h.switcher.state.value is SwitchState.Confirm)
        h.switcher.dismiss()
        h.settle()
        assertEquals(CloudAction.SaveKit, viewModel.uiState.value.actions.first())
        assertEquals("The recovery kit still needs to be saved and checked.", SourceStrings.resolve(viewModel.uiState.value.stage.text))
        h.act(viewModel, CloudAction.SaveKit)
        assertTrue(h.overlay is CloudOverlay.ShowKit)
    }

    /** Typing takes the error away. An overlay equal to the one before would not bring it back. */
    @Test
    fun theSameRefusalAgainIsANewOne() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.SignIn)
        h.answer(CloudAnswer.UseKey)
        h.answer(CloudAnswer.Text("7K2M"))
        val key = h.overlay as CloudOverlay.EnterKey
        h.answer(CloudAnswer.Text("7K2N"))
        assertEquals(key.problem, (h.overlay as CloudOverlay.EnterKey).problem)
        assertNotEquals(key, h.overlay)
        h.answer(CloudAnswer.Back)
        h.answer(CloudAnswer.CreateAccount)
        h.answer(CloudAnswer.Confirm)
        h.answer(CloudAnswer.Confirm)
        h.answer(CloudAnswer.Text("WRNGWRNG"))
        val check = h.overlay
        h.answer(CloudAnswer.Text("WRNGWRNH"))
        assertTrue(h.overlay is CloudOverlay.CheckKit)
        assertNotEquals(check, h.overlay)
    }

    @Test
    fun anAccountThatIsNotMadeTwiceIsSaidTwice() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.SignIn)
        for (refusals in 1..2) {
            h.refuse(CloudProblem.UNAVAILABLE)
            h.answer(CloudAnswer.CreateAccount)
            assertEquals(CloudOverlay.Choose(offersDevice = true, CloudProblem.UNAVAILABLE, refusals), h.overlay)
        }
    }

    /** What can be put right in the form is said there; the way back is never lost. */
    @Test
    fun aRefusedKeyIsCorrectedInTheForm() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.SignIn)
        h.answer(CloudAnswer.UseKey)
        h.answer(CloudAnswer.Text("7K2M"))
        assertEquals(CloudOverlay.EnterKey(CloudProblem.ACCOUNT_KEY_MALFORMED, refusals = 1), h.overlay)
        h.refuse(CloudProblem.RATE_LIMITED, retryAfter = 12)
        h.answer(key)
        val limited = h.overlay as CloudOverlay.EnterKey
        assertEquals(CloudProblem.RATE_LIMITED, limited.problem)
        assertTrue(limited.retryAt!! - h.flow.epochSeconds() in 10..12)
        h.answer(CloudAnswer.Back)
        assertTrue(h.overlay is CloudOverlay.Choose)
        h.answer(CloudAnswer.UseKey)
        h.answer(key)
        assertEquals(CloudOverlay.Unlock, h.overlay)
        assertNull(viewModel.card)
    }

    @Test
    fun anotherProblemEndsTheSignInWithACard() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.SignIn)
        h.answer(CloudAnswer.UseKey)
        h.refuse(CloudProblem.READ_ONLY_LIBRARY)
        h.answer(key)
        assertNull(h.overlay)
        assertEquals("This library is read-only", SourceStrings.resolve(viewModel.card!!.title))
        assertNull("nobody is signed in, so there is no library to change", viewModel.card!!.action)
        h.act(viewModel, CloudAction.SignIn)
        assertNull("no news any more", viewModel.card)
    }

    @Test
    fun aDeviceThatIsLetInByAnotherOneNeedsNoKey() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.SignIn)
        h.answer(CloudAnswer.UseDevice)
        assertEquals(FakeSnippetsCloud.REQUEST, (h.overlay as CloudOverlay.SignInRequest).invitation!!.payload)
        h.answer(CloudAnswer.Back)
        assertTrue(h.overlay is CloudOverlay.Choose)
        h.account.isApproved = true
        h.answer(CloudAnswer.UseDevice)
        assertNull(h.overlay)
        assertTrue(h.switcher.state.value is SwitchState.Confirm)
        h.switcher.dismiss()
        h.act(viewModel, CloudAction.ShowAccountKey)
        assertEquals(CloudOverlay.KeyElsewhere, h.overlay)
    }

    @Test
    fun aRequestThatEndedOffersTheNextStep() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.SignIn)
        for ((problem, end) in listOf(
            CloudProblem.DEVICE_SIGN_IN_EXPIRED to CloudRequestEnd.Expired,
            CloudProblem.DEVICE_SIGN_IN_REJECTED to CloudRequestEnd.Rejected,
            CloudProblem.UNAVAILABLE to CloudRequestEnd.Failed,
        )) {
            h.refuse(problem)
            h.answer(if (h.overlay is CloudOverlay.Choose) CloudAnswer.UseDevice else CloudAnswer.StartAgain)
            assertEquals(CloudOverlay.SignInRequest(end = end), h.overlay)
        }
        h.refuse(CloudProblem.DEVICE_SIGN_IN_UNAVAILABLE)
        h.answer(CloudAnswer.StartAgain)
        assertEquals(CloudRequestEnd.Unsupported, (h.overlay as CloudOverlay.SignInRequest).end)
        h.answer(CloudAnswer.UseKey)
        assertEquals(CloudOverlay.EnterKey(), h.overlay)
    }

    // Unlocking

    private val locked = FakeSnippetsCloud.ready().copy(stage = CloudStage.KEY_REQUIRED)

    @Test
    fun anApprovedDeviceOpensTheLibrary() = runTest {
        val h = Harness(this, locked)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.ContinueSetup)
        h.answer(CloudAnswer.UseApprovedDevice)
        val pairing = h.overlay as CloudOverlay.Pairing
        assertEquals(FakeSnippetsCloud.CONFIRMATION, pairing.invitation!!.confirmationCode)
        assertEquals(CloudAction.ReturnToApproval, viewModel.uiState.value.actions.first())
        h.account.isApproved = true
        h.answer(CloudAnswer.CheckNow)
        assertNull(h.overlay)
        assertTrue(h.switcher.state.value is SwitchState.Confirm)
    }

    /** A bad connection is said and does not end the invitation; asking gets slower. The end of its time does. */
    @Test
    fun pairingSurvivesABadConnectionAndEndsWithItsTime() = runTest {
        val h = Harness(this, locked)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.ContinueSetup)
        h.answer(CloudAnswer.UseApprovedDevice)
        h.refuse(CloudProblem.UNAVAILABLE)
        h.answer(CloudAnswer.CheckNow)
        assertTrue((h.overlay as CloudOverlay.Pairing).hasPollError)
        advanceTimeBy(6_000)
        assertFalse((h.overlay as CloudOverlay.Pairing).hasPollError)
        advanceTimeBy(300_000)
        assertEquals(CloudOverlay.Pairing(isExpired = true), h.overlay)
        h.answer(CloudAnswer.StartAgain)
        assertTrue((h.overlay as CloudOverlay.Pairing).invitation != null)
        h.answer(CloudAnswer.Back)
        assertNull(h.overlay)
        assertEquals(CloudStage.KEY_REQUIRED, h.account.state.value.stage)
        assertNull(viewModel.card)
    }

    /** A link opened from outside closes the screen, but the other device can still answer. */
    @Test
    fun contentFromOutsideLeavesTheInvitationAlone() = runTest {
        val h = Harness(this, locked)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.ContinueSetup)
        h.answer(CloudAnswer.UseApprovedDevice)
        h.overlays.dismissAll()
        h.settle()
        assertNull(h.overlay)
        assertEquals(CloudStage.WAITING_FOR_APPROVAL, h.account.state.value.stage)
        h.act(viewModel, CloudAction.ReturnToApproval)
        assertTrue(h.overlay is CloudOverlay.Pairing)
    }

    @Test
    fun aWrongKitIsCorrectedAndTheRightOneOpensTheLibrary() = runTest {
        val h = Harness(this, locked)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.ContinueSetup)
        h.answer(CloudAnswer.EnterCode)
        h.answer(CloudAnswer.Text("WRNG".repeat(13)))
        assertEquals("secure_setup_failed", viewModel.uiState.value.overlayCard!!.code)
        assertNull("its own button is right below", viewModel.uiState.value.overlayCard!!.action)
        val refused = h.overlay as CloudOverlay.EnterKit
        h.answer(CloudAnswer.Text("WRNH".repeat(13)))
        assertEquals("the same again is news", refused.copy(refusals = 2), h.overlay)
        h.answer(CloudAnswer.Scan)
        assertTrue((h.overlay as CloudOverlay.EnterKit).hasNoCamera)
        h.answer(CloudAnswer.Dismiss)
        assertFalse((h.overlay as CloudOverlay.EnterKit).hasNoCamera)
        h.scan = QrScan.Found(FakeSnippetsCloud.KIT)
        h.answer(CloudAnswer.Scan)
        assertNull(h.overlay)
        assertEquals(CloudKitStatus.NOT_SAVED, h.account.state.value.kit)
        assertTrue(CloudAction.SaveKitRecommended in viewModel.uiState.value.actions)
    }

    @Test
    fun withoutAKitOrADeviceTheTruthIsTold() = runTest {
        val h = Harness(this, locked)
        h.act(h.viewModel(), CloudAction.ContinueSetup)
        h.answer(CloudAnswer.HaveNeither)
        assertEquals(CloudOverlay.Neither, h.overlay)
        h.answer(CloudAnswer.Dismiss)
        assertNull(h.overlay)
    }

    // Letting another device in

    @Test
    fun anotherDeviceIsLetInAfterComparingAndAPrompt() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready())
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.ScanInvitation)
        assertEquals(CloudOverlay.NoCamera(isForKit = false), h.overlay)
        h.answer(CloudAnswer.Confirm)
        assertEquals(CloudOverlay.Paste, h.overlay)
        h.answer(CloudAnswer.Text(FakeSnippetsCloud.REQUEST))
        assertEquals(CloudOverlay.Approve(CloudApproval(CloudApproval.Kind.PAIRING, FakeSnippetsCloud.CONFIRMATION)), h.overlay)
        h.answer(CloudAnswer.Confirm)
        assertNull(h.account.state.value.approval)
        assertEquals(listOf(CloudNotice.Message(uiText(R.string.cloud_approved))), h.notices)

        h.scan = QrScan.Found("https://example.com")
        h.act(viewModel, CloudAction.ScanInvitation)
        assertEquals("pairing_missing", viewModel.card!!.code)
        assertNull("this device has no invitation to make", viewModel.card!!.action)
    }

    /** After a lost connection the other device may have some of it: the question comes back, and nothing is started anew. */
    @Test
    fun onlyAnApprovalThatWasNotSentIsForgotten() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready())
        val viewModel = h.viewModel()
        fun begin() {
            h.scan = QrScan.Found(FakeSnippetsCloud.REQUEST)
            h.act(viewModel, CloudAction.ScanInvitation)
            assertTrue(h.overlay is CloudOverlay.Approve)
        }
        begin()
        h.answer(CloudAnswer.Dismiss)
        assertNull(h.account.state.value.approval)

        begin()
        h.refuse(CloudProblem.OWNER_NOT_CONFIRMED, prompt = VaultAuthenticationResult.CANCELLED)
        h.answer(CloudAnswer.Confirm)
        assertNull(h.account.state.value.approval)
        assertNull("a changed mind is no failure", viewModel.card)
        assertEquals(emptyList<CloudNotice>(), h.notices)

        begin()
        h.refuse(CloudProblem.UNAVAILABLE)
        h.answer(CloudAnswer.Confirm)
        assertTrue(h.account.state.value.approval != null)
        assertEquals("Snippets Cloud is temporarily unavailable", SourceStrings.resolve(viewModel.card!!.title))
        h.viewModel()
        assertTrue("asked again with the next visit", h.overlay is CloudOverlay.Approve)
    }

    // Secrets

    @Test
    fun aPromptThatCannotBeShownSaysWhatToDo() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready())
        val viewModel = h.viewModel()
        h.prompt = AuthResult.NoScreenLock
        h.refuse(CloudProblem.OWNER_NOT_CONFIRMED, prompt = VaultAuthenticationResult.UNAVAILABLE)
        h.act(viewModel, CloudAction.ShowAccountKey)
        assertEquals(CloudOverlay.ScreenLockRequired, h.overlay)
        h.answer(CloudAnswer.Confirm)
        assertEquals(CloudNotice.OpenSecuritySettings, h.notices.single())
        h.act(viewModel, CloudAction.ShowAccountKey)
        assertEquals(FakeSnippetsCloud.ACCOUNT_KEY, (h.overlay as CloudOverlay.ShowKey).key.canonical)
        h.answer(CloudAnswer.Dismiss)
        assertNull(h.overlay)
    }

    @Test
    fun copiedSecretsAreMarkedAndSharingAKitSendsItsText() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready())
        val viewModel = h.viewModel()
        viewModel.onCopySecret("secret")
        h.settle()
        assertEquals("secret", h.clipboard.text)
        assertTrue(h.clipboard.sensitive)
        advanceTimeBy(2 * 60_000)
        runCurrent()
        assertNull(h.clipboard.text)
        h.act(viewModel, CloudAction.SaveKitRecommended)
        viewModel.onShareKit(kitText((h.overlay as CloudOverlay.ShowKit).kit, "Title", "Note"))
        assertTrue(h.shared.single().startsWith("Title\n\nFAKE-KTFA-") && h.shared.single().endsWith("\n\nNote"))
        assertFalse("FAKE" in h.flow.state.value.toString() || "FAKE" in viewModel.uiState.value.toString())
    }

    // Libraries and accounts

    @Test
    fun anotherLibraryIsAgreedToFirst() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready())
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.ChangeLibrary)
        assertEquals(CloudOverlay.NoOtherLibrary, h.overlay)
        h.answer(CloudAnswer.Dismiss)
        assertNull(viewModel.card)

        h.account.libraries = listOf(FakeSnippetsCloud.OTHER_LIBRARY)
        h.act(viewModel, CloudAction.ChangeLibrary)
        assertEquals(FakeSnippetsCloud.OTHER_LIBRARY, h.flow.state.value.choice!!.switchTo)
        h.flow.choose(null)
        h.settle()
        assertEquals(FakeSnippetsCloud.LIBRARY, h.account.state.value.library)
        assertNull("nothing happened, nothing to say", viewModel.card)

        h.account.libraries = listOf(FakeSnippetsCloud.LIBRARY, FakeSnippetsCloud.OTHER_LIBRARY, FakeSnippetsCloud.READ_ONLY_LIBRARY)
        h.act(viewModel, CloudAction.ChangeLibrary)
        assertNull("a list", h.flow.state.value.choice!!.switchTo)
        h.flow.choose(FakeSnippetsCloud.OTHER_LIBRARY.id)
        h.settle()
        assertEquals(FakeSnippetsCloud.OTHER_LIBRARY, h.account.state.value.library)
        assertEquals("the new one has to be opened", CloudOverlay.Unlock, h.overlay)
    }

    @Test
    fun changingTheAccountSaysWhatStays() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready())
        h.act(h.viewModel(), CloudAction.ChangeAccount)
        assertEquals(CloudOverlay.ChangeAccount(FakeSnippetsCloud.LIBRARY.displayId), h.overlay)
        h.answer(CloudAnswer.Confirm)
        assertTrue(h.overlay is CloudOverlay.Choose)
        h.answer(CloudAnswer.Dismiss)
        assertEquals(CloudStage.READY, h.account.state.value.stage)
    }

    /** The question of Disconnect, in the words of what the user is doing. */
    @Test
    fun anotherLibraryOrAccountAsksWhatDisconnectAsks() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready())
        val viewModel = h.viewModel()
        h.account.libraries = listOf(FakeSnippetsCloud.LIBRARY, FakeSnippetsCloud.OTHER_LIBRARY)
        val question = CloudOverlay.DisconnectAnyway(CloudProblem.KIT_NOT_SAVED, FakeSnippetsCloud.LIBRARY.displayId, hasKit = false, isSwitch = true)
        fun choose() {
            h.account.nextLoss = CloudAccountFailure(CloudProblem.KIT_NOT_SAVED)
            h.act(viewModel, CloudAction.ChangeLibrary)
            h.flow.choose(FakeSnippetsCloud.OTHER_LIBRARY.id)
            h.settle()
            assertEquals(question, h.overlay)
        }
        choose()
        h.answer(CloudAnswer.Dismiss)
        assertNull(h.overlay)
        assertEquals(FakeSnippetsCloud.LIBRARY, h.account.state.value.library)
        assertEquals(CloudCardAction.SaveFirstKit, viewModel.card!!.action)

        // Closed by something from outside is no yes.
        choose()
        h.answer(CloudAnswer.Closed)
        assertEquals(FakeSnippetsCloud.LIBRARY, h.account.state.value.library)

        h.account.nextLoss = CloudAccountFailure(CloudProblem.KIT_NOT_SAVED)
        h.act(viewModel, CloudAction.ChangeAccount)
        h.answer(CloudAnswer.Confirm)
        h.answer(CloudAnswer.CreateAccount)
        assertEquals(question, h.overlay)
        h.answer(CloudAnswer.Dismiss)
        assertEquals(CloudStage.READY, h.account.state.value.stage)
        assertFalse(h.account.state.value.isAccountKeyUnsaved)

        choose()
        h.answer(CloudAnswer.Confirm)
        assertEquals(FakeSnippetsCloud.OTHER_LIBRARY, h.account.state.value.library)
        assertEquals(CloudOverlay.Unlock, h.overlay)
    }

    // Leaving

    /** With a saved kit, too: whether the account ever comes back is not known. */
    @Test
    fun aRefusedAccountCanAlwaysBeLeft() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready(CloudKitStatus.VERIFIED))
        val viewModel = h.viewModel()
        fun refused() {
            h.act(viewModel, CloudAction.Disconnect)
            h.account.nextFailure = CloudAccountFailure(CloudProblem.KIT_UNCONFIRMED, isAccountRefused = true)
            h.answer(CloudAnswer.Confirm)
            assertEquals(CloudOverlay.DisconnectAnyway(CloudProblem.KIT_UNCONFIRMED, FakeSnippetsCloud.LIBRARY.displayId, isRefused = true), h.overlay)
        }
        refused()
        h.answer(CloudAnswer.Dismiss)
        assertEquals("account_refused", viewModel.card!!.code)
        assertEquals(CloudStage.READY, h.account.state.value.stage)
        refused()
        h.answer(CloudAnswer.Confirm)
        assertEquals(CloudStage.SIGNED_OUT, h.account.state.value.stage)
        assertTrue(h.account.hasAcceptedLoss)
    }

    /** The second question can come at once. Whatever the first one is still sent does not answer it. */
    @Test
    fun aSecondTapOnDisconnectNeverAgreesToTheLoss() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready(CloudKitStatus.REPLACED))
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.Disconnect)
        val first = h.overlay!!
        h.refuse(CloudProblem.KIT_CHANGED)
        viewModel.onAnswer(first, CloudAnswer.Confirm)
        viewModel.onAnswer(first, CloudAnswer.Confirm)
        h.settle()
        val second = h.overlay as CloudOverlay.DisconnectAnyway
        repeat(3) { viewModel.onAnswer(first, CloudAnswer.Confirm) }
        h.settle()
        assertEquals(second, h.overlay)
        assertEquals(CloudStage.READY, h.account.state.value.stage)
        // Nor does an answer to the same question about something else.
        viewModel.onAnswer(second.copy(reason = CloudProblem.KIT_NOT_SAVED), CloudAnswer.Confirm)
        h.settle()
        assertEquals(second, h.overlay)
        viewModel.onAnswer(second, CloudAnswer.Confirm)
        h.settle()
        assertEquals(CloudStage.SIGNED_OUT, h.account.state.value.stage)
        assertTrue(h.account.hasAcceptedLoss)
    }

    /** The note about the camera lies over the field, and closing it twice must not close that too. */
    @Test
    fun aSecondTapDoesNotReachWhatLiesBelow() = runTest {
        val h = Harness(this, locked)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.ContinueSetup)
        h.answer(CloudAnswer.EnterCode)
        h.answer(CloudAnswer.Scan)
        val note = h.overlay!!
        viewModel.onAnswer(note, CloudAnswer.Dismiss)
        h.settle()
        viewModel.onAnswer(note, CloudAnswer.Dismiss)
        h.settle()
        assertEquals(CloudOverlay.EnterKit(), h.overlay)

        val other = Harness(this, FakeSnippetsCloud.ready())
        val screen = other.viewModel()
        fun choices(vararg libraries: CloudLibraryOption): CloudChoice {
            other.account.libraries = libraries.toList()
            other.act(screen, CloudAction.ChangeLibrary)
            return other.flow.state.value.choice!!
        }
        val before = choices(FakeSnippetsCloud.OTHER_LIBRARY)
        screen.onChoose(before, null)
        other.settle()
        val now = choices(FakeSnippetsCloud.LIBRARY, FakeSnippetsCloud.OTHER_LIBRARY)
        screen.onChoose(before, FakeSnippetsCloud.OTHER_LIBRARY.id)
        other.settle()
        assertEquals(now, other.flow.state.value.choice)
        assertEquals(FakeSnippetsCloud.LIBRARY, other.account.state.value.library)
    }

    /** What may be lost is named, all of it, and a "no" leaves a card that says why. */
    @Test
    fun aLibraryThatIsGoneIsNamedWithEverythingElseAtStake() = runTest {
        val unfinished = CloudUnfinishedLibrary(FakeSnippetsCloud.OTHER_LIBRARY.id, FakeSnippetsCloud.OTHER_LIBRARY.displayId)
        val h = Harness(this, FakeSnippetsCloud.ready(CloudKitStatus.VERIFIED).copy(unfinishedLibraries = listOf(unfinished)))
        val viewModel = h.viewModel()
        fun askWith(problem: CloudProblem, isGone: Boolean): CloudOverlay {
            h.act(viewModel, CloudAction.Disconnect)
            h.account.nextFailure = CloudAccountFailure(problem, isLibraryGone = isGone)
            h.answer(CloudAnswer.Confirm)
            return h.overlay!!.also { h.answer(CloudAnswer.Dismiss) }
        }
        val mine = FakeSnippetsCloud.LIBRARY.displayId
        for (problem in listOf(CloudProblem.KIT_CHANGED, CloudProblem.KIT_NOT_SAVED, CloudProblem.LIBRARY_UNFINISHED)) {
            assertEquals(CloudOverlay.DisconnectAnyway(problem, mine, isGone = true, listOf(unfinished.displayId)), askWith(problem, isGone = true))
            assertEquals("library_gone", viewModel.card!!.code)
            assertTrue(mine in SourceStrings.resolve(viewModel.card!!.message))
        }
        assertEquals(CloudOverlay.DisconnectAnyway(CloudProblem.LIBRARY_UNFINISHED, unfinished.displayId), askWith(CloudProblem.LIBRARY_UNFINISHED, isGone = false))
        assertEquals("library_setup_unfinished", viewModel.card!!.code)
        assertEquals(CloudStage.READY, h.account.state.value.stage)
    }

    /** Whatever may pass is a reason to try again later and never one to give up a key. */
    @Test
    fun nothingThatMayPassOffersToDisconnectAnyway() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready(CloudKitStatus.VERIFIED))
        val viewModel = h.viewModel()
        for (problem in CloudProblem.entries - setOf(
            CloudProblem.KIT_NOT_SAVED, CloudProblem.KIT_CHANGED, CloudProblem.LIBRARY_UNFINISHED, CloudProblem.SIGN_IN_REQUIRED, CloudProblem.OWNER_NOT_CONFIRMED,
        )) {
            h.act(viewModel, CloudAction.Disconnect)
            h.refuse(problem)
            h.answer(CloudAnswer.Confirm)
            assertNull("$problem", h.overlay)
            assertEquals(problem.code, viewModel.card!!.code)
            assertEquals(CloudStage.READY, h.account.state.value.stage)
        }
    }

    // The account key that nobody saved

    @Test
    fun aKeyIsUnsavedUntilTheUserSaysThatItIsSaved() = runTest {
        val h = Harness(this)
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.SignIn)
        h.answer(CloudAnswer.CreateAccount)
        // A link from outside closes the screen that shows it.
        h.overlays.dismissAll()
        h.settle()
        assertTrue(viewModel.uiState.value.isAccountKeyUnsaved)
        h.act(viewModel, CloudAction.ShowAccountKey)
        assertTrue((h.overlay as CloudOverlay.ShowKey).isUnsaved)
        h.answer(CloudAnswer.Dismiss)
        assertTrue("looking at it is not saving it", viewModel.uiState.value.isAccountKeyUnsaved)
        h.act(viewModel, CloudAction.ShowAccountKey)
        h.answer(CloudAnswer.Confirm)
        assertFalse(viewModel.uiState.value.isAccountKeyUnsaved)
        h.act(viewModel, CloudAction.ShowAccountKey)
        assertFalse((h.overlay as CloudOverlay.ShowKey).isUnsaved)
    }

    // The two steps of the kit

    /** Content from outside is what the user wants to see now: nothing may ask for sync on top of it. */
    @Test
    fun contentFromOutsideEndsTheKitWithoutAskingForSync() = runTest {
        for (isAtTheCheck in listOf(false, true)) {
            val h = Harness(this, FakeSnippetsCloud.SIGNED_OUT)
            h.act(h.viewModel(), CloudAction.SignIn)
            h.answer(CloudAnswer.CreateAccount)
            h.answer(CloudAnswer.Confirm)
            if (isAtTheCheck) h.answer(CloudAnswer.Confirm)
            h.overlays.dismissAll()
            h.settle()
            assertNull(h.overlay)
            assertNull(h.switcher.state.value)
        }
    }

    // Without a scanner

    @Test
    fun withoutAScannerEverythingIsPasted() = runTest {
        val h = Harness(this, locked, canScan = false)
        val viewModel = h.viewModel()
        assertFalse(viewModel.uiState.value.canScan)
        h.act(viewModel, CloudAction.ContinueSetup)
        h.answer(CloudAnswer.EnterCode)
        h.answer(CloudAnswer.Text(FakeSnippetsCloud.KIT))
        assertEquals(CloudStage.READY, h.account.state.value.stage)
        h.switcher.dismiss()
        h.settle()
        assertFalse(CloudAction.ScanInvitation in viewModel.uiState.value.actions)
        h.act(viewModel, CloudAction.PasteInvitation)
        h.answer(CloudAnswer.Text(FakeSnippetsCloud.REQUEST))
        h.answer(CloudAnswer.Confirm)
        assertEquals(listOf(CloudNotice.Message(uiText(R.string.cloud_approved))), h.notices)
    }

    @Test
    fun aWrongClockIsNamed() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready(CloudKitStatus.VERIFIED))
        val viewModel = h.viewModel()
        h.refuse(CloudProblem.CLOCK_WRONG)
        h.act(viewModel, CloudAction.ReplaceKit)
        assertNull(h.overlay)
        assertEquals("Check the date and time", SourceStrings.resolve(viewModel.card!!.title))
        h.act(viewModel, CloudAction.PasteInvitation)
        h.answer(CloudAnswer.Text(FakeSnippetsCloud.REQUEST))
        h.refuse(CloudProblem.CLOCK_WRONG)
        h.answer(CloudAnswer.Confirm)
        assertEquals("device_clock_wrong", viewModel.card!!.code)
    }

    /** Nobody is signed out while sync may still use the key. */
    @Test
    fun signingOutTurnsSyncOffFirst() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready(CloudKitStatus.VERIFIED))
        val viewModel = h.viewModel()
        h.useCloud()
        h.act(viewModel, CloudAction.Disconnect)
        assertEquals(CloudOverlay.Disconnect, h.overlay)
        h.refuse(CloudProblem.KIT_UNCONFIRMED)
        h.answer(CloudAnswer.Confirm)
        assertTrue("refused before anything was changed", h.fakes.sync.status.value.isEnabled)
        assertEquals("recovery_status_unconfirmed", viewModel.card!!.code)
        h.act(viewModel, CloudAction.Disconnect)
        h.answer(CloudAnswer.Confirm)
        assertFalse(h.fakes.sync.status.value.isEnabled)
        assertEquals(CloudStage.SIGNED_OUT, h.account.state.value.stage)
        assertEquals(listOf(CloudAction.SignIn), viewModel.uiState.value.actions)
    }

    /** Nobody is locked in for ever, and nobody loses a library without having been told. */
    @Test
    fun leavingALibraryThatMayBeLostIsAskedTwice() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready().copy(hasUnsavedKit = true))
        val viewModel = h.viewModel()
        h.useCloud()
        h.act(viewModel, CloudAction.Disconnect)
        h.refuse(CloudProblem.KIT_NOT_SAVED)
        h.answer(CloudAnswer.Confirm)
        assertEquals(CloudOverlay.DisconnectAnyway(CloudProblem.KIT_NOT_SAVED, FakeSnippetsCloud.LIBRARY.displayId), h.overlay)
        h.answer(CloudAnswer.Dismiss)
        assertTrue(h.fakes.sync.status.value.isEnabled)
        assertEquals(CloudStage.READY, h.account.state.value.stage)
        assertEquals("Save the recovery kit first", SourceStrings.resolve(viewModel.card!!.title))
        assertEquals(CloudCardAction.SaveKit, viewModel.card!!.action)

        h.act(viewModel, CloudAction.Disconnect)
        h.refuse(CloudProblem.KIT_NOT_SAVED)
        h.answer(CloudAnswer.Confirm)
        h.answer(CloudAnswer.Confirm)
        assertEquals(CloudStage.SIGNED_OUT, h.account.state.value.stage)
        assertTrue(h.account.hasAcceptedLoss)
        assertFalse(h.fakes.sync.status.value.isEnabled)
    }

    /** A device that was let in with the key alone. It may be the last one, and it can make a kit. */
    @Test
    fun aDeviceWithoutAnyKitIsAskedTwiceAndCanMakeOne() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready())
        val viewModel = h.viewModel()
        h.act(viewModel, CloudAction.Disconnect)
        h.refuse(CloudProblem.KIT_NOT_SAVED)
        h.answer(CloudAnswer.Confirm)
        assertEquals(CloudOverlay.DisconnectAnyway(CloudProblem.KIT_NOT_SAVED, FakeSnippetsCloud.LIBRARY.displayId, hasKit = false), h.overlay)
        h.answer(CloudAnswer.Dismiss)
        assertEquals("Save a recovery kit first", SourceStrings.resolve(viewModel.card!!.title))
        assertEquals(CloudCardAction.SaveFirstKit, viewModel.card!!.action)
        viewModel.onCardAction(CloudCardAction.SaveFirstKit)
        h.settle()
        assertTrue(h.overlay is CloudOverlay.ShowKit)
    }

    @Test
    fun aLibraryWhoseSetupWasCutShortIsFinishedFromTheCard() = runTest {
        val other = FakeSnippetsCloud.OTHER_LIBRARY
        val h = Harness(this, FakeSnippetsCloud.ready().copy(unfinishedLibraries = listOf(CloudUnfinishedLibrary(other.id, other.displayId))))
        val viewModel = h.viewModel()
        fun refused() {
            h.act(viewModel, CloudAction.Disconnect)
            h.refuse(CloudProblem.LIBRARY_UNFINISHED)
            h.answer(CloudAnswer.Confirm)
            assertEquals(CloudOverlay.DisconnectAnyway(CloudProblem.LIBRARY_UNFINISHED, other.displayId), h.overlay)
            h.answer(CloudAnswer.Dismiss)
            assertEquals(CloudCardAction.FinishLibrary, viewModel.card!!.action)
            viewModel.onCardAction(CloudCardAction.FinishLibrary)
            h.settle()
        }
        refused()
        assertTrue(SourceStrings.resolve(viewModel.card!!.message).startsWith("Library ${other.displayId} belongs to another account."))
        h.account.libraries = listOf(FakeSnippetsCloud.LIBRARY, other)
        refused()
        assertEquals(other, h.account.state.value.library)
    }

    /** The upload of a new kit whose answer was lost: the row of the kit goes on with it. */
    @Test
    fun aReplacementThatWasCutShortGoesOnWithTheSameRow() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready(CloudKitStatus.REPLACEMENT_NOT_SAVED).copy(hasUnsavedKit = true))
        val viewModel = h.viewModel()
        h.refuse(CloudProblem.KIT_UNCONFIRMED)
        h.act(viewModel, CloudAction.SaveKit)
        assertTrue(h.overlay is CloudOverlay.ShowKit)
        h.answer(CloudAnswer.Confirm)
        h.refuse(CloudProblem.KIT_CHANGED)
        h.answer(CloudAnswer.Text(FakeSnippetsCloud.KIT.takeLast(8)))
        assertNull(h.overlay)
        assertEquals(CloudCardAction.ReplaceKit, viewModel.card!!.action)
        viewModel.onCardAction(CloudCardAction.ReplaceKit)
        h.settle()
        assertTrue(h.overlay is CloudOverlay.ShowKit)
    }

    // What is left from before

    @Test
    fun anInterruptedSetupIsTakenUpAgain() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready().copy(stage = CloudStage.SETUP_UNFINISHED))
        val viewModel = h.viewModel()
        assertEquals(CloudOverlay.Interrupted, h.overlay)
        h.answer(CloudAnswer.Dismiss)
        assertEquals(CloudAction.ResumeSetup, viewModel.uiState.value.actions.first())
        h.act(viewModel, CloudAction.ResumeSetup)
        assertEquals(CloudStage.READY, h.account.state.value.stage)
        assertTrue(h.switcher.state.value is SwitchState.Confirm)
    }

    @Test
    fun aHalfDoneSignOutAndAnUnreadableSignInHaveOneWayOnly() = runTest {
        val h = Harness(this, CloudAccountState(CloudStage.SIGN_OUT_UNFINISHED))
        val viewModel = h.viewModel()
        assertEquals(emptyList<CloudAction>(), viewModel.uiState.value.actions)
        assertEquals(CloudCardAction.RetryCleanup, viewModel.card!!.action)
        assertEquals(CloudMaintenance.RetrySignOut, CloudMaintenance.of(h.account.state.value))
        viewModel.onCardAction(CloudCardAction.RetryCleanup)
        h.settle()
        assertEquals(CloudStage.SIGNED_OUT, h.account.state.value.stage)

        h.account.setState(CloudAccountState(CloudStage.UNREADABLE))
        h.settle()
        assertEquals(emptyList<CloudAction>(), viewModel.uiState.value.actions)
        assertEquals(CloudMaintenance.Reset, CloudMaintenance.of(h.account.state.value))
        viewModel.onCardAction(viewModel.card!!.action!!)
        h.settle()
        h.refuse(CloudProblem.STORAGE_UNAVAILABLE)
        h.answer(CloudAnswer.Confirm)
        assertEquals(CloudOverlay.ResetFailed, h.overlay)
        h.answer(CloudAnswer.Dismiss)
        viewModel.onCardAction(CloudCardAction.Reset)
        h.settle()
        h.answer(CloudAnswer.Confirm)
        assertEquals(CloudStage.SIGNED_OUT, h.account.state.value.stage)
    }

    @Test
    fun aSignInTheServerEndedIsContinued() = runTest {
        val h = Harness(this, FakeSnippetsCloud.ready().copy(isSignInEnded = true))
        val viewModel = h.viewModel()
        assertEquals("Account needs review", SourceStrings.resolve(viewModel.uiState.value.account.title))
        assertEquals(CloudCardAction.ContinueSignIn, viewModel.card!!.action)
        viewModel.onCardAction(CloudCardAction.ContinueSignIn)
        h.settle()
        assertTrue(h.overlay is CloudOverlay.Choose)
    }

    /** Every problem the account can have is said in full words, and without what only a build knows. */
    @Test
    fun everyProblemHasItsCard() {
        for (problem in CloudProblem.entries) {
            for (origin in CloudFailureUi.Origin.entries) {
                val card = CloudText.card(problem, FakeSnippetsCloud.ready(), origin, retryAfterSeconds = 3)
                assertEquals(problem.code, card.code)
                assertTrue(SourceStrings.resolve(card.title).isNotEmpty() && SourceStrings.resolve(card.message).isNotEmpty())
            }
            assertTrue(SourceStrings[CloudText.signInProblem(problem)].isNotEmpty())
        }
    }
}
