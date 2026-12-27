package com.khm.snippets.android.live

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.ProcessTextActivity
import com.khm.snippets.android.data.BodyPurpose
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.feature.incoming.IncomingTags
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.processtext.ProcessTextTags
import com.khm.snippets.android.feature.shared.TransferRequest
import com.khm.snippets.android.feature.transfer.TransferTags
import com.khm.snippets.android.feature.unsaved.UNSAVED_DIALOG_TAG
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.core.interchange.SnippetExport
import com.khm.snippets.core.model.Snippet
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The app on its real store: typed, kept, recovered. Scripted prompt; the system's is in [LiveVaultTest]. */
@RunWith(AndroidJUnit4::class)
class LiveLibraryTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private lateinit var app: LiveApp
    private val documents by lazy { File(app.application.externalCacheDir, "live") }

    @Before
    fun prepare() {
        app = LiveApp(rule)
    }

    @After
    fun close() {
        documents.deleteRecursively()
        app.close()
    }

    /** A new snippet through the UI; ends in its editor. */
    private fun create(name: String, body: String) {
        rule.waitUntil(LiveApp.TIMEOUT) {
            rule.onAllNodes(hasTestTag(TestTags.LIBRARY_FAB)).fetchSemanticsNodes().isNotEmpty() ||
                rule.onAllNodes(hasTestTag(PRIMARY)).fetchSemanticsNodes().isNotEmpty()
        }
        if (rule.onAllNodes(hasTestTag(TestTags.LIBRARY_FAB)).fetchSemanticsNodes().isNotEmpty()) app.tap(TestTags.LIBRARY_FAB) else app.tap(PRIMARY)
        app.type(EditorTags.BODY, body)
        app.type(EditorTags.NAME, name)
    }

    private fun document(name: String, data: ByteArray): String {
        documents.mkdirs()
        return File(documents, name).apply { writeBytes(data) }.toURI().toString()
    }

    private fun makeSecure() {
        app.toDetails()
        app.tap(EditorTags.SECURE)
    }

    @Test
    fun whatIsTypedIsThereInTheNextProcess() {
        app.launch()
        create("Signature", "Best regards")
        app.waitUntil("saved without leaving the editor") { app.disk().singleOrNull()?.let { it.name == "Signature" && it.content == "Best regards" } == true }
        app.type(EditorTags.BODY, "Best regards, Alex")
        app.waitUntil("the edit is saved") { app.disk().single().content == "Best regards, Alex" }
        app.launch()
        app.waitFor(hasText("Signature"))
        assertEquals("Best regards, Alex", app.entries().single().snippet.content)
        assertEquals(app.disk().single(), app.entries().single().snippet)
    }

    @Test
    fun leavingTheAppSavesWhatWasTypedAMomentBefore() {
        app.launch()
        create("n", "first")
        app.type(EditorTags.BODY, "typed right before Home")
        app.activity.moveToState(Lifecycle.State.CREATED)
        app.waitUntil("saved on stop") { app.disk().singleOrNull()?.content == "typed right before Home" }
    }

    /** The window's first focus must not go to the search field, which brings the on-screen keyboard. */
    @Test
    fun withAHardwareKeyboardTheFirstRowHasTheFocusAtLaunchAndAfterAPrompt() {
        app.launch()
        runBlocking { app.container.library.create(NewSnippet(name = "First", content = "x")) }
        try {
            app.instrumentation.setInTouchMode(false)
            app.launch()
            val row = TestTags.row(app.entries().single().id.toString())
            app.waitFor(hasTestTag(row) and isFocused())
            rule.onNode(hasTestTag(TestTags.LIBRARY_SEARCH) and isFocused(), useUnmergedTree = true).assertDoesNotExist()
            // The window loses the focus to a system prompt and gets it back.
            app.activity.moveToState(Lifecycle.State.STARTED)
            app.activity.moveToState(Lifecycle.State.RESUMED)
            rule.waitForIdle()
            rule.onNode(hasTestTag(TestTags.LIBRARY_SEARCH) and isFocused(), useUnmergedTree = true).assertDoesNotExist()
        } finally {
            app.instrumentation.setInTouchMode(true)
        }
    }

    @Test
    fun aDraftWithNothingInItLeavesNoTrace() {
        app.launch()
        app.tap(PRIMARY)
        app.waitFor(EditorTags.BODY)
        app.tap(TestTags.TOPBAR_BACK)
        app.waitUntil("discarded") { app.entries().isEmpty() }
        app.launch()
        assertTrue(app.entries().isEmpty())
    }

    @Test
    fun undoNeverBringsBackThePlaintextOfASnippetThatBecameSecure() {
        app.launch()
        create("Token", "plain-body-one")
        app.type(EditorTags.BODY, "plain-body-two")
        app.waitUntil("saved") { app.disk().singleOrNull()?.content == "plain-body-two" }
        makeSecure()
        app.tap(TestTags.SECRET_DONE)
        app.waitUntil("secure") { app.entries().singleOrNull()?.isSecure == true }
        val before = app.entries().single()

        // Every undo a user has: the keyboard's in the fields that are left, and the store's own steps.
        app.waitFor(EditorTags.SECURE)
        repeat(6) { app.instrumentation.sendKeySync(KeyEvent(0, 0, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Z, 0, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)) }
        runBlocking {
            while ((app.backends.store.undo() as com.khm.snippets.core.store.StoreResult.Success).value) assertTrue(app.backends.store.state.value.ordinary.isEmpty())
            while ((app.backends.store.redo() as com.khm.snippets.core.store.StoreResult.Success).value) assertTrue(app.backends.store.state.value.ordinary.isEmpty())
            app.container.library.flush()
        }
        assertEquals(before.id, app.entries().single().id)
        assertTrue(app.entries().single().isSecure)
        val onDisk = app.everythingOnDisk()
        assertFalse("plain-body-one" in onDisk)
        assertFalse("plain-body-two" in onDisk)

        app.launch()
        assertEquals(1, app.entries().size)
        val body = runBlocking { app.container.vault.withBodyOnce(before.id, BodyPurpose.Copy) { it } }
        assertEquals(com.khm.snippets.android.data.VaultResult.Success("plain-body-two"), body)
    }

    @Test
    fun aFullDiskIsSaidOnBothScreensAndTheNextLaunchOffersTheCopy() {
        app.launch()
        create("Kept", "on disk")
        app.waitUntil("saved") { app.disk().singleOrNull()?.let { it.content == "on disk" && it.name == "Kept" } == true }
        app.disk.isFull = true
        app.type(EditorTags.BODY, "only in memory")
        app.waitFor(EditorTags.SAVE_ERROR)
        app.tap(TestTags.TOPBAR_BACK)
        app.waitFor(LibraryTags.SAVE_ERROR)
        assertEquals("only in memory", app.entries().single().snippet.content)
        app.activity.moveToState(Lifecycle.State.CREATED)
        val backups = File(app.root, "Backups")
        app.waitUntil("a copy is set aside") { backups.list().orEmpty().any { it.startsWith("unsaved-") } }

        // The process ends here; the disk has room again.
        app.launch(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        app.waitFor(UNSAVED_DIALOG_TAG)
        assertEquals("on disk", app.entries().single().snippet.content)
        // Put off: offered again. The question took the focus of the launch from the search for good.
        app.tap(TestTags.DIALOG_DISMISS)
        app.waitUntil("the library has the window") { rule.onAllNodes(hasTestTag(UNSAVED_DIALOG_TAG)).fetchSemanticsNodes().isEmpty() }
        rule.waitForIdle()
        rule.onNode(hasTestTag(TestTags.LIBRARY_SEARCH) and isFocused(), useUnmergedTree = true).assertDoesNotExist()
        app.launch()
        app.waitFor(UNSAVED_DIALOG_TAG)
        app.tap(TestTags.DIALOG_CONFIRM)
        app.waitForText(TestTags.SNACKBAR, "Restored your unsaved changes.")
        assertEquals("only in memory", app.disk().single().content)
        assertTrue(backups.list().orEmpty().none { it.startsWith("unsaved-") })
    }

    @Test
    fun aDamagedLibraryIsPreservedAndRecoveredWithCheckAgain() {
        app.launch()
        create("Lost", "x")
        app.waitUntil("saved") { app.disk().singleOrNull()?.name == "Lost" }
        app.prepare()
        File(app.root, "snippets.json").writeText("{damaged")
        app.launch()
        app.waitForText(LibraryTags.EMPTY_AREA + TestTags.Empty.TITLE, "Library Recovery Required")
        app.tap(TestTags.LIBRARY_SYNC_CARD_ACTION)
        app.waitForText(TestTags.SNACKBAR, "The library still can’t be read. Import a complete export first.")
        val export = SnippetExport.encode(listOf(Snippet(name = "Recovered", keyword = "", content = "r", createdAt = 1.0, updatedAt = 1.0)))
        app.container.transfers.send(TransferRequest.OpenDocument(document("all.json", export)))
        app.waitFor(TransferTags.DIALOG_RECOVER_JSON)
        app.tap(TestTags.DIALOG_CONFIRM)
        app.waitUntil("installed") { app.disk().singleOrNull()?.name == "Recovered" }
        assertEquals(LibraryAvailability.Quarantined, app.container.library.snapshot.value.availability)
        app.tap(TestTags.LIBRARY_SYNC_CARD_ACTION)
        app.waitUntil("open again") { app.container.library.snapshot.value.availability == LibraryAvailability.Ready }
        app.waitFor(hasText("Recovered"))
        assertTrue(app.root.list().orEmpty().any { it.startsWith("snippets.json.corrupt-") })
        app.launch()
        assertEquals("Recovered", app.entries().single().displayName)
    }

    @Test
    fun aBackupOfThisDeviceBringsEverythingBackAfterTheDataWasCleared() {
        app.launch()
        create("Token", "secret body")
        makeSecure()
        app.tap(TestTags.SECRET_DONE)
        app.waitUntil("secure") { app.entries().singleOrNull()?.isSecure == true }
        runBlocking { app.container.library.create(NewSnippet(name = "Plain", content = "p")) }
        val file = runBlocking { app.container.backup.create(PASSWORD.toCharArray()) } as com.khm.snippets.android.data.BackupResult.Success
        val uri = document("mine.snippetsbackup", file.value.data)

        LiveApp(rule).use { fresh ->
            fresh.launch()
            fresh.container.transfers.send(TransferRequest.OpenDocument(uri))
            fresh.type(TransferTags.OPEN_PASSWORD, PASSWORD)
            fresh.tap(TransferTags.OPEN_SUBMIT)
            fresh.waitUntil("restored") { fresh.entries().size == 2 }
            assertEquals(listOf(com.khm.snippets.android.platform.AuthReason.ImportBackup), fresh.owner.requests)
            val id = fresh.entries().single { it.isSecure }.id
            assertEquals(com.khm.snippets.android.data.VaultResult.Success("secret body"), runBlocking { fresh.container.vault.reveal(id) })
        }
    }

    // Files written by the Swift code (tools/swift-interop)

    private fun vector(path: String) = Json.parseToJsonElement(
        checkNotNull(javaClass.getResourceAsStream("/vectors/swift/$path")).bufferedReader().use { it.readText() },
    ).jsonObject.getValue("cases").jsonArray.map { it.jsonObject }

    @Test
    fun aBackupMadeBySwiftOpensHere() {
        val case = vector("open/V15-encrypted-backup.json").first { it.getValue("name").jsonPrimitive.content == "with-vault-600000" }
        val password = case.getValue("passphrase").jsonObject.getValue("text").jsonPrimitive.content
        app.launch()
        app.container.transfers.send(TransferRequest.OpenDocument(document("swift.snippetsbackup", case.getValue("containerText").jsonPrimitive.content.toByteArray())))
        app.type(TransferTags.OPEN_PASSWORD, password)
        app.tap(TransferTags.OPEN_SUBMIT)
        val ordinary = case.getValue("snippets").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        val secure = case.getValue("vault").jsonObject.getValue("records").jsonArray.size
        rule.waitUntil(30_000) { app.entries().size == ordinary.size + secure }
        assertTrue(app.entries().map { it.snippet.name }.containsAll(ordinary))
        assertTrue(app.container.vault.state.value is VaultState.Locked)
        for (entry in app.entries().filter { it.isSecure }) {
            val body = runBlocking { app.container.vault.reveal(entry.id) }
            assertTrue("$body", body is com.khm.snippets.android.data.VaultResult.Success)
        }
        app.launch()
        assertEquals(ordinary.size + secure, app.entries().size)
    }

    @Test
    fun anExportMadeBySwiftOpensHere() {
        val case = vector("sealed/L01-library-json.json").first { it.getValue("name").jsonPrimitive.content == "encode-collection" }
        val names = case.getValue("snippets").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }
        app.launch()
        app.container.transfers.send(TransferRequest.OpenDocument(document("Snippets-Export.json", case.getValue("fileText").jsonPrimitive.content.toByteArray())))
        app.waitFor(TransferTags.DIALOG_DOCUMENT)
        app.tap(TestTags.DIALOG_CONFIRM)
        app.waitUntil("imported") { app.entries().size == names.size }
        assertEquals(names.toSet(), app.entries().map { it.snippet.name }.toSet())
        app.waitUntil("saved") { app.disk().size == names.size }
    }

    // From outside

    @Test
    fun aLinkIsReviewedAndStoredDisabled() {
        app.launch(Intent(Intent.ACTION_VIEW, Uri.parse("snippets://new?name=Linked&content=from%20a%20link&keyword=lnk")))
        app.waitFor(IncomingTags.DIALOG_LINK)
        assertTrue(app.entries().isEmpty())
        app.tap(TestTags.DIALOG_CONFIRM)
        app.waitUntil("stored") { app.disk().singleOrNull()?.name == "Linked" }
        val stored = app.disk().single()
        assertEquals("lnk", stored.keyword)
        assertFalse(stored.isEnabled)
    }

    @Test
    fun aSharedTextIsKept() {
        app.launch(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "shared words"))
        app.waitFor(EditorTags.SCREEN)
        app.waitUntil("saved") { app.disk().singleOrNull()?.content == "shared words" }
    }

    @Test
    fun insertSnippetReturnsTheStoredText() {
        app.launch()
        create("Greeting", "Hello from the library")
        app.waitUntil("saved") { app.disk().singleOrNull()?.name == "Greeting" }
        // The text action starts the process: nothing is loaded yet when its window opens.
        app.prepare()
        val scenario = ActivityScenario.launchActivityForResult<ProcessTextActivity>(
            Intent(app.application, ProcessTextActivity::class.java).setAction(Intent.ACTION_PROCESS_TEXT).setType("text/plain").putExtra(Intent.EXTRA_PROCESS_TEXT, "greet"),
        )
        app.waitFor(ProcessTextTags.LIST)
        val row = ProcessTextTags.row(app.entries().single().id.toString())
        app.node(ProcessTextTags.LIST).performScrollToNode(hasTestTag(row))
        app.node(row).performClick()
        assertEquals(Activity.RESULT_OK, scenario.result.resultCode)
        assertEquals("Hello from the library", scenario.result.resultData.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT).toString())
    }

    @Test
    fun nothingOfOursTouchesTheDiskOnTheMainThread() {
        MainThreadWatch().use { watch ->
            watch.proveItself(File(app.application.cacheDir, "watched"))
            app.launch()
            create("Token", "secret body")
            makeSecure()
            app.tap(TestTags.SECRET_DONE)
            app.waitUntil("secure") { app.entries().singleOrNull()?.isSecure == true }
            app.tap(EditorTags.TAB_CONTENT)
            app.tap(TestTags.SECURE_REVEAL)
            app.waitFor(TestTags.SECURE_BODY)
            app.activity.moveToState(Lifecycle.State.CREATED)
            app.waitUntil("locked") { app.container.vault.state.value is VaultState.Locked }
            assertEquals(emptyList<String>(), watch.ours())
            // And it was still watching at the end.
            watch.proveItself(File(app.application.cacheDir, "watched-again"))
        }
    }

    private companion object {
        val PRIMARY = LibraryTags.EMPTY_AREA + TestTags.Empty.ACTION
        const val PASSWORD = "a good backup password"
    }
}
