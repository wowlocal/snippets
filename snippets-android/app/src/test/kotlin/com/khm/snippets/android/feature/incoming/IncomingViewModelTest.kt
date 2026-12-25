package com.khm.snippets.android.feature.incoming

import com.khm.snippets.android.R
import com.khm.snippets.android.app.IncomingRequest
import com.khm.snippets.android.app.IncomingRequests
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.PendingRecoveryKey
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.SeedEntry
import com.khm.snippets.android.feature.shared.LibraryCommands
import com.khm.snippets.android.feature.shared.RecoveryKeyMode
import com.khm.snippets.android.feature.shared.RecoveryKeyPresenter
import com.khm.snippets.android.feature.shared.SnackbarAction
import com.khm.snippets.android.feature.shared.TransferRequest
import com.khm.snippets.android.feature.shared.TransferRequests
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.core.interchange.SnippetDeepLink
import kotlinx.coroutines.flow.first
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

class IncomingViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private class Harness(val scope: TestScope) {
        val fakes = FakeBackends(scope.backgroundScope, scope.testScheduler.monotonicClock())
        val requests = IncomingRequests()
        val overlays = Overlays()
        val recoveryKeys = RecoveryKeyPresenter()
        val transfers = TransferRequests()
        val effects = mutableListOf<IncomingEffect>()
        var clipboard: String? = null
        val viewModel = IncomingViewModel(
            fakes.library, requests, overlays, recoveryKeys, transfers, LibraryCommands(), { clipboard },
            fakes.diagnostics, StandardTestDispatcher(scope.testScheduler),
        )

        init {
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.effects.collect { effects += it } }
        }

        fun send(request: IncomingRequest) {
            requests.offer(request)
            scope.advanceUntilIdle()
        }

        fun entries() = fakes.library.snapshot.value.entries
        fun review() = (viewModel.dialog.value as IncomingDialog.LinkReview).review
        fun error() = viewModel.dialog.value as IncomingDialog.Error
    }

    private fun TestScope.harness(vararg entries: SeedEntry) = Harness(this).also { it.fakes.seed(entries.toList()) }

    private fun shareLink(name: String, keyword: String, content: String = "body") =
        SnippetDeepLink.url(snippet(9, name = name, keyword = keyword, content = content, tags = listOf("work")), isSecure = false)

    @Test
    fun aCreationLinkIsReviewedAndStoredDisabled() = runTest {
        val h = harness()
        h.send(IncomingRequest.Link("snippets://new?name=Hello&keyword=hi&content=Hi%20there&tags=a,b"))
        assertEquals(LinkReviewUi(LinkReviewKind.Create, null, "Hello", "hi", listOf("a", "b"), "Hi there"), h.review())
        assertTrue(h.entries().isEmpty())
        h.viewModel.onAcceptLink()
        advanceUntilIdle()
        val created = h.entries().single()
        assertFalse(created.snippet.isEnabled)
        assertEquals("hi", created.keyword)
        assertEquals(listOf<IncomingEffect>(IncomingEffect.OpenEditor(created.id.toString(), focusBody = false)), h.effects)
        assertNull(h.viewModel.dialog.value)
    }

    @Test
    fun cancellingAReviewStoresNothing() = runTest {
        val h = harness()
        h.send(IncomingRequest.Link(shareLink("Theirs", "sig")))
        assertEquals(LinkReviewKind.Import, h.review().kind)
        h.viewModel.onDismiss()
        advanceUntilIdle()
        assertTrue(h.entries().isEmpty())
        assertTrue(h.effects.isEmpty())
    }

    @Test
    fun aShareLinkWithAKnownKeywordNamesWhatItReplaces() = runTest {
        val h = harness(seed(snippet(1, name = "Mine", keyword = "sig", content = "old")))
        h.send(IncomingRequest.Link(shareLink("Theirs", "SIG", "new")))
        assertEquals(LinkReviewKind.Replace, h.review().kind)
        assertEquals("Mine", h.review().replacedName)
        h.viewModel.onAcceptLink()
        advanceUntilIdle()
        val entry = h.entries().single()
        assertEquals(id(1), entry.id)
        assertEquals("new", entry.snippet.content)
        assertFalse(entry.snippet.isEnabled)
    }

    @Test
    fun aLibraryThatChangedDuringTheReviewRefusesTheLink() = runTest {
        val h = harness(seed(snippet(1, name = "Mine", keyword = "sig", content = "old")))
        h.send(IncomingRequest.Link(shareLink("Theirs", "sig", "new")))
        h.fakes.library.update(id(1), SnippetEdit(content = "edited"))
        h.viewModel.onAcceptLink()
        advanceUntilIdle()
        assertEquals(uiText(R.string.error_link_library_changed), h.error().message)
        assertEquals("edited", h.entries().single().snippet.content)
    }

    @Test
    fun badLinksSayWhy() = runTest {
        val h = harness()
        for ((url, message) in listOf(
            "snippets://other?x=1" to R.string.incoming_error_link_unsupported,
            "snippets://share" to R.string.incoming_error_link_missing,
            "snippets://new?name=" to R.string.incoming_error_link_missing,
            "snippets://share?data=%%%" to R.string.incoming_error_link_malformed,
            "snippets://share?data=eyJjb250ZW50IjoiIiwia2V5d29yZCI6IiIsIm5hbWUiOiIiLCJ2ZXJzaW9uIjo5fQ" to R.string.incoming_error_link_version,
        )) {
            h.send(IncomingRequest.Link(url))
            assertEquals(url, uiText(message), h.error().message)
        }
    }

    @Test
    fun sharedTextBecomesAnEntryThatCanBeDiscarded() = runTest {
        val h = harness()
        h.send(IncomingRequest.SharedText("some text", "Subject"))
        val entry = h.entries().single()
        assertEquals("Subject", entry.snippet.name)
        assertEquals("some text", entry.snippet.content)
        assertTrue(entry.snippet.isEnabled)
        assertEquals("", entry.keyword)
        val snackbar = h.effects.filterIsInstance<IncomingEffect.ShowSnackbar>().single().request
        assertEquals(SnackbarAction.DiscardCreated(entry.id), snackbar.action)
    }

    @Test
    fun sharedTextHasLimits() = runTest {
        val h = harness()
        h.send(IncomingRequest.SharedText(" \n ", null))
        assertEquals(uiText(R.string.incoming_error_empty), h.error().message)
        h.send(IncomingRequest.SharedText("é".repeat(450_000), null))
        assertNull(h.viewModel.dialog.value)
        assertEquals(1, h.entries().size)
        h.send(IncomingRequest.SharedText("é".repeat(450_001), null))
        assertEquals(uiText(R.string.incoming_error_too_large), h.error().message)
        assertEquals(1, h.entries().size)
    }

    @Test
    fun aQuarantinedLibraryTakesNothing() = runTest {
        val h = harness()
        h.fakes.store.setAvailability(LibraryAvailability.Quarantined)
        for (request in listOf(IncomingRequest.Link(shareLink("A", "a")), IncomingRequest.SharedText("text", null), IncomingRequest.NewSnippet)) {
            h.send(request)
            assertEquals(uiText(R.string.incoming_error_recovery), h.error().message)
        }
    }

    @Test
    fun aRequestWaitsForTheLibraryTheSecretScreenAndWorkingSteps() = runTest {
        val h = harness()
        h.fakes.store.setAvailability(LibraryAvailability.Loading)
        backgroundScope.launch { h.recoveryKeys.present(PendingRecoveryKey("KEY"), RecoveryKeyMode.Add) }
        val step = launch { h.overlays.whileWorking { kotlinx.coroutines.awaitCancellation() } }
        h.send(IncomingRequest.NewSnippet)
        assertTrue(h.effects.isEmpty())
        h.fakes.store.setAvailability(LibraryAvailability.Ready)
        advanceUntilIdle()
        assertTrue(h.effects.isEmpty())
        h.recoveryKeys.request.value!!.acknowledge()
        advanceUntilIdle()
        assertTrue(h.effects.isEmpty())
        step.cancel()
        advanceUntilIdle()
        assertTrue(h.effects.single() is IncomingEffect.OpenEditor)
    }

    @Test
    fun theShortcutsCreateFromTheClipboardOrOpenADocument() = runTest {
        val h = harness()
        h.send(IncomingRequest.NewFromClipboard)
        assertEquals(IncomingDialog.ClipboardEmpty, h.viewModel.dialog.value)
        h.clipboard = "copied"
        h.send(IncomingRequest.NewFromClipboard)
        assertEquals("copied", h.entries().single().snippet.content)
        h.send(IncomingRequest.Document("content://x/y"))
        assertEquals(TransferRequest.OpenDocument("content://x/y"), h.transfers.flow.first())
    }
}
