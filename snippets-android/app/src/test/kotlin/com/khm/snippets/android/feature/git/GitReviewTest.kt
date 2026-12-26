package com.khm.snippets.android.feature.git

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.FakeGitLibrarySetup
import com.khm.snippets.android.data.fake.FakeGitLibrarySetup.Branch
import com.khm.snippets.android.data.fake.GitCall
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.sync.GitFlowStore
import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.appScope
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.core.git.GitSecureSnippetsStatus
import com.khm.snippets.core.git.GitSetupForm
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Defects found when the Git screen was reviewed. Each case fails until its defect is fixed. */
class GitReviewTest {
    @get:Rule val main = MainDispatcherRule()

    @get:Rule val folder = TemporaryFolder()

    private val file get() = File(folder.root, "setup.json")

    /** One process on the same files. @param remembered The library of an earlier process. */
    private inner class Process(private val scope: TestScope, remembered: FakeGitLibrarySetup? = null) {
        val app = scope.appScope()
        private val clock = scope.testScheduler.monotonicClock()
        private val io = StandardTestDispatcher(scope.testScheduler)
        private val fakes = FakeBackends(app, clock)
        val git = fakes.git.also { new ->
            if (remembered != null) {
                new.saved = remembered.saved
                new.branches += remembered.branches
            }
        }
        private val overlays = Overlays()
        private val switcher = ProviderSwitcher(fakes.sync, fakes.library, overlays, app)
        val codes = GitCodePresenter()
        private val store = GitFlowStore(file)
        val flow = GitFlow(git, fakes.sync, switcher, codes, store, overlays, app, io) { true }

        fun viewModel() = GitViewModel(
            SavedStateHandle(), git, flow, fakes.sync, switcher, fakes.offer, store,
            ClipboardService(FakeClipboard(), clock, app, RecordingScheduler()), FakeTimeFormatter(), io, app,
        ).also { scope.advanceUntilIdle() }

        fun answer(answer: GitAnswer) {
            flow.answer(answer)
            scope.advanceUntilIdle()
        }

        fun connect() {
            flow.connect(FORM)
            scope.advanceUntilIdle()
        }

        fun end() = app.cancel()
    }

    /** Many hosts offer the address with the token in it for `git clone`; it is refused, but not before it is on the disk. */
    @Test
    @Ignore("Review: a token inside a pasted address is written to setup.json in plain text and stays there")
    fun aTokenInsideThePastedAddressReachesNoFile() = runTest {
        val process = Process(this)
        val viewModel = process.viewModel()
        viewModel.onFieldChange(GitField.Repository, "https://me:fictional-token@github.com/me/library.git")
        advanceUntilIdle()
        viewModel.onConnect()
        advanceUntilIdle()
        assertTrue("the address is refused", viewModel.errorOf(GitField.Repository) != null)
        val written = if (file.exists()) file.readText() else ""
        assertFalse(written, "fictional-token" in written)
    }

    /** Joining the vault with the code the user has typed makes no new code, so none can have been lost. */
    @Test
    @Ignore("Review: a process that ends while a typed code is checked leaves 'Recovery Code Not Shown', whose button retires the good code")
    fun noCodeIsMissedWhenNoneWasMade() = runTest {
        val first = Process(this)
        first.git.branches["main"] = Branch.Library(keyHere = true)
        first.connect()
        first.git.secureSnippets = GitSecureSnippetsStatus.NEEDS_RECOVERY_CODE
        first.flow.setUpSecureSnippets()
        advanceUntilIdle()
        assertEquals(GitDecision.CodeEntry(CodePurpose.Secure), first.flow.state.value.decision)
        first.git.before = { if (it == GitCall.SecureSetup) awaitCancellation() }
        first.answer(GitAnswer.Code(FakeGitLibrarySetup.CODE))
        first.end()

        val next = Process(this, first.git)
        assertEquals(null, next.viewModel().uiState.value.card?.code)
    }

    /** The library key stays on the device, so the library is still one whose only code nobody has seen. */
    @Test
    @Ignore("Review: removing the repository forgets that its recovery code was never seen; reconnecting says nothing")
    fun aCodeNobodySawIsStillMissingAfterRemovingAndReconnecting() = runTest {
        val first = Process(this)
        first.connect()
        first.answer(GitAnswer.Confirm)
        assertEquals(FakeGitLibrarySetup.CODE, first.codes.request.value?.code?.text)
        first.end()

        val next = Process(this, first.git)
        val viewModel = next.viewModel()
        assertEquals("code_not_shown", viewModel.uiState.value.card?.code)
        next.flow.remove()
        advanceUntilIdle()
        next.answer(GitAnswer.Confirm)
        next.connect()
        assertTrue(viewModel.uiState.value.connected != null)
        assertEquals("code_not_shown", viewModel.uiState.value.card?.code)
    }

    private companion object {
        val FORM = GitSetupForm("https://github.com/me/library", "main", "", "fictional-token")
    }
}
