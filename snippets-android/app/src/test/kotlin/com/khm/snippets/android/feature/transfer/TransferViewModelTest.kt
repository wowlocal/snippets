package com.khm.snippets.android.feature.transfer

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.R
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.FakeLibraryBackup
import com.khm.snippets.android.data.fake.SeedEntry
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.TransferRequest
import com.khm.snippets.android.feature.shared.TransferRequests
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiPlural
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.AuthReason
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.testing.FakeDocuments
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.android.ui.components.SnackbarKind
import com.khm.snippets.core.backup.EncryptedBackup
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticTransferOutcome
import com.khm.snippets.core.interchange.SnippetExport
import com.khm.snippets.core.interchange.SnippetImportParser
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TransferViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private class Harness(val scope: TestScope) {
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val fakes = FakeBackends(scope.backgroundScope, scope.testScheduler.monotonicClock())
        val backup = FakeLibraryBackup(fakes.store, fakes.vault, fakes.controls, dispatcher, iterations = 1_000)
        val documents = FakeDocuments()
        val overlays = Overlays()
        val requests = TransferRequests()
        val effects = mutableListOf<TransferEffect>()

        fun viewModel(savedState: SavedStateHandle = SavedStateHandle()): TransferViewModel {
            val viewModel = TransferViewModel(
                savedState, fakes.library, backup, documents, overlays, fakes.diagnostics,
                scope.testScheduler.monotonicClock(), dispatcher, requests,
            )
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.effects.collect { effects += it } }
            scope.advanceUntilIdle()
            return viewModel
        }

        fun start(request: TransferRequest) {
            requests.send(request)
            scope.advanceUntilIdle()
        }

        fun result() = effects.filterIsInstance<TransferEffect.ShowSnackbar>().map { it.request }.last { it.kind == SnackbarKind.Result }
        fun ids() = fakes.library.snapshot.value.entries.map { it.id }.toSet()
    }

    private fun TestScope.harness(vararg entries: SeedEntry) = Harness(this).also { it.fakes.seed(entries.toList()) }

    private val mail = seed(snippet(1, name = "Mail", keyword = "mail", content = "hello"))
    private val token = seed(snippet(3, name = "Token", keyword = "tok"), secureBody = "s3cret")
    private fun json(vararg numbers: Int) = SnippetExport.encode(numbers.map { snippet(it, name = "Imported $it") })
    private fun errorOf(viewModel: TransferViewModel) = (viewModel.dialog.value as TransferDialog.Error).message

    @Test
    fun aPickedJsonFileIsMergedAtOnce() = runTest {
        val h = harness(mail)
        val viewModel = h.viewModel()
        h.start(TransferRequest.Import)
        assertEquals(listOf<TransferEffect>(TransferEffect.PickDocument), h.effects)
        h.documents.files["doc/export.json"] = json(5, 6)
        viewModel.onDocumentPicked("doc/export.json")
        advanceUntilIdle()
        assertEquals(setOf(id(1), id(5), id(6)), h.ids())
        assertEquals(SnackbarRequest(uiPlural(R.plurals.transfer_imported, 2)), h.result())
        assertNull(viewModel.dialog.value)
    }

    @Test
    fun aFileFromAnotherAppIsConfirmedFirst() = runTest {
        val h = harness(mail)
        val viewModel = h.viewModel()
        h.documents.files["doc/export.json"] = json(5)
        h.start(TransferRequest.OpenDocument("doc/export.json"))
        assertEquals(TransferDialog.ConfirmDocument("export.json", 1), viewModel.dialog.value)
        assertEquals(setOf(id(1)), h.ids())
        viewModel.onDismiss()
        advanceUntilIdle()
        assertEquals(setOf(id(1)), h.ids())
        h.start(TransferRequest.OpenDocument("doc/export.json"))
        viewModel.onConfirmDocument()
        advanceUntilIdle()
        assertEquals(setOf(id(1), id(5)), h.ids())
    }

    @Test
    fun raycastKeywordsAskWhetherToKeepThePrefix() = runTest {
        for ((keep, expected) in listOf(true to "!sig", false to "sig")) {
            val h = harness()
            val viewModel = h.viewModel()
            h.documents.files["r"] = """[{"name":"Signature","text":"Alex","keyword":"!sig"}]""".toByteArray()
            viewModel.onDocumentPicked("r")
            advanceUntilIdle()
            assertEquals(TransferDialog.RaycastKeywords, viewModel.dialog.value)
            viewModel.onRaycastChoice(keep)
            advanceUntilIdle()
            assertEquals(expected, h.fakes.library.snapshot.value.entries.single().keyword)
        }
    }

    @Test
    fun unusableFilesSayWhy() = runTest {
        val h = harness()
        val viewModel = h.viewModel()
        viewModel.onDocumentPicked("missing")
        advanceUntilIdle()
        assertEquals(uiText(R.string.transfer_error_unreadable), errorOf(viewModel))
        h.documents.files["text"] = "not json".toByteArray()
        viewModel.onDocumentPicked("text")
        advanceUntilIdle()
        assertEquals(uiText(R.string.transfer_error_format), errorOf(viewModel))
        h.documents.files["large"] = ByteArray(SnippetImportParser.MAXIMUM_JSON_BYTES + 1) { ' '.code.toByte() }
        viewModel.onDocumentPicked("large")
        advanceUntilIdle()
        assertEquals(uiText(R.string.transfer_error_too_large, uiText(R.string.transfer_size_mb, 16)), errorOf(viewModel))
        h.documents.files["larger"] = ByteArray(SnippetImportParser.MAXIMUM_FILE_BYTES + 1)
        viewModel.onDocumentPicked("larger")
        advanceUntilIdle()
        assertEquals(uiText(R.string.transfer_error_too_large, uiText(R.string.transfer_size_mb, 32)), errorOf(viewModel))
    }

    @Test
    fun conflictsRefuseTheImportAndAreListed() = runTest {
        val h = harness(token)
        val viewModel = h.viewModel()
        h.documents.files["c"] = SnippetExport.encode(listOf(snippet(5, name = "Copy", keyword = "tok"), snippet(6)))
        viewModel.onDocumentPicked("c")
        advanceUntilIdle()
        assertEquals(
            uiText(R.string.error_import_conflict, uiText(R.string.import_conflict_keyword_secure, "Copy", "tok", "Token")),
            errorOf(viewModel),
        )
        assertEquals(setOf(id(3)), h.ids())
    }

    @Test
    fun exportForSharingLeavesSecureEntriesOut() = runTest {
        val h = harness(mail, token)
        val viewModel = h.viewModel()
        h.start(TransferRequest.ExportForSharing)
        assertEquals(TransferEffect.CreateDocument(ExportDocument.Json), h.effects.last())
        viewModel.onDocumentCreated(ExportDocument.Json, "out.json")
        advanceUntilIdle()
        val written = SnippetImportParser.parse(h.documents.files.getValue("out.json")).snippets
        assertEquals(listOf(id(1)), written.map { it.id })
        assertEquals(SnackbarRequest(uiPlural(R.plurals.transfer_exported, 1)), h.result())
    }

    @Test
    fun aFailedExportRemovesTheEmptyDocument() = runTest {
        val h = harness(mail)
        val viewModel = h.viewModel()
        h.documents.canWrite = false
        viewModel.onDocumentCreated(ExportDocument.Json, "out.json")
        advanceUntilIdle()
        assertEquals(listOf("out.json"), h.documents.discarded)
        assertEquals(uiText(R.string.transfer_error_write), errorOf(viewModel))
    }

    @Test
    fun theBackupPasswordRules() = runTest {
        val h = harness(mail)
        val viewModel = h.viewModel()
        h.start(TransferRequest.EncryptedBackup)
        assertEquals(TransferDialog.NewPassword(includesSecure = false), viewModel.dialog.value)
        fun type(password: String, confirmation: String) {
            viewModel.onPasswordChange(password)
            viewModel.onConfirmationChange(confirmation)
        }
        type("elevenchars", "elevenchars")
        assertFalse(viewModel.canCreateBackup)
        type(" ".repeat(12), " ".repeat(12))
        assertFalse(viewModel.canCreateBackup)
        type("correct horse battery", "correct horse")
        assertFalse(viewModel.canCreateBackup)
        assertTrue(viewModel.showsMismatch)
        // Characters, not UTF-16 units: six emoji are six.
        type("\uD83D\uDE00".repeat(6), "\uD83D\uDE00".repeat(6))
        assertFalse(viewModel.canCreateBackup)
        type("correct horse battery", "correct horse battery")
        assertTrue(viewModel.canCreateBackup)
    }

    private fun createBackup(h: Harness, viewModel: TransferViewModel, password: String = PASSWORD): ByteArray {
        h.start(TransferRequest.EncryptedBackup)
        viewModel.onPasswordChange(password)
        viewModel.onConfirmationChange(password)
        viewModel.onCreateBackup()
        h.scope.advanceUntilIdle()
        assertEquals(TransferEffect.CreateDocument(ExportDocument.Backup), h.effects.last())
        viewModel.onDocumentCreated(ExportDocument.Backup, "b.snippetsbackup")
        h.scope.advanceUntilIdle()
        return h.documents.files.getValue("b.snippetsbackup")
    }

    @Test
    fun aBackupWithSecureEntriesAuthenticatesAndRestoresOnAnotherDevice() = runTest {
        val source = harness(mail, token)
        val exporting = source.viewModel()
        val data = createBackup(source, exporting)
        assertEquals(listOf<AuthReason>(AuthReason.ExportBackup), source.fakes.authenticator.requests)
        assertEquals("", exporting.password)
        assertTrue(EncryptedBackup.isEncryptedBackup(data))
        assertEquals(SnackbarRequest(uiText(R.string.transfer_backup_saved, 1, 1)), source.result())

        val target = harness()
        val viewModel = target.viewModel()
        target.documents.files["b"] = data
        viewModel.onDocumentPicked("b")
        advanceUntilIdle()
        assertEquals(TransferDialog.OpenPassword(), viewModel.dialog.value)
        viewModel.onPasswordChange("wrong password")
        viewModel.onOpenBackup()
        advanceUntilIdle()
        assertEquals(TransferDialog.OpenPassword(error = uiText(R.string.transfer_error_wrong_password)), viewModel.dialog.value)
        assertEquals("wrong password", viewModel.password)
        assertTrue(TransferEffect.SelectPassword in target.effects)
        assertTrue(target.ids().isEmpty())

        viewModel.onPasswordChange(PASSWORD)
        viewModel.onOpenBackup()
        advanceUntilIdle()
        assertEquals(listOf<AuthReason>(AuthReason.ImportBackup), target.fakes.authenticator.requests)
        assertEquals(setOf(id(1), id(3)), target.ids())
        assertNull(viewModel.dialog.value)
        assertEquals("", viewModel.password)
        assertEquals(SnackbarRequest(UiText.Plural(R.plurals.transfer_imported_backup, 1, listOf(1, 1))), target.result())
    }

    @Test
    fun cancellingThePromptOfARestoreKeepsTheDialogAndChangesNothing() = runTest {
        val source = harness(token)
        val data = createBackup(source, source.viewModel())
        val target = harness()
        target.fakes.authenticator.answer = AuthResult.Cancelled
        val viewModel = target.viewModel()
        target.documents.files["b"] = data
        viewModel.onDocumentPicked("b")
        advanceUntilIdle()
        viewModel.onPasswordChange(PASSWORD)
        viewModel.onOpenBackup()
        advanceUntilIdle()
        assertEquals(TransferDialog.OpenPassword(), viewModel.dialog.value)
        assertEquals(PASSWORD, viewModel.password)
        assertTrue(target.ids().isEmpty())
    }

    @Test
    fun cancellingThePromptOfAnExportEndsItSilently() = runTest {
        val h = harness(token)
        h.fakes.authenticator.answer = AuthResult.Cancelled
        val viewModel = h.viewModel()
        h.start(TransferRequest.EncryptedBackup)
        assertEquals(TransferDialog.NewPassword(includesSecure = true), viewModel.dialog.value)
        viewModel.onPasswordChange(PASSWORD)
        viewModel.onConfirmationChange(PASSWORD)
        viewModel.onCreateBackup()
        advanceUntilIdle()
        assertNull(viewModel.dialog.value)
        assertEquals(TransferEffect.DismissProgress, h.effects.last())
        assertTrue(h.effects.none { it is TransferEffect.CreateDocument })
        assertEquals(DiagnosticTransferOutcome.CANCELLED, (h.fakes.diagnostics.events.last() as DiagnosticEvent.LibraryTransfer).outcome)
    }

    @Test
    fun aMissingScreenLockHasItsOwnDialog() = runTest {
        val h = harness(token)
        h.fakes.authenticator.isDeviceSecure = false
        val viewModel = h.viewModel()
        h.start(TransferRequest.EncryptedBackup)
        viewModel.onPasswordChange(PASSWORD)
        viewModel.onConfirmationChange(PASSWORD)
        viewModel.onCreateBackup()
        advanceUntilIdle()
        assertEquals(TransferDialog.ScreenLockRequired, viewModel.dialog.value)
        viewModel.onOpenSecuritySettings()
        assertTrue(TransferEffect.OpenSecuritySettings in h.effects)
    }

    @Test
    fun aLockoutShowsTheSystemsSentence() = runTest {
        val h = harness(token)
        h.fakes.authenticator.answer = AuthResult.Blocked("Too many attempts. Try again later.")
        val viewModel = h.viewModel()
        h.start(TransferRequest.EncryptedBackup)
        viewModel.onPasswordChange(PASSWORD)
        viewModel.onConfirmationChange(PASSWORD)
        viewModel.onCreateBackup()
        advanceUntilIdle()
        assertEquals(SnackbarRequest(UiText.Raw("Too many attempts. Try again later.")), h.result())
    }

    @Test
    fun aQuarantinedLibraryIsReplacedOnlyAfterItsOwnConfirmation() = runTest {
        val h = harness(token)
        h.fakes.store.setAvailability(LibraryAvailability.Quarantined)
        val viewModel = h.viewModel()
        h.documents.files["full"] = json(5, 6)
        viewModel.onDocumentPicked("full")
        advanceUntilIdle()
        assertEquals(TransferDialog.RecoverFromJson(2), viewModel.dialog.value)
        assertEquals(LibraryAvailability.Quarantined, h.fakes.library.snapshot.value.availability)
        viewModel.onConfirmJsonRecovery()
        advanceUntilIdle()
        assertEquals(setOf(id(3), id(5), id(6)), h.ids())
        assertEquals(SnackbarRequest(uiPlural(R.plurals.transfer_recovered_json, 2)), h.result())
    }

    @Test
    fun aQuarantinedLibraryIsRestoredFromABackupAfterItsOwnConfirmation() = runTest {
        val source = harness(mail)
        val data = createBackup(source, source.viewModel())
        val h = harness()
        h.fakes.store.setAvailability(LibraryAvailability.Quarantined)
        val viewModel = h.viewModel()
        h.documents.files["b"] = data
        viewModel.onDocumentPicked("b")
        advanceUntilIdle()
        viewModel.onPasswordChange(PASSWORD)
        viewModel.onOpenBackup()
        advanceUntilIdle()
        assertEquals(TransferDialog.RecoverFromBackup(ordinary = 1, secure = 0), viewModel.dialog.value)
        viewModel.onConfirmBackupRecovery()
        advanceUntilIdle()
        assertEquals(LibraryAvailability.Ready, h.fakes.library.snapshot.value.availability)
        assertEquals(setOf(id(1)), h.ids())
    }

    @Test
    fun noBackupIsMadeOfAQuarantinedLibrary() = runTest {
        val h = harness(mail)
        h.fakes.store.setAvailability(LibraryAvailability.Quarantined)
        val viewModel = h.viewModel()
        h.start(TransferRequest.EncryptedBackup)
        assertEquals(uiText(R.string.transfer_error_backup_quarantined), errorOf(viewModel))
        h.start(TransferRequest.ExportForSharing)
        assertEquals(uiText(R.string.error_library_recovery_required), errorOf(viewModel))
    }

    @Test
    fun aDamagedBackupIsNotAWrongPassword() = runTest {
        val source = harness(mail)
        val text = String(createBackup(source, source.viewModel()))
        val payload = text.indexOf("\"payload\"")
        val at = payload + 200
        val damaged = text.replaceRange(at, at + 1, if (text[at] == 'A') "B" else "A")
        val h = harness()
        val viewModel = h.viewModel()
        h.documents.files["b"] = damaged.toByteArray()
        viewModel.onDocumentPicked("b")
        advanceUntilIdle()
        viewModel.onPasswordChange(PASSWORD)
        viewModel.onOpenBackup()
        advanceUntilIdle()
        assertEquals(uiText(R.string.transfer_error_damaged), errorOf(viewModel))
    }

    @Test
    fun afterProcessDeathThePasswordIsAskedForAgainAndNeverRestored() = runTest {
        val source = harness(mail)
        val data = createBackup(source, source.viewModel())
        val h = harness()
        h.documents.files["b"] = data
        val saved = SavedStateHandle()
        val before = h.viewModel(saved)
        before.onDocumentPicked("b")
        advanceUntilIdle()
        before.onPasswordChange(PASSWORD)
        assertTrue(saved.keys().none { saved.get<Any>(it).toString().contains(PASSWORD) })
        val after = h.viewModel(saved)
        advanceUntilIdle()
        assertEquals(TransferDialog.OpenPassword(), after.dialog.value)
        assertEquals("", after.password)
    }

    @Test
    fun anArchiveLostWithTheProcessLeavesNoEmptyDocument() = runTest {
        val h = harness(mail)
        val viewModel = h.viewModel()
        viewModel.onDocumentCreated(ExportDocument.Backup, "b")
        advanceUntilIdle()
        assertEquals(listOf("b"), h.documents.discarded)
        assertEquals(uiText(R.string.transfer_error_write), errorOf(viewModel))
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
    }

    @Test
    fun slowStepsSayWhatTheyDo() = runTest {
        val h = harness(mail)
        val viewModel = h.viewModel()
        fun notes() = h.effects.filterIsInstance<TransferEffect.ShowSnackbar>().map { it.request }.filter { it.kind == SnackbarKind.Progress }.map { it.message }
        h.documents.files["doc/export.json"] = json(5)
        viewModel.onDocumentPicked("doc/export.json")
        advanceUntilIdle()
        assertEquals(listOf(uiText(R.string.transfer_reading)), notes())
        assertEquals("the result takes its place", SnackbarKind.Result, h.effects.filterIsInstance<TransferEffect.ShowSnackbar>().last().request.kind)

        h.effects.clear()
        h.start(TransferRequest.EncryptedBackup)
        viewModel.onPasswordChange(PASSWORD)
        viewModel.onConfirmationChange(PASSWORD)
        viewModel.onCreateBackup()
        advanceUntilIdle()
        assertEquals(listOf(uiText(R.string.transfer_preparing_backup)), notes())
        viewModel.onDocumentCreated(ExportDocument.Backup, "doc/b.snippetsbackup")
        advanceUntilIdle()

        h.effects.clear()
        h.start(TransferRequest.OpenDocument("doc/b.snippetsbackup"))
        viewModel.onPasswordChange(PASSWORD)
        viewModel.onOpenBackup()
        advanceUntilIdle()
        assertEquals(listOf(uiText(R.string.transfer_reading), uiText(R.string.transfer_opening_backup)), notes())
    }
}
