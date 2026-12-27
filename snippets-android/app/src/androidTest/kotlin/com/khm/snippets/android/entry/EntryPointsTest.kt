package com.khm.snippets.android.entry

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.MainActivity
import com.khm.snippets.android.ProcessTextActivity
import com.khm.snippets.android.SnippetsApplication
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.DemoLibrary
import com.khm.snippets.android.app.IncomingIntents
import com.khm.snippets.android.app.fakes
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.feature.incoming.IncomingTags
import com.khm.snippets.android.feature.processtext.ProcessTextTags
import com.khm.snippets.android.platform.AuthReason
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.ui.components.TestTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The real activities behind the intent filters: Insert Snippet, links, shares, shortcuts. */
@RunWith(AndroidJUnit4::class)
class EntryPointsTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as SnippetsApplication
    private lateinit var container: AppContainer

    @Before
    fun freshLibrary() {
        instrumentation.runOnMainSync {
            container = AppContainer(application, hermetic = true)
            container.fakes.seed(DemoLibrary.standard())
            application.replaceContainer(container)
        }
    }

    private fun waitFor(tag: String) =
        rule.waitUntil(15_000) { rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

    private fun rowTag(number: Int) = ProcessTextTags.row(DemoLibrary.id(number).toString())

    private fun processText(selection: String, readOnly: Boolean = false): ActivityScenario<ProcessTextActivity> =
        ActivityScenario.launchActivityForResult(
            Intent(application, ProcessTextActivity::class.java)
                .setAction(Intent.ACTION_PROCESS_TEXT)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_PROCESS_TEXT, selection)
                .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, readOnly),
        )

    private fun choose(number: Int) {
        waitFor(ProcessTextTags.LIST)
        rule.onNodeWithTag(ProcessTextTags.LIST).performScrollToNode(hasTestTag(rowTag(number)))
        rule.onNodeWithTag(rowTag(number)).performClick()
    }

    @Test
    fun theSelectionIsTheSearchAndTheChoiceReplacesIt() {
        val scenario = processText("meet")
        waitFor(rowTag(1))
        rule.onNodeWithTag(ProcessTextTags.SEARCH).assertTextEquals("meet")
        choose(1)
        assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
        assertEquals("https://meet.example.com/design-review", scenario.result.resultData.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT).toString())
    }

    @Test
    fun aSecureChoiceIsReturnedAfterThePromptAndNotCopied() {
        clearClipboard()
        val scenario = processText("")
        waitFor(rowTag(4))
        val row = rule.onNodeWithTag(rowTag(4)).fetchSemanticsNode().config
        assertEquals("authenticate and insert", row.getOrNull(SemanticsActions.OnClick)?.label)
        assertFalse(row.getOrNull(SemanticsProperties.StateDescription).orEmpty().contains("sk-live"))
        choose(4)
        assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
        assertEquals("sk-live-9f3c2a7e41b8d6c0e5", scenario.result.resultData.getStringExtra(Intent.EXTRA_PROCESS_TEXT))
        assertEquals(listOf<AuthReason>(AuthReason.InsertSnippet("Atlas API token")), container.fakes.authenticator.requests)
        assertNull(container.clipboard.countdown.value)
    }

    @Test
    fun aCancelledPromptKeepsTheSheetAndClosingReturnsNothing() {
        container.fakes.authenticator.answer = AuthResult.Cancelled
        val scenario = processText("")
        choose(4)
        rule.waitForIdle()
        rule.onNodeWithTag(ProcessTextTags.LIST).assertIsDisplayed()
        rule.onNodeWithTag(ProcessTextTags.CLOSE).performClick()
        assertEquals(Activity.RESULT_CANCELED, scenario.result.resultCode)
    }

    @Test
    fun aReadOnlySelectionCopiesAndSaysSo() {
        val scenario = processText("notes", readOnly = true)
        waitFor(ProcessTextTags.NOTE)
        choose(2)
        assertEquals(Activity.RESULT_CANCELED, scenario.result.resultCode)
        assertTrue(container.fakes.diagnostics.events.any { it.name == "text_action" })
    }

    @Test
    fun insertSnippetSurvivesRecreationWithItsQuery() {
        processText("").use { scenario ->
            waitFor(ProcessTextTags.SEARCH)
            rule.onNodeWithTag(ProcessTextTags.SEARCH).performTextInput("travel")
            waitFor(rowTag(6))
            scenario.recreate()
            waitFor(rowTag(6))
            rule.onNodeWithTag(ProcessTextTags.SEARCH).assertTextEquals("travel")
        }
    }

    private fun main(intent: Intent) = ActivityScenario.launch<MainActivity>(intent.setClass(application, MainActivity::class.java))

    @Test
    fun aLinkAtLaunchIsReviewedOnceAlsoAcrossRecreation() {
        main(Intent(Intent.ACTION_VIEW, Uri.parse("snippets://new?name=Linked&content=x"))).use { scenario ->
            waitFor(IncomingTags.DIALOG_LINK)
            scenario.recreate()
            waitFor(IncomingTags.DIALOG_LINK)
            rule.onNodeWithTag(TestTags.DIALOG_DISMISS).performClick()
            rule.waitForIdle()
            scenario.recreate()
            rule.waitForIdle()
            assertTrue(rule.onAllNodes(hasTestTag(IncomingTags.DIALOG_LINK)).fetchSemanticsNodes().isEmpty())
        }
        assertEquals(9, container.library.snapshot.value.entries.size)
    }

    @Test
    fun aShareOpensTheEditorWithTheText() {
        main(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "words").putExtra(Intent.EXTRA_SUBJECT, "Subject")).use {
            waitFor(EditorTags.SCREEN)
            rule.onNodeWithTag(TestTags.TOPBAR_TITLE).assertTextEquals("Subject")
        }
    }

    @Test
    fun theClipboardShortcutReadsTheClipboardOnceTheWindowHasFocus() {
        instrumentation.runOnMainSync { container.clipboard.copyOrdinary("from the clipboard") }
        main(Intent(IncomingIntents.ACTION_NEW_FROM_CLIPBOARD)).use {
            waitFor(EditorTags.BODY)
            rule.waitUntil(15_000) { rule.onAllNodes(hasTestTag(EditorTags.BODY) and hasText("from the clipboard")).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test
    fun theManifestAnnouncesEveryEntryPoint() {
        val packages = application.packageManager
        fun handles(intent: Intent) = packages.queryIntentActivities(intent.setPackage(application.packageName), 0).map { it.activityInfo.name }
        assertEquals(listOf(ProcessTextActivity::class.java.name), handles(Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain")))
        val main = listOf(MainActivity::class.java.name)
        fun view(uri: String, type: String? = null) =
            Intent(Intent.ACTION_VIEW).addCategory(Intent.CATEGORY_DEFAULT).apply { if (type == null) data = Uri.parse(uri) else setDataAndType(Uri.parse(uri), type) }
        assertEquals(main, handles(view("snippets://share?data=x")))
        assertEquals(main, handles(view("snippets://new?name=x")))
        assertEquals(emptyList<String>(), handles(view("snippets://other")))
        assertEquals(main, handles(Intent(Intent.ACTION_SEND).setType("text/plain")))
        assertEquals(emptyList<String>(), handles(Intent(Intent.ACTION_SEND).setType("image/png")))
        assertEquals(main, handles(view("content://any/thing", "application/json")))
        assertEquals(main, handles(view("content://any/thing", "application/vnd.khm.snippets.encrypted-backup")))
        assertEquals(main, handles(view("content://docs/files/My.Library.snippetsbackup", "application/octet-stream")).distinct())
        assertEquals(emptyList<String>(), handles(view("content://docs/files/photo.png", "image/png")))
        val shortcuts = application.getSystemService(android.content.pm.ShortcutManager::class.java).manifestShortcuts
        assertEquals(setOf("new-snippet", "new-from-clipboard", "search"), shortcuts.map { it.id }.toSet())
        assertTrue(shortcuts.all { it.intent!!.component!!.packageName == application.packageName })
    }

    private fun clearClipboard() = instrumentation.runOnMainSync {
        (application.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).clearPrimaryClip()
    }
}
