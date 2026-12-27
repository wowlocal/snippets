package com.khm.snippets.android.app

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.window.DialogWindowProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.ThemePreference
import com.khm.snippets.android.data.fake.FakeSnippetsCloud
import com.khm.snippets.android.feature.cloud.CloudAction
import com.khm.snippets.android.feature.cloud.CloudTags
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.settings.SettingsTags
import com.khm.snippets.android.feature.sync.SyncTags
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.platform.QrScan
import com.khm.snippets.android.platform.QrScanner
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.core.cloud.CloudAccountFailure
import com.khm.snippets.core.cloud.CloudAccountState
import com.khm.snippets.core.cloud.CloudKitStatus
import com.khm.snippets.core.cloud.CloudProblem
import com.khm.snippets.core.cloud.CloudStage
import com.khm.snippets.core.cloud.CloudUnfinishedLibrary
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** The Snippets Cloud screens on the fakes: every step, its look in light and dark, and what a screen reader gets. */
@RunWith(AndroidJUnit4::class)
class CloudFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule).apply { hasKeyboard = false }
    private val cloud get() = app.container.fakes.snippetsCloud
    private val withCloud = SyncOffer(hasICloud = false, hasSnippetsCloud = true)

    private fun start(
        state: CloudAccountState = FakeSnippetsCloud.SIGNED_OUT,
        theme: ThemePreference = ThemePreference.Light,
        scanner: QrScanner? = QrScanner { QrScan.Unavailable },
    ) = app.start(offer = withCloud, scanner = scanner) {
        fakes.snippetsCloud.setState(state)
        runBlocking { settings.setTheme(theme) }
    }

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

    private fun tap(action: CloudAction) = tap(CloudTags.action(action.key))

    private fun type(tag: String, text: String) {
        app.waitFor(tag)
        rule.onNodeWithTag(tag).performTextReplacement(text)
    }

    private fun waitForError(tag: String) = app.waitFor(hasTestTag(tag) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Error))

    private fun openSync() {
        app.waitFor(LibraryTags.SCREEN)
        rule.runOnIdle { app.container.shortcuts.dispatch(AppShortcut.Settings) }
        app.waitFor(SettingsTags.SCREEN)
        tap(TestTags.settingsRow("sync"))
        app.waitFor(SyncTags.SCREEN)
    }

    private fun openCloud() {
        openSync()
        tap(TestTags.settingsRow("provider"))
        tap(SyncTags.option("cloud"))
        app.waitFor(CloudTags.SCREEN)
    }

    private fun refuse(problem: CloudProblem, retryAfter: Int? = null) = rule.runOnIdle { cloud.nextFailure = CloudAccountFailure(problem, retryAfter) }

    private fun show(state: CloudAccountState) = rule.runOnIdle { cloud.setState(state) }

    private fun card(problem: CloudProblem) = TestTags.problem(CloudTags.AREA, problem.code)

    private fun isWindowSecure() = rule.runOnIdle { rule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }

    private var shots: String? = null
    private var shotNumber = 0

    /** For visual review, of the topmost window. Not a photo of the screen, which would be black where a secret is. */
    private fun shot(name: String) {
        val folder = shots ?: return
        rule.waitForIdle()
        shotNumber += 1
        val dialog = rule.onAllNodes(isRoot()).fetchSemanticsNodes().mapNotNull { root ->
            generateSequence<Any>((root.root as ViewRootForTest).view) { (it as? View)?.parent }.filterIsInstance<DialogWindowProvider>().firstOrNull()
        }.lastOrNull()
        val bitmap = copyOf(dialog?.window ?: rule.activity.window)
        val directory = File(app.context.getExternalFilesDir(null), "screenshots/cloud-$folder").apply { mkdirs() }
        File(directory, "%02d-$name.png".format(shotNumber)).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun copyOf(window: Window): Bitmap {
        val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
        val result = CompletableFuture<Int>()
        PixelCopy.request(window, bitmap, result::complete, Handler(Looper.getMainLooper()))
        assertEquals(PixelCopy.SUCCESS, result.get(5, TimeUnit.SECONDS))
        return bitmap
    }

    /** Every screen, sheet and dialog, in the order in which a user can meet them. */
    private fun tour() {
        openCloud()
        shot("signed-out")
        tap(CloudAction.SignIn)
        app.waitFor(CloudTags.SIGN_IN_USE_DEVICE)
        shot("choose")
        tap(CloudTags.SIGN_IN_USE_KEY)
        app.waitFor(CloudTags.SIGN_IN_KEY_FIELD)
        shot("key-empty")
        type(CloudTags.SIGN_IN_KEY_FIELD, "7K2M".repeat(7))
        tap(CloudTags.SIGN_IN_SUBMIT)
        waitForError(CloudTags.SIGN_IN_KEY_FIELD)
        shot("key-refused")
        tap(CloudTags.SIGN_IN_BACK)
        tap(CloudTags.SIGN_IN_USE_DEVICE)
        app.waitFor(CloudTags.SIGN_IN_QR)
        shot("sign-in-request")
        tap(CloudTags.SIGN_IN_BACK)

        tap(CloudTags.SIGN_IN_CREATE)
        app.waitFor(TestTags.SECRET_CODE)
        assertTrue(isWindowSecure())
        shot("save-account-key")
        tap(TestTags.SECRET_DONE)
        app.waitFor(CloudTags.KIT_QR)
        shot("recovery-kit")
        node(CloudTags.KIT + TestTags.SECRET_WARNING_SUFFIX).performScrollTo()
        shot("recovery-kit-end")
        tap(TestTags.SECRET_DONE)
        type(CloudTags.KIT_CHECK_FIELD, "WRNGWRNG")
        tap(CloudTags.KIT_CHECK_SUBMIT)
        waitForError(CloudTags.KIT_CHECK_FIELD)
        shot("kit-check")
        type(CloudTags.KIT_CHECK_FIELD, FakeSnippetsCloud.KIT.takeLast(8))
        tap(CloudTags.KIT_CHECK_SUBMIT)
        app.waitFor(SyncTags.DIALOG_SWITCH)
        shot("switch")
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.action(CloudAction.SyncNow.key))
        shot("connected")
        node(CloudTags.action(CloudAction.Disconnect.key)).performScrollTo()
        shot("connected-actions")

        tap(CloudAction.ShowAccountKey)
        app.waitFor(TestTags.SECRET_CODE)
        shot("account-key")
        tap(TestTags.SECRET_CLOSE)
        app.waitUntilGone(TestTags.SECRET_CODE)
        show(cloud.state.value.copy(isAccountKeyUnsaved = true))
        tap(CloudAction.ShowAccountKey)
        app.waitFor(TestTags.SECRET_CODE)
        shot("account-key-unsaved")
        tap(TestTags.SECRET_DONE)
        tap(CloudAction.ScanInvitation)
        app.waitFor(TestTags.DIALOG_ERROR)
        shot("no-camera")
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.PASTE)
        type(CloudTags.PASTE_FIELD, FakeSnippetsCloud.REQUEST)
        shot("paste-request")
        tap(CloudTags.PASTE_SUBMIT)
        app.waitFor(CloudTags.DIALOG_APPROVE)
        shot("approve")
        tap(TestTags.DIALOG_DISMISS)

        rule.runOnIdle { cloud.libraries = listOf(FakeSnippetsCloud.LIBRARY, FakeSnippetsCloud.OTHER_LIBRARY, FakeSnippetsCloud.READ_ONLY_LIBRARY) }
        tap(CloudAction.ChangeLibrary)
        app.waitFor(CloudTags.library(2))
        rule.onNodeWithTag(TestTags.DIALOG_CONFIRM).assertIsNotEnabled()
        rule.onNodeWithTag(CloudTags.library(2)).assertIsNotEnabled()
        tap(CloudTags.library(1))
        shot("library-choice")
        tap(TestTags.DIALOG_DISMISS)
        app.waitUntilGone(CloudTags.LIBRARY_CHOICE)
        show(cloud.state.value.copy(isAccountKeyUnsaved = true))
        tap(CloudAction.ChangeAccount)
        app.waitFor(CloudTags.DIALOG_CHANGE_ACCOUNT)
        shot("change-account")
        tap(TestTags.DIALOG_DISMISS)
        app.waitUntilGone(CloudTags.DIALOG_CHANGE_ACCOUNT)

        tap(CloudAction.Disconnect)
        app.waitFor(CloudTags.DIALOG_DISCONNECT)
        shot("disconnect")
        refuse(CloudProblem.KIT_NOT_SAVED)
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.DIALOG_DISCONNECT_ANYWAY)
        app.waitFor(hasTestTag(TestTags.DIALOG_CONFIRM) and isEnabled())
        shot("disconnect-anyway")
        tap(TestTags.DIALOG_DISMISS)
        app.waitFor(card(CloudProblem.KIT_NOT_SAVED))
        node(card(CloudProblem.KIT_NOT_SAVED)).performScrollTo()
        shot("card-kit-not-saved")
        val withKit = cloud.state.value
        show(withKit.copy(kit = CloudKitStatus.NOT_SAVED, hasUnsavedKit = false))
        tap(CloudAction.Disconnect)
        app.waitFor(CloudTags.DIALOG_DISCONNECT)
        refuse(CloudProblem.KIT_NOT_SAVED)
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.DIALOG_DISCONNECT_ANYWAY)
        app.waitFor(hasTestTag(TestTags.DIALOG_CONFIRM) and isEnabled())
        shot("disconnect-anyway-no-kit")
        tap(TestTags.DIALOG_DISMISS)
        app.waitFor(card(CloudProblem.KIT_NOT_SAVED))
        node(card(CloudProblem.KIT_NOT_SAVED)).performScrollTo()
        shot("card-no-kit")
        show(withKit)
        tap(CloudAction.Disconnect)
        app.waitFor(CloudTags.DIALOG_DISCONNECT)
        rule.runOnIdle { cloud.nextFailure = CloudAccountFailure(CloudProblem.KIT_CHANGED, isLibraryGone = true) }
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.DIALOG_DISCONNECT_ANYWAY)
        app.waitFor(hasTestTag(TestTags.DIALOG_CONFIRM) and isEnabled())
        shot("disconnect-anyway-gone")
        tap(TestTags.DIALOG_DISMISS)
        app.waitFor(TestTags.problem(CloudTags.AREA, "library_gone"))
        node(TestTags.problem(CloudTags.AREA, "library_gone")).performScrollTo()
        shot("card-library-gone")
        tap(CloudAction.Disconnect)
        app.waitFor(CloudTags.DIALOG_DISCONNECT)
        rule.runOnIdle { cloud.nextFailure = CloudAccountFailure(CloudProblem.KIT_UNCONFIRMED, isAccountRefused = true) }
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.DIALOG_DISCONNECT_ANYWAY)
        app.waitFor(hasTestTag(TestTags.DIALOG_CONFIRM) and isEnabled())
        shot("disconnect-anyway-refused")
        tap(TestTags.DIALOG_DISMISS)
        app.waitFor(TestTags.problem(CloudTags.AREA, "account_refused"))
        node(TestTags.problem(CloudTags.AREA, "account_refused")).performScrollTo()
        shot("card-account-refused")
        refuse(CloudProblem.CLOCK_WRONG)
        tap(CloudAction.ReplaceKit)
        app.waitFor(card(CloudProblem.CLOCK_WRONG))
        node(card(CloudProblem.CLOCK_WRONG)).performScrollTo()
        shot("card-clock")

        show(FakeSnippetsCloud.ready().copy(stage = CloudStage.KEY_REQUIRED))
        app.waitFor(CloudTags.action(CloudAction.ContinueSetup.key))
        shot("key-required")
        tap(CloudAction.ContinueSetup)
        app.waitFor(CloudTags.UNLOCK_NEITHER)
        shot("unlock")
        tap(CloudTags.UNLOCK_NEITHER)
        app.waitFor(CloudTags.DIALOG_NEITHER)
        shot("neither")
        tap(TestTags.DIALOG_DISMISS)
        app.waitUntilGone(CloudTags.DIALOG_NEITHER)
        tap(CloudAction.ContinueSetup)
        tap(CloudTags.UNLOCK_DEVICE)
        app.waitFor(CloudTags.PAIR_QR)
        shot("pairing")
        node(CloudTags.PAIR_COPY).assertIsDisplayed()
        val button = node(CloudTags.PAIR_CHECK).assertIsDisplayed().fetchSemanticsNode().size
        assertTrue("squeezed: $button", button.width > button.height)
        tap(CloudTags.PAIR_CANCEL)
        app.waitUntilGone(CloudTags.PAIR)
        tap(CloudAction.ContinueSetup)
        tap(CloudTags.UNLOCK_CODE)
        type(CloudTags.KIT_ENTRY_FIELD, "7K2M".repeat(13))
        tap(CloudTags.KIT_ENTRY_SUBMIT)
        app.waitFor(card(CloudProblem.KEY_NOT_VERIFIED))
        shot("kit-entry-refused")
        tap(CloudTags.KIT_ENTRY_VISIBILITY)
        shot("kit-entry-shown")
        tap(TestTags.TOPBAR_CLOSE)
        app.waitUntilGone(CloudTags.KIT_ENTRY)

        show(CloudAccountState(CloudStage.UNREADABLE))
        app.waitFor(card(CloudProblem.CREDENTIALS_UNREADABLE))
        shot("unreadable")
        tap(card(CloudProblem.CREDENTIALS_UNREADABLE) + TestTags.Problem.ACTION)
        app.waitFor(CloudTags.DIALOG_RESET)
        shot("reset")
        tap(TestTags.DIALOG_DISMISS)
    }

    @Test
    fun everyScreenInLight() {
        shots = "light"
        start()
        tour()
    }

    @Test
    fun everyScreenInDark() {
        shots = "dark"
        start(theme = ThemePreference.Dark)
        tour()
    }

    /** The account screen in large text. Windows of their own have the size of the device: for them set its font size to 200 %. */
    @Test
    fun everyScreenInLargeText() {
        shots = "large"
        app.fontScale = 2f
        start()
        tour()
    }

    /** Dialogs float only on a device that is large itself. */
    @Test
    fun everyScreenInTwoPanes() {
        shots = "two-panes"
        app.size = AppHarness.TABLET
        start()
        tour()
        node(SettingsTags.SCREEN).assertIsDisplayed()
        node(CloudTags.SCREEN).assertIsDisplayed()
    }

    /** The defaults of a build: no row in the chooser, which is not even asked, no route and nothing behind it. */
    @Test
    fun withoutSnippetsCloudThereIsNothingOfIt() {
        app.start()
        assertNull(app.container.snippetsCloud)
        assertNull(app.container.cloudFlow)
        openSync()
        rule.onNodeWithTag(TestTags.settingsRow("sync-enabled")).assertIsOff()
        rule.onNodeWithTag(TestTags.settingsRow("provider")).assertExists()
        assertTrue(rule.onAllNodes(hasTestTag(SyncTags.option("cloud"))).fetchSemanticsNodes().isEmpty())
        assertFalse(SyncProviderKind.SnippetsCloud in app.container.offer)
    }

    @Test
    fun processDeathForgetsWhatWasTyped() {
        val tester = StateRestorationTester(rule)
        app.prepare(offer = withCloud) { fakes.snippetsCloud.setState(FakeSnippetsCloud.ready().copy(stage = CloudStage.KEY_REQUIRED)) }
        tester.setContent { RestorableOwner { app.App() } }
        openCloud()
        tap(CloudAction.ContinueSetup)
        tap(CloudTags.UNLOCK_CODE)
        type(CloudTags.KIT_ENTRY_FIELD, "7K2M7K2M")
        tester.emulateSavedInstanceStateRestore()
        app.waitFor(CloudTags.KIT_ENTRY_FIELD)
        assertEquals("", rule.onNodeWithTag(CloudTags.KIT_ENTRY_FIELD).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
    }

    @Test
    fun aScreenReaderHearsWhatIsShownAndNoSecretByAccident() {
        start(FakeSnippetsCloud.ready().copy(stage = CloudStage.KEY_REQUIRED))
        openCloud()
        fun config(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().config
        assertEquals(LiveRegionMode.Polite, config(CloudTags.STAGE).getOrNull(SemanticsProperties.LiveRegion))
        tap(CloudAction.ContinueSetup)
        tap(CloudTags.UNLOCK_DEVICE)
        app.waitFor(CloudTags.PAIR_QR)
        assertTrue("a picture without a name", config(CloudTags.PAIR_QR).getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.isNotBlank() })
        tap(CloudTags.PAIR_CANCEL)
        app.waitUntilGone(CloudTags.PAIR)
        tap(CloudAction.ContinueSetup)
        tap(CloudTags.UNLOCK_CODE)
        type(CloudTags.KIT_ENTRY_FIELD, "7K2M".repeat(12))
        assertNotNull("read out as dots", config(CloudTags.KIT_ENTRY_FIELD).getOrNull(SemanticsProperties.Password))
        node(CloudTags.KIT_ENTRY_SUBMIT).assertExists()
        rule.onNodeWithTag(CloudTags.KIT_ENTRY_SUBMIT).assertIsNotEnabled()
        type(CloudTags.KIT_ENTRY_FIELD, "7K2M".repeat(13))
        rule.onNodeWithTag(CloudTags.KIT_ENTRY_SUBMIT).assertIsEnabled()
        tap(CloudTags.KIT_ENTRY_SUBMIT)
        app.waitFor(card(CloudProblem.KEY_NOT_VERIFIED))
        assertEquals(LiveRegionMode.Assertive, config(card(CloudProblem.KEY_NOT_VERIFIED)).getOrNull(SemanticsProperties.LiveRegion))
        assertNotNull(config(CloudTags.KIT_ENTRY_VISIBILITY).getOrNull(SemanticsActions.OnClick))
    }

    /** The last thing between a user and a lost library, and the way to finish instead. */
    @Test
    fun anUnfinishedLibraryIsNamedAndLeavingIsPossible() {
        val other = FakeSnippetsCloud.OTHER_LIBRARY
        start(FakeSnippetsCloud.ready(CloudKitStatus.VERIFIED).copy(unfinishedLibraries = listOf(CloudUnfinishedLibrary(other.id, other.displayId))))
        openCloud()
        tap(CloudAction.Disconnect)
        app.waitFor(CloudTags.DIALOG_DISCONNECT)
        refuse(CloudProblem.LIBRARY_UNFINISHED)
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.DIALOG_DISCONNECT_ANYWAY)
        tap(TestTags.DIALOG_DISMISS)
        app.waitFor(card(CloudProblem.LIBRARY_UNFINISHED))
        assertEquals(CloudStage.READY, cloud.state.value.stage)
        tap(CloudAction.Disconnect)
        app.waitFor(CloudTags.DIALOG_DISCONNECT)
        refuse(CloudProblem.LIBRARY_UNFINISHED)
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.DIALOG_DISCONNECT_ANYWAY)
        app.waitFor(hasTestTag(TestTags.DIALOG_CONFIRM) and isEnabled())
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.action(CloudAction.SignIn.key))
        assertTrue(cloud.hasAcceptedLoss)
    }

    /** The way to another library ends in the same question, and it takes no tap at first either. */
    @Test
    fun anotherLibraryAsksBeforeTheKeyGoes() {
        start(FakeSnippetsCloud.ready())
        cloud.libraries = listOf(FakeSnippetsCloud.LIBRARY, FakeSnippetsCloud.OTHER_LIBRARY)
        openCloud()
        fun choose() {
            rule.runOnIdle { cloud.nextLoss = CloudAccountFailure(CloudProblem.KIT_NOT_SAVED) }
            tap(CloudAction.ChangeLibrary)
            app.waitFor(CloudTags.library(1))
            tap(CloudTags.library(1))
        }
        choose()
        rule.onNodeWithTag(TestTags.DIALOG_CONFIRM).performTouchInput { doubleClick() }
        app.waitFor(CloudTags.DIALOG_DISCONNECT_ANYWAY)
        rule.waitForIdle()
        assertEquals(FakeSnippetsCloud.LIBRARY, cloud.state.value.library)
        app.waitFor(hasTestTag(TestTags.DIALOG_CONFIRM) and isEnabled())
        tap(TestTags.DIALOG_DISMISS)
        app.waitFor(card(CloudProblem.KIT_NOT_SAVED))
        assertEquals(FakeSnippetsCloud.LIBRARY, cloud.state.value.library)
        choose()
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.DIALOG_DISCONNECT_ANYWAY)
        app.waitFor(hasTestTag(TestTags.DIALOG_CONFIRM) and isEnabled())
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.UNLOCK_CODE)
        assertEquals(FakeSnippetsCloud.OTHER_LIBRARY, cloud.state.value.library)
    }

    private fun openDisconnectAnyway() {
        openCloud()
        tap(CloudAction.Disconnect)
        app.waitFor(CloudTags.DIALOG_DISCONNECT)
        refuse(CloudProblem.KIT_NOT_SAVED)
    }

    /** The second dialog has its button where the first one had it. Two quick taps are one answer. */
    @Test
    fun twoQuickTapsOnDisconnectDoNotAgreeToTheLoss() {
        start(FakeSnippetsCloud.ready(CloudKitStatus.VERIFIED))
        openDisconnectAnyway()
        rule.onNodeWithTag(TestTags.DIALOG_CONFIRM).performTouchInput { doubleClick() }
        app.waitFor(CloudTags.DIALOG_DISCONNECT_ANYWAY)
        rule.waitForIdle()
        assertEquals(CloudStage.READY, cloud.state.value.stage)
        assertFalse(cloud.hasAcceptedLoss)
    }

    @Test
    fun theSecondDisconnectTakesNoTapAtFirst() {
        start(FakeSnippetsCloud.ready(CloudKitStatus.VERIFIED))
        openDisconnectAnyway()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag(TestTags.DIALOG_CONFIRM).performClick()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (rule.onAllNodes(hasTestTag(CloudTags.DIALOG_DISCONNECT_ANYWAY)).fetchSemanticsNodes().isEmpty()) {
            assertTrue("no second dialog", System.nanoTime() < end)
            rule.mainClock.advanceTimeByFrame()
        }
        rule.onNodeWithTag(TestTags.DIALOG_CONFIRM).assertIsNotEnabled().performTouchInput { click() }
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag(TestTags.DIALOG_CONFIRM).assertIsNotEnabled()
        rule.onNodeWithTag(TestTags.DIALOG_DISMISS).assertIsEnabled()
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithTag(TestTags.DIALOG_CONFIRM).assertIsEnabled()
        assertEquals(CloudStage.READY, cloud.state.value.stage)
        rule.mainClock.autoAdvance = true
        tap(TestTags.DIALOG_CONFIRM)
        app.waitFor(CloudTags.action(CloudAction.SignIn.key))
    }

    /** Typing takes the error away, and the same one comes back with the next attempt. */
    @Test
    fun aSecondRefusalIsSaidToo() {
        start()
        openCloud()
        tap(CloudAction.SignIn)
        app.waitFor(CloudTags.SIGN_IN_USE_DEVICE)
        tap(CloudTags.SIGN_IN_USE_KEY)
        refuseTwice(CloudTags.SIGN_IN_KEY_FIELD, CloudTags.SIGN_IN_SUBMIT, "7K2M".repeat(7), "7K2N".repeat(7))
        tap(CloudTags.SIGN_IN_BACK)
        tap(CloudTags.SIGN_IN_CREATE)
        app.waitFor(TestTags.SECRET_CODE)
        tap(TestTags.SECRET_DONE)
        app.waitFor(CloudTags.KIT_QR)
        tap(TestTags.SECRET_DONE)
        refuseTwice(CloudTags.KIT_CHECK_FIELD, CloudTags.KIT_CHECK_SUBMIT, "WRNGWRNG", "WRNGWRNH")
    }

    private fun refuseTwice(field: String, submit: String, vararg attempts: String) = attempts.forEach { text ->
        type(field, text)
        rule.onNode(hasTestTag(field) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)).assertDoesNotExist()
        tap(submit)
        waitForError(field)
    }

    /** A build without the scanner offers nothing that needs it, and everything can be done all the same. */
    @Test
    fun withoutAScannerEverythingIsPasted() {
        shots = "no-scanner"
        start(FakeSnippetsCloud.ready().copy(stage = CloudStage.KEY_REQUIRED), scanner = null)
        openCloud()
        tap(CloudAction.ContinueSetup)
        app.waitFor(CloudTags.UNLOCK_NEITHER)
        shot("unlock")
        node(CloudTags.UNLOCK_SCAN).assertDoesNotExist()
        tap(CloudTags.UNLOCK_CODE)
        type(CloudTags.KIT_ENTRY_FIELD, FakeSnippetsCloud.KIT)
        shot("kit-entry")
        node(CloudTags.KIT_ENTRY_SCAN).assertDoesNotExist()
        tap(CloudTags.KIT_ENTRY_SUBMIT)
        app.waitFor(SyncTags.DIALOG_SWITCH)
        tap(TestTags.DIALOG_DISMISS)
        app.waitFor(CloudTags.action(CloudAction.PasteInvitation.key))
        node(CloudTags.action(CloudAction.ScanInvitation.key)).assertDoesNotExist()
        tap(CloudAction.PasteInvitation)
        type(CloudTags.PASTE_FIELD, FakeSnippetsCloud.REQUEST)
        tap(CloudTags.PASTE_SUBMIT)
        app.waitFor(CloudTags.DIALOG_APPROVE)
        tap(TestTags.DIALOG_CONFIRM)
        app.waitUntilGone(CloudTags.DIALOG_APPROVE)
        assertNull(cloud.state.value.approval)
    }
}
