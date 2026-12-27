package com.khm.snippets.android.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.fake.FakeGitLibrarySetup.Branch
import com.khm.snippets.android.data.fake.FakeSnippetsCloud
import com.khm.snippets.android.feature.cloud.CloudAction
import com.khm.snippets.android.feature.cloud.CloudTags
import com.khm.snippets.android.feature.git.GitTags
import com.khm.snippets.android.feature.icloud.ICloudTags
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.settings.SettingsTags
import com.khm.snippets.android.feature.sync.SyncTags
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.core.cloud.CloudAccountFailure
import com.khm.snippets.core.cloud.CloudAccountState
import com.khm.snippets.core.cloud.CloudProblem
import com.khm.snippets.core.cloud.CloudStage
import com.khm.snippets.core.git.GitSetupForm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The same refusal twice, with a change in between, is said twice: on the screen, by the vibration and to a
 * screen reader. No frame passes between the attempt and its refusal, as when a code with a typo is refused on the device.
 */
@RunWith(AndroidJUnit4::class)
class RefusalFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val felt = ArrayList<HapticFeedbackType>()
    private val app = AppHarness(rule).apply {
        hasKeyboard = false
        haptics = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                felt += hapticFeedbackType
            }
        }
    }

    private fun press(tag: String) {
        app.waitFor(hasTestTag(tag) and isEnabled())
        rule.onNodeWithTag(tag, useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun openSync() {
        app.waitFor(LibraryTags.SCREEN)
        rule.runOnIdle { app.container.shortcuts.dispatch(AppShortcut.Settings) }
        app.waitFor(SettingsTags.SCREEN)
        press(TestTags.settingsRow("sync"))
        app.waitFor(SyncTags.SCREEN)
    }

    /**
     * @param message The live region that says what is wrong. A screen reader reads it when it is new.
     * @return its id.
     */
    private fun refuse(submit: String, message: String, prepare: () -> Unit): Int {
        prepare()
        rule.waitForIdle()
        felt.clear()
        app.waitFor(hasTestTag(submit) and isEnabled())
        rule.mainClock.autoAdvance = false
        press(submit)
        // The answer, the check and the refusal run on the main thread, and the clock of the frames stands still.
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        rule.mainClock.autoAdvance = true
        app.waitFor(hasTestTag(message) and SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive))
        rule.waitForIdle()
        return rule.onNodeWithTag(message, useUnmergedTree = true).fetchSemanticsNode().id
    }

    private fun refuseTwice(
        submit: String,
        message: String,
        haptics: List<HapticFeedbackType> = listOf(HapticFeedbackType.Reject),
        prepare: (attempt: Int) -> Unit,
    ) {
        val first = refuse(submit, message) { prepare(0) }
        assertEquals("the first time", haptics, felt)
        val second = refuse(submit, message) { prepare(1) }
        assertEquals("the second time", haptics, felt)
        assertNotEquals("a screen reader is told of nothing new", first, second)
    }

    private fun type(field: String, text: String) {
        app.waitFor(field)
        rule.onNodeWithTag(field).performTextReplacement(text)
    }

    private fun refuseTwiceAtTheField(field: String, submit: String, texts: List<String>, haptics: List<HapticFeedbackType> = listOf(HapticFeedbackType.Reject)) =
        refuseTwice(submit, field + TestTags.Field.MESSAGE, haptics) { attempt ->
            type(field, texts[attempt])
            // Typing takes the error away.
            app.waitUntilNoError(field)
        }

    private fun AppHarness.waitUntilNoError(field: String) =
        waitFor(hasTestTag(field) and SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))

    private fun openCloud(state: CloudAccountState = FakeSnippetsCloud.SIGNED_OUT) {
        app.start(offer = SyncOffer(hasICloud = false, hasSnippetsCloud = true)) { fakes.snippetsCloud.setState(state) }
        openSync()
        press(TestTags.settingsRow("provider"))
        press(SyncTags.option("cloud"))
        app.waitFor(CloudTags.SCREEN)
    }

    @Test
    fun theCodeOfAGitLibrary() {
        app.start {
            fakes.git.saved = null
            fakes.git.branches["main"] = Branch.Library()
        }
        openSync()
        press(TestTags.settingsRow("provider"))
        app.waitFor(GitTags.SCREEN)
        rule.runOnIdle { app.container.gitFlow.connect(GitSetupForm("https://github.com/me/library")) }
        refuseTwiceAtTheField(GitTags.CODE_ENTRY_FIELD, GitTags.CODE_ENTRY_SUBMIT, listOf("7K2M", "7K2N"))
    }

    @Test
    fun theCodeOfAnAppleDevice() {
        app.start(offer = SyncOffer(hasICloud = true, hasSnippetsCloud = false)) { fakes.iCloud.setState(ICloudState.NotLinked(isSignedIn = true)) }
        app.waitFor(LibraryTags.SCREEN)
        rule.runOnIdle { app.container.incoming.offer(IncomingRequest.ICloudLinkCode("7K2")) }
        refuseTwiceAtTheField(ICloudTags.CODE_FIELD, ICloudTags.CODE_SUBMIT, listOf("7K2M", "7K2N"))
    }

    @Test
    fun theAccountKeyAndTheCheckOfTheKit() {
        openCloud()
        press(CloudTags.action(CloudAction.SignIn.key))
        press(CloudTags.SIGN_IN_USE_KEY)
        refuseTwiceAtTheField(CloudTags.SIGN_IN_KEY_FIELD, CloudTags.SIGN_IN_SUBMIT, listOf("7K2M", "7K2N"))
        press(CloudTags.SIGN_IN_BACK)
        press(CloudTags.SIGN_IN_CREATE)
        press(TestTags.SECRET_DONE)
        app.waitFor(CloudTags.KIT_QR)
        press(TestTags.SECRET_DONE)
        refuseTwiceAtTheField(CloudTags.KIT_CHECK_FIELD, CloudTags.KIT_CHECK_SUBMIT, listOf("WRNGWRNG", "WRNGWRNH"), haptics = emptyList())
    }

    @Test
    fun aNewAccount() {
        openCloud()
        press(CloudTags.action(CloudAction.SignIn.key))
        refuseTwice(CloudTags.SIGN_IN_CREATE, CloudTags.SIGN_IN_ERROR, haptics = emptyList()) {
            rule.runOnIdle { app.container.fakes.snippetsCloud.nextFailure = CloudAccountFailure(CloudProblem.UNAVAILABLE) }
        }
    }

    /** What is wrong stands in a card here, and stays while the user types. */
    @Test
    fun theRecoveryKit() {
        openCloud(FakeSnippetsCloud.ready().copy(stage = CloudStage.KEY_REQUIRED))
        press(CloudTags.action(CloudAction.ContinueSetup.key))
        press(CloudTags.UNLOCK_CODE)
        refuseTwice(CloudTags.KIT_ENTRY_SUBMIT, TestTags.problem(CloudTags.AREA, CloudProblem.KEY_NOT_VERIFIED.code)) { attempt ->
            type(CloudTags.KIT_ENTRY_FIELD, listOf("7K2M", "7K2N")[attempt].repeat(13))
        }
    }
}
