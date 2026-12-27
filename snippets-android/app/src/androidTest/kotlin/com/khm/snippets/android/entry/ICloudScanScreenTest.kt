package com.khm.snippets.android.entry

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.MainActivity
import com.khm.snippets.android.SnippetsApplication
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.IncomingIntents
import com.khm.snippets.android.app.IncomingRequest
import com.khm.snippets.android.app.fakes
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.fake.FakeICloudLinking
import com.khm.snippets.android.feature.icloud.ICloudTags
import com.khm.snippets.android.feature.sync.SyncTags
import com.khm.snippets.android.platform.QrScan
import com.khm.snippets.android.platform.QrScanner
import com.khm.snippets.android.ui.components.TestTags
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The code screen of iCloud in the real activity, with a scanner that the test plays, and without one. */
@RunWith(AndroidJUnit4::class)
class ICloudScanScreenTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as SnippetsApplication
    private lateinit var container: AppContainer
    private lateinit var scenario: ActivityScenario<MainActivity>
    private val scans = mutableListOf<CompletableDeferred<QrScan>>()
    private val scanner = QrScanner { CompletableDeferred<QrScan>().also(scans::add).await() }
    private val address = "snippets://icloud-link?code=${FakeICloudLinking.CODE}"

    /** Signed in with Apple already: the code is the next step. */
    private fun openCode(scanner: QrScanner?) {
        instrumentation.runOnMainSync {
            container = AppContainer(application, hermetic = true, offer = SyncOffer(hasICloud = true, hasSnippetsCloud = false), scanner = scanner)
            container.fakes.iCloud.setState(ICloudState.NotLinked(isSignedIn = true))
            application.replaceContainer(container)
        }
        scenario = ActivityScenario.launch(Intent(application, MainActivity::class.java))
        // A link that is no code leads to the same screen, with nothing in the field.
        instrumentation.runOnMainSync { container.incoming.offer(IncomingRequest.ICloudLinkCode("")) }
        waitFor(hasTestTag(ICloudTags.CODE_FIELD))
    }

    @After
    fun close() {
        if (::scenario.isInitialized) scenario.close()
    }

    private fun count(matcher: SemanticsMatcher) = rule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size

    private fun waitFor(matcher: SemanticsMatcher) = rule.waitUntil(15_000) { count(matcher) > 0 }

    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)

    private fun fieldText() = rule.onNodeWithTag(ICloudTags.CODE_FIELD).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text

    private fun waitForError(text: String) =
        waitFor(hasTestTag(ICloudTags.CODE_FIELD) and SemanticsMatcher.expectValue(SemanticsProperties.Error, text))

    private fun tapScan(): CompletableDeferred<QrScan> {
        val before = scans.size
        node(ICloudTags.CODE_FIELD_SCAN).performClick()
        rule.waitUntil(15_000) { scans.size > before }
        return scans.last()
    }

    private fun end(scan: CompletableDeferred<QrScan>, with: QrScan) = instrumentation.runOnMainSync { scan.complete(with) }

    private fun assertScanIconIsThere() {
        node(ICloudTags.CODE_FIELD_SCAN).assertIsDisplayed().assertIsEnabled().assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        val icon = hasTestTag(ICloudTags.CODE_FIELD_SCAN) and (hasContentDescription("Scan QR Code") or hasAnyDescendant(hasContentDescription("Scan QR Code")))
        assertEquals(1, count(icon))
    }

    @Test
    fun theIconInTheFieldScansAndLinks() {
        openCode(scanner)
        assertScanIconIsThere()
        assertEquals("the camera app is no advice here", 0, count(hasText("camera app", substring = true)))
        end(tapScan(), QrScan.Found(address))
        waitFor(hasTestTag(SyncTags.DIALOG_SWITCH))
        assertTrue(container.fakes.iCloud.state.value is ICloudState.Linked)
    }

    /** Empty, while typing with the keyboard open, and beside an error. */
    @Test
    fun theIconStaysWhateverIsInTheField() {
        openCode(scanner)
        node(ICloudTags.CODE_FIELD).performClick()
        rule.waitUntil(15_000) { isKeyboardOpen() }
        rule.waitUntil(15_000) { node(ICloudTags.CODE_FIELD_SCAN).isDisplayed() }
        assertScanIconIsThere()
        rule.onNodeWithTag(ICloudTags.CODE_FIELD).performTextReplacement("7K2M9QXD")
        assertScanIconIsThere()
        end(tapScan(), QrScan.Found("https://example.com"))
        waitForError("That isn’t the QR code of a link code. Scan the one your Apple device shows under Add an Android Phone.")
        assertScanIconIsThere()
        assertEquals("7K2M-9QXD", fieldText())
        end(tapScan(), QrScan.Unavailable)
        waitForError("The scanner can’t be used right now. Type the code instead.")
        assertScanIconIsThere()
        assertTrue(container.fakes.iCloud.state.value is ICloudState.NotLinked)
        rule.onNodeWithTag(ICloudTags.CODE_FIELD).performTextReplacement(FakeICloudLinking.CODE)
        node(ICloudTags.CODE_SUBMIT).performClick()
        waitFor(hasTestTag(SyncTags.DIALOG_SWITCH))
    }

    private fun isKeyboardOpen(): Boolean {
        var isOpen = false
        scenario.onActivity { isOpen = ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
        return isOpen || android.view.inputmethod.InputMethodManager::class.java.let { application.getSystemService(it).isAcceptingText }
    }

    @Test
    fun anActivityMadeAgainWhileTheScannerIsOpenGoesOn() {
        openCode(scanner)
        rule.onNodeWithTag(ICloudTags.CODE_FIELD).performTextReplacement("7K2M9QXD")
        val scan = tapScan()
        scenario.recreate()
        waitFor(hasTestTag(ICloudTags.CODE_FIELD))
        assertEquals("7K2M-9QXD", fieldText())
        assertScanIconIsThere()
        end(scan, QrScan.Found(address))
        waitFor(hasTestTag(SyncTags.DIALOG_SWITCH))
        assertEquals("one scanner", 1, scans.size)
        assertTrue(container.fakes.iCloud.state.value is ICloudState.Linked)
    }

    @Test
    fun aBuildWithoutAScannerLooksAsBefore() {
        openCode(scanner = null)
        assertEquals(0, count(hasTestTag(ICloudTags.CODE_FIELD_SCAN)))
        assertEquals(0, count(hasContentDescription("Scan QR Code") or hasText("Scan QR Code")))
        assertEquals(1, count(hasText("You can also scan the QR code there with your camera app.")))
        assertEquals("what the field is called", 1, count(hasTestTag(ICloudTags.CODE_FIELD) and hasContentDescription("Link code")))
        assertEquals(1, count(hasTestTag(ICloudTags.CODE_FIELD + TestTags.Field.PASTE)))
    }

    /** The same reader as the scanner's: a link with anything else in it is a plain launch. */
    @Test
    fun onlyAWholeLinkCodeComesInThroughALink() {
        fun read(link: String) = IncomingIntents.read(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        assertEquals(IncomingRequest.ICloudLinkCode(FakeICloudLinking.CODE.replace("-", "")), read(address))
        assertNull(read(address.dropLast(1)))
        assertNull(read("$address&more=1"))
        assertNull(read("snippets://icloud-link"))
        assertTrue(read("snippets://new?name=x") is IncomingRequest.Link)
    }
}
