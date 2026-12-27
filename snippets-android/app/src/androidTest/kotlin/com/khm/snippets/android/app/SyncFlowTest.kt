package com.khm.snippets.android.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.data.DeletionReview
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.fake.FakeGitLibrarySetup
import com.khm.snippets.android.data.fake.FakeGitLibrarySetup.Branch
import com.khm.snippets.android.data.fake.FakeICloudLinking
import com.khm.snippets.android.data.fake.GitCall
import com.khm.snippets.android.feature.git.GitTags
import com.khm.snippets.android.feature.icloud.ICloudTags
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.settings.SettingsTags
import com.khm.snippets.android.feature.sync.SyncTags
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.core.git.GitSetupFailure
import com.khm.snippets.core.git.GitSetupForm
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The Sync pane, Review, Git and iCloud screens on the fakes: phone, tablet, process death, TalkBack semantics. */
@RunWith(AndroidJUnit4::class)
class SyncFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule)
    private val git = SyncProvider.Git("github.com/me/library", "main")

    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)

    private fun tap(tag: String) {
        app.waitFor(tag)
        try {
            node(tag).performScrollTo()
        } catch (_: AssertionError) {
            // Not in a scrolling container.
        }
        node(tag).performClick()
    }

    /**
     * [tap] after typing: the control itself, not a place on the screen, because the keyboard comes
     * when it likes and moves the button away.
     */
    private fun press(tag: String) {
        app.waitFor(hasTestTag(tag) and isEnabled())
        try {
            node(tag).performScrollTo()
        } catch (_: AssertionError) {
            // Not in a scrolling container.
        }
        node(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun type(tag: String, text: String) {
        app.waitFor(tag)
        rule.onNodeWithTag(tag).performTextReplacement(text)
    }

    private fun openSync() {
        app.waitFor(LibraryTags.SCREEN)
        rule.runOnIdle { app.container.shortcuts.dispatch(AppShortcut.Settings) }
        app.waitFor(SettingsTags.SCREEN)
        tap(TestTags.settingsRow("sync"))
        app.waitFor(SyncTags.SCREEN)
    }

    private fun openGit() {
        openSync()
        tap(TestTags.settingsRow("provider"))
        app.waitFor(GitTags.SCREEN)
    }

    private fun halted() = SyncStatus(
        isEnabled = true, provider = git, state = SyncState.Halted(SyncHaltReason.MassDeletion, DeletionReview(8, 12, 4, 5)), hasFetchedLibrary = true,
        recoveryAction = SyncRecoveryAction.ApplyRemoteDeletions,
    )

    @Test
    fun theLibrarysCardLeadsThroughTheReviewToSync() {
        app.start { fakes.sync.setStatus(halted()) }
        tap(TestTags.LIBRARY_SYNC_CARD_ACTION)
        app.waitFor(TestTags.REVIEW_SCREEN)
        // The library stays below the review, which is a window of its own.
        app.waitFor(LibraryTags.SCREEN)
        node(TestTags.REVIEW_HEADING).assertTextEquals("Apply These Deletions?")
        tap(TestTags.REVIEW_DISMISS)
        app.waitUntilGone(TestTags.REVIEW_SCREEN)
        assertEquals(emptyList<SyncRecoveryAction>(), app.container.fakes.sync.performedRecoveries)
        tap(TestTags.LIBRARY_SYNC_CARD_ACTION)
        tap(TestTags.REVIEW_CONFIRM)
        app.waitUntilGone(TestTags.REVIEW_SCREEN)
        app.waitUntilGone(TestTags.LIBRARY_SYNC_CARD)
        assertEquals(listOf(SyncRecoveryAction.ApplyRemoteDeletions), app.container.fakes.sync.performedRecoveries)
    }

    @Test
    fun theReviewIsADialogOverBothPanesOnATablet() {
        app.size = AppHarness.TABLET
        app.start { fakes.sync.setStatus(halted()) }
        openSync()
        tap(TestTags.settingsRow("recovery"))
        app.waitFor(TestTags.REVIEW_SCREEN)
        app.waitFor(SettingsTags.SCREEN)
        app.waitFor(SyncTags.SCREEN)
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        app.waitUntilGone(TestTags.REVIEW_SCREEN)
        node(SyncTags.SCREEN).assertIsDisplayed()
        node(SettingsTags.SCREEN).assertIsDisplayed()
    }

    @Test
    fun creatingALibraryAndSwitchingToIt() {
        app.start()
        openGit()
        type(GitTags.REPOSITORY, "https://github.com/me/library")
        type(GitTags.TOKEN, "fictional-token")
        press(GitTags.CONNECT)
        app.waitFor(GitTags.DIALOG_MODE)
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(GitTags.CODE_SHOW)
        node(TestTags.SECRET_CODE).assertTextEquals(FakeGitLibrarySetup.CODE)
        // Back asks, and going back keeps the code.
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        app.waitFor(TestTags.DIALOG_SECRET_LEAVE)
        tap(TestTags.DIALOG_DISMISS)
        app.waitUntilGone(TestTags.DIALOG_SECRET_LEAVE)
        tap(TestTags.SECRET_COPY)
        app.waitFor(TestTags.SECRET_COPIED)
        assertEquals(FakeGitLibrarySetup.CODE, app.clipboardText())
        tap(TestTags.SECRET_DONE)
        app.waitFor(SyncTags.DIALOG_SWITCH)
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(GitTags.ROW_REPLACE_KEYS)
        tap(TestTags.TOPBAR_BACK)
        app.waitFor(SyncTags.SCREEN)
        rule.onNodeWithTag(TestTags.settingsRow("sync-enabled")).assertIsOn()
        node(TestTags.settingsRow("provider") + TestTags.Settings.DETAIL).assertTextEquals("Git · github.com/me/library")
        app.clearClipboard()
    }

    @Test
    fun whileAStepRunsNeitherPaneCanBeLeft() {
        val gate = CompletableDeferred<Unit>()
        app.size = AppHarness.TABLET
        app.start { fakes.git.before = { if (it == GitCall.Inspect) gate.await() } }
        openGit()
        // Not typed: the phone's keyboard is taller than the tablet this window is made to be.
        rule.runOnIdle { app.container.gitFlow.connect(GitSetupForm("https://github.com/me/library")) }
        app.waitFor(TestTags.progressStep(1))
        rule.onNodeWithTag(GitTags.CONNECT).assertIsNotEnabled()
        tap(TestTags.settingsRow("about"))
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        node(GitTags.SCREEN).assertIsDisplayed()
        // Turned to a phone in the middle of it.
        rule.runOnIdle { app.size = AppHarness.PHONE }
        app.waitUntilGone(SettingsTags.SCREEN)
        rule.onNodeWithTag(TestTags.TOPBAR_BACK).assertIsNotEnabled()
        gate.complete(Unit)
        app.waitFor(GitTags.DIALOG_MODE)
    }

    @Test
    fun processDeathKeepsTheFormWithoutTheTokenAndNoTypedCode() {
        val tester = StateRestorationTester(rule)
        app.prepare { fakes.git.branches["main"] = Branch.Library() }
        tester.setContent { RestorableOwner { app.App() } }
        openGit()
        type(GitTags.REPOSITORY, "https://github.com/me/library")
        type(GitTags.TOKEN, "fictional-token")
        press(GitTags.CONNECT)
        type(GitTags.CODE_ENTRY_FIELD, "7K2M")

        tester.emulateSavedInstanceStateRestore()

        // The process still lives here, so its question is still open, but what was typed has gone.
        app.waitFor(GitTags.CODE_ENTRY_FIELD)
        assertEquals("", editable(GitTags.CODE_ENTRY_FIELD))
        tap(TestTags.TOPBAR_CLOSE)
        app.waitFor(hasTestTag(GitTags.STATUS) and hasText("Not connected. This device needs the library’s recovery code."))
        assertEquals("https://github.com/me/library", editable(GitTags.REPOSITORY))
        assertEquals("", editable(GitTags.TOKEN))
    }

    private fun editable(tag: String): String? = rule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

    @Test
    fun iCloudIsLinkedWithTheCodeOfAnAppleDevice() {
        app.start(offer = SyncOffer(hasICloud = true, hasSnippetsCloud = false))
        openSync()
        rule.onNodeWithTag(TestTags.settingsRow("sync-enabled")).assertIsOff().performClick()
        tap(SyncTags.option("icloud"))
        tap(ICloudTags.SIGN_IN)
        // No browser in this test: the address comes from the fake.
        rule.waitUntil(15_000) { app.container.iCloudFlow!!.state.value.isBrowserOpen }
        rule.runOnIdle { app.container.iCloudFlow!!.onCallback(FakeICloudLinking.CALLBACK) }
        app.waitFor(hasTestTag(ICloudTags.STATUS_AREA) and isFocused())
        type(ICloudTags.CODE_FIELD, FakeICloudLinking.CODE)
        press(ICloudTags.CODE_SUBMIT)
        app.waitFor(SyncTags.DIALOG_SWITCH)
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(ICloudTags.SYNC_NOW)
        assertTrue(app.container.sync.status.value.isActive(SyncProviderKind.ICloud))
        // What is done needs no list any more: the page says that it is linked.
        rule.onNodeWithTag(TestTags.progressStep(1), useUnmergedTree = true).assertDoesNotExist()
        node(ICloudTags.SUMMARY_STATE).assertTextEquals("Linked with your Apple devices.")
        tap(ICloudTags.UNLINK)
        app.waitFor(ICloudTags.DIALOG_UNLINK)
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(ICloudTags.SIGN_IN)
        assertEquals(ICloudState.NotLinked(), app.container.fakes.iCloud.state.value)
    }

    private fun textOf(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)?.map { it.text }

    @Test
    fun theLinkedICloudPageKeepsItsWarningAndEveryAction() {
        app.start(offer = SyncOffer(hasICloud = true, hasSnippetsCloud = false)) {
            fakes.iCloud.setState(ICloudState.Linked(hasVault = false, needsSignIn = true))
            fakes.sync.setStatus(
                SyncStatus(true, SyncProvider.ICloud, SyncState.NeedsAuthentication(SyncFailureCode("icloud_sign_in")), hasFetchedLibrary = true),
            )
        }
        openSync()
        tap(TestTags.settingsRow("provider"))
        app.waitFor(SyncTags.option("icloud"))
        // Name and one line; the current one is the one that is selected.
        assertEquals(listOf("iCloud…", "Sign in again"), textOf(SyncTags.option("icloud")))
        rule.onNodeWithTag(SyncTags.option("icloud")).assertIsSelected()
        rule.onNodeWithTag(SyncTags.option("git")).assertIsNotSelected()
        tap(SyncTags.option("icloud"))
        app.waitFor(ICloudTags.SUMMARY)
        node(ICloudTags.SUMMARY_VAULT)
            .assertTextEquals("This device can’t open secure snippets from your Apple devices. If you have some there, link again with a new code.")
        rule.onNodeWithTag(ICloudTags.SIGN_IN_AGAIN).assertIsEnabled()
        for (tag in listOf(ICloudTags.SYNC_NOW, ICloudTags.RELINK, ICloudTags.UNLINK)) rule.onNodeWithTag(tag).performScrollTo().assertHasClickAction()
        // The ended sign-in is said once, in the card, and renewed by the one filled button.
        val card = TestTags.problem(ICloudTags.AREA, "sign_in_required")
        rule.onNodeWithTag(card + TestTags.Problem.MESSAGE).performScrollTo()
            .assertTextEquals("Apple ended your sign-in. Your changes are kept on this device until you sign in again.").assertIsDisplayed()
        rule.onNodeWithTag(card + TestTags.Problem.ACTION).assertDoesNotExist()
        node(ICloudTags.SUMMARY_SYNC).assertDoesNotExist()
        rule.runOnIdle {
            app.container.fakes.sync.setStatus(SyncStatus(true, SyncProvider.ICloud, SyncState.Idle(null), hasFetchedLibrary = true))
            app.container.fakes.iCloud.setState(ICloudState.Linked(hasVault = true))
        }
        app.waitFor(ICloudTags.SUMMARY_SYNC)
        rule.onNodeWithTag(card).assertDoesNotExist()
        app.waitFor(hasTestTag(ICloudTags.SUMMARY_VAULT) and hasText("Secure snippets are ready on this device."))
    }

    @Test
    fun aScannedCodeOpensTheICloudScreenAndWithoutICloudNothing() {
        app.start(offer = SyncOffer(hasICloud = true, hasSnippetsCloud = false)) { fakes.iCloud.setState(ICloudState.NotLinked(isSignedIn = true)) }
        app.waitFor(LibraryTags.SCREEN)
        rule.runOnIdle { app.container.incoming.offer(IncomingRequest.ICloudLinkCode(FakeICloudLinking.CODE)) }
        app.waitFor(ICloudTags.CODE_FIELD)
        assertEquals(FakeICloudLinking.CODE.replace("-", ""), editable(ICloudTags.CODE_FIELD)?.replace("-", ""))
        assertTrue("it never submits itself", app.container.fakes.iCloud.state.value is ICloudState.NotLinked)
    }

    @Test
    fun aScreenReaderHearsStepsOutcomesAndProblems() {
        app.start {
            fakes.git.saved = null
            fakes.git.fail(GitCall.Inspect, GitSetupFailure.Unreachable())
        }
        openGit()
        type(GitTags.REPOSITORY, "https://github.com/me/library")
        type(GitTags.TOKEN, "fictional-token")
        press(GitTags.CONNECT)
        val card = TestTags.problem(GitTags.AREA, "unreachable")
        app.waitFor(card)
        fun config(tag: String): SemanticsNode = rule.onNodeWithTag(tag).fetchSemanticsNode()
        assertEquals(LiveRegionMode.Assertive, config(card).config.getOrNull(SemanticsProperties.LiveRegion))
        assertEquals("failed", config(TestTags.progressStep(1)).config.getOrNull(SemanticsProperties.StateDescription))
        tap(card + TestTags.Problem.ACTION)
        app.waitFor(GitTags.DIALOG_MODE)
        tap(TestTags.DIALOG_DISMISS)
        app.waitFor(GitTags.STATUS)
        assertEquals(LiveRegionMode.Polite, config(GitTags.STATUS).config.getOrNull(SemanticsProperties.LiveRegion))
        for ((tag, caption) in listOf(GitTags.REPOSITORY to "Repository", GitTags.BRANCH to "Branch", GitTags.TOKEN to "Access Token")) {
            assertEquals(listOf(caption), config(tag).config.getOrNull(SemanticsProperties.ContentDescription))
        }
        assertEquals(listOf("Show token"), config(GitTags.TOKEN + TestTags.Field.VISIBILITY).config.getOrNull(SemanticsProperties.ContentDescription))
    }

    @Test
    fun anAttentionStateIsOnTheLibraryAndOnTheGitScreen() {
        app.start {
            fakes.sync.setStatus(SyncStatus(isEnabled = true, provider = git, state = SyncState.NeedsAuthentication(SyncFailureCode("git_http_401")), hasFetchedLibrary = true))
        }
        app.waitFor(TestTags.LIBRARY_SYNC_CARD)
        tap(TestTags.LIBRARY_SYNC_CARD_ACTION)
        app.waitFor(SyncTags.SCREEN)
        node(TestTags.settingsRow("status") + TestTags.Settings.DETAIL)
            .assertTextEquals("Git needs attention: The Git host didn’t accept the access token. It may have expired; enter a new one in Sync settings.")
    }

    @Test
    fun theTokenHelpFollowsTheHost() {
        app.start { fakes.git.saved = null }
        openGit()
        IntentTrap().use { trap ->
            type(GitTags.REPOSITORY, "https://github.com/me/library")
            app.waitFor(hasText("Use a fine-grained token limited to this repository, with Contents: Read and write."))
            app.waitFor(hasText("Create a Token on github.com…"))
            press(GitTags.TOKEN_LINK)
            rule.waitUntil(15_000) { trap.intents.lastOrNull()?.data?.host == "github.com" }
            type(GitTags.REPOSITORY, "https://gitlab.com/me/library")
            app.waitFor(hasText("Create a Token on gitlab.com…"))
            type(GitTags.REPOSITORY, "https://git.example.com/me/library")
            app.waitFor(hasText("Use a token that can read and write this repository. On Gitea and Forgejo: write:repository."))
        }
    }

    @Test
    fun theDeviceKeyIsCopiedSharedAndTakenToTheHost() {
        app.start { fakes.git.saved = null }
        app.clearClipboard()
        openGit()
        type(GitTags.REPOSITORY, "git@github.com:me/library.git")
        app.waitFor(GitTags.SSH_PUBLIC_KEY)
        val key = app.container.fakes.git.publicKey
        press(GitTags.SSH_COPY)
        rule.waitUntil(15_000) { app.clipboardText() == key }
        IntentTrap().use { trap ->
            press(GitTags.SSH_SHARE)
            rule.waitUntil(15_000) { trap.shared()?.getStringExtra(android.content.Intent.EXTRA_TEXT) == key }
            tap(GitTags.SSH_DEPLOY_LINK)
            rule.waitUntil(15_000) { trap.intents.lastOrNull()?.data?.toString()?.startsWith("https://github.com/me/library/settings/keys") == true }
        }
    }
}
