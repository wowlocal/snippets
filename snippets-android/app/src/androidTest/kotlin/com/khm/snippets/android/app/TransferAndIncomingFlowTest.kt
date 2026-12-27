package com.khm.snippets.android.app

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.feature.incoming.IncomingTags
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.shared.TransferRequest
import com.khm.snippets.android.feature.transfer.TransferTags
import com.khm.snippets.android.platform.AuthReason
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.components.editRow
import com.khm.snippets.core.interchange.SnippetExport
import com.khm.snippets.core.model.Snippet
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Imports, backups, links and shared text through the UI, with real files. */
@RunWith(AndroidJUnit4::class)
class TransferAndIncomingFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule).apply { hasKeyboard = false }
    private val folder get() = File(app.context.externalCacheDir, "transfer-test")

    @After
    fun removeFiles() {
        folder.deleteRecursively()
    }

    private fun node(tag: String) = rule.onNodeWithTag(tag)
    private fun entries() = app.container.library.snapshot.value.entries
    private fun snackbar(text: String) = app.waitFor(hasTestTag(TestTags.SNACKBAR) and hasText(text))

    private fun document(name: String, data: ByteArray): String {
        folder.mkdirs()
        return File(folder, name).apply { writeBytes(data) }.toURI().toString()
    }

    private fun json(vararg snippets: Snippet) = SnippetExport.encode(snippets.toList())
    private fun snippet(name: String, keyword: String = "") = Snippet(name = name, keyword = keyword, content = "text of $name", createdAt = 1.0, updatedAt = 1.0)

    @Test
    fun aJsonDocumentIsConfirmedAndMerged() {
        app.start()
        app.container.transfers.send(TransferRequest.OpenDocument(document("team.json", json(snippet("New one"), snippet("New two")))))
        app.waitFor(TransferTags.DIALOG_DOCUMENT)
        node(TestTags.DIALOG_TITLE).assertTextEquals("Import Snippets from This File?")
        node(TestTags.DIALOG_MESSAGE).assertTextContains("team.json", substring = true)
        node(TestTags.DIALOG_CONFIRM).performClick()
        snackbar("Imported 2 snippets.")
        assertEquals(11, entries().size)
    }

    @Test
    fun aPrivateFileOfThisAppIsNotADocument() {
        app.start()
        val own = File(app.context.filesDir, "own.json").apply { writeBytes(json(snippet("Own"))) }
        app.container.transfers.send(TransferRequest.OpenDocument(own.toURI().toString()))
        app.waitFor(TestTags.DIALOG_ERROR)
        node(TestTags.DIALOG_TITLE).assertTextEquals("Couldn’t Import Snippets")
        node(TestTags.DIALOG_MESSAGE).assertTextEquals("The selected file could not be read.")
        own.delete()
    }

    @Test
    fun anEncryptedBackupIsOpenedWithItsPasswordAndTheOwner() {
        app.start { fakes.backup.iterations = 1_000 }
        val backup = runBlocking { app.container.backup.create("correct horse battery".toCharArray()) }
        val data = (backup as com.khm.snippets.android.data.BackupResult.Success).value.data
        rule.runOnIdle { app.container.fakes.seed(emptyList()) }
        app.container.transfers.send(TransferRequest.OpenDocument(document("b.snippetsbackup", data)))
        app.waitFor(TransferTags.OPEN_PASSWORD_SCREEN)
        rule.runOnIdle {
            assertTrue(rule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        }
        node(TransferTags.OPEN_SUBMIT).assertIsNotEnabled()
        node(TransferTags.OPEN_PASSWORD).performTextInput("wrong")
        node(TransferTags.OPEN_SUBMIT).assertIsEnabled().performClick()
        app.waitFor(hasText("That password does not unlock this backup."))
        // The refused text is selected: typing replaces it.
        node(TransferTags.OPEN_PASSWORD).performTextInput("correct horse battery")
        node(TransferTags.OPEN_SUBMIT).performClick()
        app.waitUntilGone(TransferTags.OPEN_PASSWORD_SCREEN)
        snackbar("Imported 8 ordinary and 1 secure snippet.")
        assertEquals(9, entries().size)
        assertEquals(AuthReason.ImportBackup, app.container.fakes.authenticator.requests.last())
        rule.runOnIdle {
            assertFalse(rule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        }
    }

    @Test
    fun theNewPasswordDialogSaysWhatIsMissing() {
        app.start()
        app.container.transfers.send(TransferRequest.EncryptedBackup)
        app.waitFor(TransferTags.NEW_PASSWORD_SCREEN)
        node(TransferTags.PASSWORD).performTextInput("correct horse battery")
        node(TransferTags.CONFIRM).performTextInput("correct horse")
        app.waitFor(hasText("The passwords do not match."))
        node(TransferTags.SUBMIT).assertIsNotEnabled()
        node(TransferTags.CONFIRM).performTextInput(" battery")
        node(TransferTags.SUBMIT).assertIsEnabled()
        node(TestTags.TOPBAR_CLOSE).performClick()
        app.waitUntilGone(TransferTags.NEW_PASSWORD_SCREEN)
        assertTrue(app.container.fakes.authenticator.requests.isEmpty())
    }

    @Test
    fun aQuarantinedLibraryAsksBeforeItIsReplaced() {
        app.start { fakes.store.setAvailability(LibraryAvailability.Quarantined) }
        app.container.transfers.send(TransferRequest.OpenDocument(document("all.json", json(snippet("Recovered")))))
        app.waitFor(TransferTags.DIALOG_RECOVER_JSON)
        node(TestTags.DIALOG_TITLE).assertTextEquals("Replace the Quarantined Library?")
        node(TestTags.DIALOG_CONFIRM).assertTextEquals("Use Complete Export").performClick()
        snackbar("Installed 1 snippet as the recovery candidate. Review Sync and choose Check Again.")
        // The secure entry of the demo library is untouched.
        assertEquals(setOf("Recovered", "Atlas API token"), entries().map { it.displayName }.toSet())
    }

    @Test
    fun raycastKeywordsAskAboutThePrefix() {
        app.start(demo = false)
        val raycast = """[{"name":"Signature","text":"Alex","keyword":"!sig"}]""".toByteArray()
        app.container.transfers.send(TransferRequest.OpenDocument(document("raycast.json", raycast)))
        app.waitFor(TransferTags.DIALOG_DOCUMENT)
        node(TestTags.DIALOG_CONFIRM).performClick()
        app.waitFor(TransferTags.DIALOG_RAYCAST)
        node(TestTags.DIALOG_NEUTRAL).assertTextEquals("Keep !").performClick()
        snackbar("Imported 1 snippet.")
        assertEquals("!sig", entries().single().keyword)
    }

    @Test
    fun aLinkIsReviewedOverSettingsAndOpensDisabledInTheEditor() {
        app.start()
        rule.runOnIdle { app.container.shortcuts.dispatch(com.khm.snippets.android.platform.AppShortcut.Settings) }
        app.waitFor("settings.screen")
        app.container.incoming.offer(IncomingRequest.Link("snippets://new?name=Greeting&keyword=hi&content=Hello&tags=a,b"))
        app.waitFor(IncomingTags.DIALOG_LINK)
        node(TestTags.DIALOG_TITLE).assertTextEquals("Create Snippet From Link?")
        node(IncomingTags.NAME).assertTextEquals("Name: Greeting")
        node(IncomingTags.KEYWORD).assertTextEquals("Keyword: \\hi")
        node(IncomingTags.TAGS).assertTextEquals("Tags: a, b")
        node(IncomingTags.PREVIEW).assertTextEquals("Hello")
        assertEquals(9, entries().size)
        node(TestTags.DIALOG_CONFIRM).assertTextEquals("Create Disabled").performClick()
        app.waitFor(EditorTags.SCREEN)
        node(TestTags.TOPBAR_TITLE).assertTextEquals("Greeting")
        assertFalse(entries().single { it.displayName == "Greeting" }.snippet.isEnabled)
        node(TestTags.TOPBAR_BACK).performClick()
        app.waitFor(LibraryTags.SCREEN)
    }

    @Test
    fun aReplacingLinkNamesTheEntryAndCancelKeepsIt() {
        app.start()
        val link = com.khm.snippets.core.interchange.SnippetDeepLink.url(snippet("Impostor", "meet"), isSecure = false)
        app.container.incoming.offer(IncomingRequest.Link(link))
        app.waitFor(IncomingTags.DIALOG_LINK)
        node(IncomingTags.REPLACE_WARNING).assertTextContains("“Meeting room”", substring = true)
        node(TestTags.DIALOG_CONFIRM).assertTextEquals("Replace Meeting room")
        node(TestTags.DIALOG_DISMISS).performClick()
        app.waitUntilGone(IncomingTags.DIALOG_LINK)
        assertTrue(entries().any { it.displayName == "Meeting room" })
        assertTrue(entries().none { it.displayName == "Impostor" })
    }

    @Test
    fun sharedTextOpensInTheEditorAndCanBeDiscarded() {
        app.start()
        app.container.incoming.offer(IncomingRequest.SharedText("Shared words", "From elsewhere"))
        app.waitFor(EditorTags.SCREEN)
        node(TestTags.TOPBAR_TITLE).assertTextEquals("From elsewhere")
        snackbar("Snippet created from shared text.")
        node(TestTags.SNACKBAR_ACTION).assertTextEquals("Discard").performClick()
        app.waitFor(LibraryTags.SCREEN)
        rule.waitUntil(15_000) { entries().size == 9 }
    }

    @Test
    fun theSearchShortcutFocusesTheFieldAndTheTipStaysInTheLibrary() {
        val tipIsDue = CompletableDeferred<Unit>()
        var tipsAwaited = 0
        app.swipeTipDelay = { tipsAwaited += 1; tipIsDue.await() }
        app.start()
        app.container.incoming.offer(IncomingRequest.Search)
        app.waitFor(hasTestTag(TestTags.LIBRARY_SEARCH) and androidx.compose.ui.test.isFocused())
        // The first copy earns the tip; opening the editor within its delay must not bring it along.
        app.row(Demo.QUICK_REPLY).performClick()
        rule.onNodeWithTag(AppHarness.rowTag(Demo.QUICK_REPLY)).editRow()
        app.waitFor(EditorTags.SCREEN)
        rule.runOnIdle {
            assertEquals("the copy has earned the tip", 1, tipsAwaited)
            tipIsDue.complete(Unit)
        }
        rule.waitForIdle()
        // The copy itself says so in a snackbar before Android 13, and that one may still be here.
        val copied = if (app.container.platform.showsSystemCopyConfirmation) 0 else 1
        val shown = rule.onAllNodes(hasTestTag(TestTags.SNACKBAR)).fetchSemanticsNodes().size
        val confirmations = rule.onAllNodes(hasTestTag(TestTags.SNACKBAR) and hasText("Copied “Quick reply”.")).fetchSemanticsNodes().size
        assertTrue(confirmations <= copied)
        assertEquals("only the copy's own confirmation", confirmations, shown)
        assertFalse(app.container.settings.hints.value.swipeTipShown)
    }
}
