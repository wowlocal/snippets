package com.khm.snippets.android.testing

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.core.CoreKeywordAdvisor
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.feature.editor.EditorEffect
import com.khm.snippets.android.feature.editor.EditorNotices
import com.khm.snippets.android.feature.editor.EditorViewModel
import com.khm.snippets.android.feature.editor.UnsavedTexts
import com.khm.snippets.android.feature.shared.RecoveryKeyPresenter
import com.khm.snippets.android.feature.shared.SnippetOperations
import com.khm.snippets.android.platform.CaptureRisk
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.PlatformInfo
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent

/**
 * An open editor over the fake library and vault.
 *
 * @param vaultOf What the editor uses for the vault, for a test that puts something before it.
 * @param libraryOf The same for the library.
 */
class EditorHarness(
    val scope: TestScope,
    sdk: Int = 35,
    vaultOf: (SecureVault) -> SecureVault = { it },
    libraryOf: (LibraryRepository) -> LibraryRepository = { it },
) {
    private val awake = scope.testScheduler.monotonicClock()
    private var asleepMillis = 0L
    val clock = MonotonicClock { awake.nowMillis() + asleepMillis }
    val fakes = FakeBackends(scope.backgroundScope, clock)
    val vault = vaultOf(fakes.vault)
    private val library = libraryOf(fakes.library)
    val clipboard = FakeClipboard()
    val service = ClipboardService(clipboard, clock, scope.backgroundScope, RecordingScheduler(), PlatformInfo(sdk))
    val presenter = RecoveryKeyPresenter()
    val operations = SnippetOperations(library, vault, resolver(), service, presenter, scope.backgroundScope)
    val notices = EditorNotices(fakes.settings, library, scope.backgroundScope)
    val unsavedTexts = UnsavedTexts(library, vault, operations, notices, scope, clock)
    val capture = MutableStateFlow(CaptureRisk.None)
    val store = ViewModelStore()
    val effects = mutableListOf<EditorEffect>()

    /** Deep sleep: the clock goes on, and no `delay` does. */
    fun sleep(millis: Long) {
        asleepMillis += millis
    }

    /** @param store Another one for an editor that opens while the last is still on its way out. */
    fun editor(id: UUID, store: ViewModelStore = this.store): EditorViewModel {
        val factory = viewModelFactory {
            initializer {
                EditorViewModel(
                    id = id,
                    library = library,
                    vault = vault,
                    resolver = resolver(),
                    advisor = CoreKeywordAdvisor(),
                    operations = operations,
                    clipboard = service,
                    time = FakeTimeFormatter(),
                    captureRisk = capture,
                    clipboardStandIn = "[Clipboard content]",
                    isPlainTextLibrary = { false },
                    notices = notices,
                    unsavedTexts = unsavedTexts,
                    clock = clock,
                )
            }
        }
        val viewModel = ViewModelProvider(store, factory)[EditorViewModel::class.java]
        scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.effects.collect { effects += it } }
        scope.runCurrent()
        return viewModel
    }

    fun stored(id: UUID) = fakes.library.snapshot.value.entry(id)?.snippet
    fun secureBody(id: UUID) = fakes.store.read { secure[id]?.body }

    fun ordinaryBodies() = fakes.library.snapshot.value.entries.filterNot { it.isSecure }.map { it.snippet.content }.toSet()
    fun secureBodies() = fakes.store.read { secure.values.map { it.body }.toSet() }

    /** As a sync round does it. */
    fun changeSecureBody(id: UUID, body: String) = fakes.store.mutate {
        secure[id] = secure.getValue(id).let { it.copy(shell = it.shell.copy(updatedAt = it.shell.updatedAt + 1), body = body) }
    }
}

/** Types [text] into the field as it is composed now, with the cursor at its end. */
fun EditorViewModel.onNameChange(text: String) = onNameChange(TextFieldValue(text, TextRange(text.length)))

fun EditorViewModel.onBodyChange(text: String) = onBodyChange(TextFieldValue(text, TextRange(text.length)), textVersion)
