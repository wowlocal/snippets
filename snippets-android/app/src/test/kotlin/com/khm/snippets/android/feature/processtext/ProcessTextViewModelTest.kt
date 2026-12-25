package com.khm.snippets.android.feature.processtext

import com.khm.snippets.android.R
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.core.CoreLibraryQueryEngine
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.SeedEntry
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.RecoveryKeyPresenter
import com.khm.snippets.android.feature.shared.SnippetOperations
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.AuthReason
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.android.testing.resolver
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ProcessTextViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private class Harness(val scope: TestScope, entries: List<SeedEntry>, query: String, readOnly: Boolean) {
        val clock = scope.testScheduler.monotonicClock()
        val fakes = FakeBackends(scope.backgroundScope, clock).also { it.seed(entries) }
        val clipboard = FakeClipboard()
        val service = ClipboardService(clipboard, clock, scope.backgroundScope, RecordingScheduler())
        val operations = SnippetOperations(fakes.library, fakes.vault, resolver(), service, RecoveryKeyPresenter(), scope.backgroundScope)
        val effects = mutableListOf<ProcessTextEffect>()
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val viewModel = ProcessTextViewModel(
            query, readOnly, fakes.library, CoreLibraryQueryEngine(dispatcher), operations, FakeTimeFormatter(), fakes.diagnostics, dispatcher,
        )

        init {
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.effects.collect { effects += it } }
            scope.runCurrent()
        }

        fun choose(number: Int) {
            viewModel.onChoose(id(number).toString())
            scope.runCurrent()
        }

        fun returned() = (effects.single() as ProcessTextEffect.Return).text
    }

    private val entries = listOf(
        seed(snippet(1, name = "Mail", keyword = "mail", content = "Hi {clipboard}", tags = listOf("work"))),
        seed(snippet(2, name = "Off", content = "disabled text", enabled = false)),
        seed(snippet(3, name = "Token", keyword = "tok"), secureBody = "s3cret"),
        seed(snippet(4, name = "Blank")),
    )

    private fun TestScope.harness(query: String = "", readOnly: Boolean = false, with: List<SeedEntry> = entries) = Harness(this, with, query, readOnly)

    @Test
    fun onlyAShortOneLineSelectionBecomesTheQuery() {
        assertEquals("mail", ProcessTextViewModel.queryOf(" mail "))
        assertEquals("", ProcessTextViewModel.queryOf("two\nlines"))
        assertEquals("", ProcessTextViewModel.queryOf("x".repeat(101)))
        assertEquals(100, ProcessTextViewModel.queryOf("x".repeat(100)).length)
        assertEquals("", ProcessTextViewModel.queryOf(null))
    }

    @Test
    fun everyEntryIsListedDisabledOnesIncludedWithoutTagsOrTime() = runTest {
        val h = harness()
        assertEquals(4, h.viewModel.uiState.value.rows.size)
        assertTrue(h.viewModel.uiState.value.rows.all { it.tags.isEmpty() && it.time.isEmpty() })
        h.viewModel.onQueryChange("nothing like this")
        runCurrent()
        assertEquals(ProcessTextContent.NoMatch, h.viewModel.uiState.value.content)
    }

    @Test
    fun theOtherStatesOfTheList() = runTest {
        assertEquals(ProcessTextContent.EmptyLibrary, harness(with = emptyList()).viewModel.uiState.value.content)
        val h = harness()
        h.fakes.store.setAvailability(LibraryAvailability.Quarantined)
        runCurrent()
        assertEquals(ProcessTextContent.Unreadable, h.viewModel.uiState.value.content)
    }

    @Test
    fun anOrdinaryEntryIsReturnedResolvedAndNotCopied() = runTest {
        val h = harness()
        h.clipboard.text = "Alex"
        h.choose(1)
        assertEquals("Hi Alex", h.returned())
        assertEquals("Alex", h.clipboard.text)
        assertTrue(h.fakes.authenticator.requests.isEmpty())
    }

    @Test
    fun aSecureEntryAuthenticatesEveryTimeAndNeverTouchesTheClipboard() = runTest {
        val h = harness()
        h.choose(3)
        assertEquals("s3cret", h.returned())
        assertEquals(listOf<AuthReason>(AuthReason.InsertSnippet("Token")), h.fakes.authenticator.requests)
        assertNull(h.clipboard.text)
        assertTrue(h.viewModel.uiState.value.showsSecure)
        assertFalse(h.effects.single().toString().contains("s3cret"))
    }

    @Test
    fun aReadOnlySelectionCopiesInstead() = runTest {
        val h = harness(readOnly = true)
        h.choose(3)
        assertEquals("s3cret", h.clipboard.text)
        assertTrue(h.clipboard.sensitive)
        assertEquals(listOf<AuthReason>(AuthReason.CopySnippet("Token")), h.fakes.authenticator.requests)
        assertEquals(listOf<ProcessTextEffect>(ProcessTextEffect.Copied(uiText(R.string.process_text_copied_secure, "Token"))), h.effects)
        h.choose(2)
        assertEquals(ProcessTextEffect.Copied(uiText(R.string.process_text_copied, "Off")), h.effects.last())
    }

    @Test
    fun cancelledPromptsAreSilentAndTheSheetStays() = runTest {
        val h = harness()
        h.fakes.authenticator.answer = AuthResult.Cancelled
        h.choose(3)
        assertTrue(h.effects.isEmpty())
        assertNull(h.viewModel.uiState.value.dialog)
        assertFalse(h.viewModel.uiState.value.showsSecure)
    }

    @Test
    fun aSecondTapDoesNotStackASecondPrompt() = runTest {
        val h = harness()
        val held = h.fakes.authenticator.holdNext()
        h.choose(3)
        h.choose(3)
        assertEquals(1, h.fakes.authenticator.requests.size)
        held.complete(AuthResult.Success)
        runCurrent()
        assertEquals("s3cret", h.returned())
    }

    @Test
    fun whatCannotBeInsertedSaysWhy() = runTest {
        val h = harness()
        h.choose(4)
        assertEquals(ProcessTextEffect.ShowSnackbar(uiText(R.string.snackbar_nothing_to_copy, "Blank")), h.effects.last())
        h.fakes.authenticator.isDeviceSecure = false
        h.choose(3)
        assertEquals(AppDialog.ScreenLockRequired, h.viewModel.uiState.value.dialog)
        h.fakes.authenticator.isDeviceSecure = true
        h.fakes.vault.setVault(exists = true, keyOnDevice = false)
        h.choose(3)
        assertEquals(ProcessTextEffect.ShowSnackbar(uiText(R.string.process_text_cannot_open)), h.effects.last())
    }
}
