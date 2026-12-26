package com.khm.snippets.android.feature.editor

import androidx.lifecycle.ViewModelStore
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.testing.EditorHarness
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.android.ui.model.SecurePanelState
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test

/** Which of several editors has the secure body, when that changes during a write that is slow and refused. */
class ShownInReviewTest {
    @get:Rule val main = MainDispatcherRule()

    private val secure = seed(snippet(2, name = "Token", keyword = "tok"), secureBody = "s3cret")
    private fun TestScope.harness() = EditorHarness(this).also { it.fakes.seed(listOf(secure)) }

    private fun TestScope.revealed(h: EditorHarness, store: ViewModelStore) = h.editor(id(2), store).also {
        it.onReveal()
        runCurrent()
    }

    /** "older" is on its way into a vault that will refuse it, and "newer" was typed since. */
    private fun TestScope.writing(h: EditorHarness, store: ViewModelStore, newer: String? = "newer"): EditorViewModel {
        val editor = revealed(h, store)
        h.fakes.controls.latencyMillis = 5_000
        h.fakes.controls.bodyError = VaultError.WriteFailed
        editor.onSecureBodyChange("older")
        advanceTimeBy(1_000)
        newer?.let(editor::onSecureBodyChange)
        return editor
    }

    private fun TestScope.settle(h: EditorHarness) {
        h.fakes.controls.latencyMillis = 0
        h.fakes.controls.bodyError = null
        advanceTimeBy(20_000)
    }

    /** Another editor opens, and the first asks for its body again before the vault has answered. */
    @Ignore("Open: the refused older text goes over the newer one of the same editor")
    @Test
    fun anEditorThatRevealsAgainDuringTheWriteHasItsNewestText() = runTest {
        val h = harness()
        val stores = List(2) { ViewModelStore() }
        val editor = writing(h, stores[0])
        h.editor(id(2), stores[1])
        editor.onReveal()
        h.fakes.controls.latencyMillis = 0
        advanceTimeBy(5_000)
        assertEquals(SecurePanelState.Revealed("newer"), editor.securePanel)
        settle(h)
        assertEquals("newer", h.secureBody(id(2)))
        assertEquals(setOf("newer"), h.secureBodies())
    }

    /** Whatever falls into the write, the newest text is the snippet afterwards, and refused text is there. */
    @Test
    fun nothingThatFallsIntoARefusedWriteLosesText() {
        val events = mapOf<String, TestScope.(EditorHarness, EditorViewModel, List<ViewModelStore>) -> Unit>(
            "opening" to { h, _, stores -> h.editor(id(2), stores[1]) },
            "opening and leaving" to { h, _, stores -> h.editor(id(2), stores[1]); stores[1].clear() },
            "reveal elsewhere" to { h, _, stores -> h.editor(id(2), stores[1]).onReveal() },
            "reveal elsewhere, and leaving" to { h, _, stores -> h.editor(id(2), stores[1]).onReveal(); stores[1].clear() },
            "leaving" to { _, _, stores -> stores[0].clear() },
            "leaving and opening" to { h, _, stores -> stores[0].clear(); h.editor(id(2), stores[1]) },
            "leaving and reveal elsewhere" to { h, _, stores -> stores[0].clear(); h.editor(id(2), stores[1]).onReveal() },
            "opening and leaving the first" to { h, _, stores -> h.editor(id(2), stores[1]); stores[0].clear() },
            "a third" to { h, _, stores -> h.editor(id(2), stores[1]).onReveal(); h.editor(id(2), stores[2]); stores[0].clear() },
            "lock" to { h, _, _ -> launch { h.vault.lock(VaultLockCause.Manual) } },
            "lock and reveal" to { h, editor, _ -> launch { h.vault.lock(VaultLockCause.Manual) }; runCurrent(); editor.onReveal() },
            "lock and opening" to { h, _, stores -> launch { h.vault.lock(VaultLockCause.Manual) }; h.editor(id(2), stores[1]) },
        )
        for ((name, event) in events) for (newer in listOf("newer", null)) runTest(main.dispatcher) {
            val h = harness()
            val stores = List(3) { ViewModelStore() }
            val editor = writing(h, stores[0], newer)
            event(h, editor, stores)
            runCurrent()
            advanceTimeBy(6_000)
            settle(h)
            h.vault.unlock("")
            advanceTimeBy(65_000)
            assertEquals("$name, $newer", setOf(newer ?: "older"), h.secureBodies())
        }
    }

    /** The one that never showed the body goes, whichever of three it is: the text stays where it is typed. */
    @Test
    fun anEditorThatNeverRevealedTakesNothingWithIt() {
        for (shown in 0..2) for (gone in (0..2) - shown) runTest(main.dispatcher) {
            val h = harness()
            val stores = List(3) { ViewModelStore() }
            val editors = stores.map { h.editor(id(2), it) }
            editors[shown].onReveal()
            runCurrent()
            h.fakes.controls.bodyError = VaultError.WriteFailed
            editors[shown].onSecureBodyChange("typed")
            advanceTimeBy(1_000)
            stores[gone].clear()
            runCurrent()
            assertEquals("$shown, $gone", SecurePanelState.Revealed("typed"), editors[shown].securePanel)
            editors[shown].onSecureBodyChange("replaced")
            settle(h)
            assertEquals("$shown, $gone", setOf("replaced"), h.secureBodies())
        }
    }

    /** The reveal of the second editor is cancelled: the text of the first waits, and whoever asks next has it. */
    @Test
    fun aCancelledRevealLeavesTheTextToWhoeverRevealsNext() {
        for (next in 0..1) runTest(main.dispatcher) {
            val h = harness()
            val stores = List(2) { ViewModelStore() }
            val editors = stores.map { h.editor(id(2), it) }
            editors[0].onReveal()
            runCurrent()
            h.fakes.controls.bodyError = VaultError.WriteFailed
            editors[0].onSecureBodyChange("typed")
            advanceTimeBy(1_000)
            h.vault.lock(VaultLockCause.Manual)
            h.fakes.authenticator.answer = AuthResult.Cancelled
            editors[1].onReveal()
            runCurrent()
            assertTrue("${editors[1].securePanel}", editors[1].securePanel !is SecurePanelState.Revealed)
            h.fakes.authenticator.answer = AuthResult.Success
            runCurrent()
            editors[next].onReveal()
            runCurrent()
            assertEquals("$next", SecurePanelState.Revealed("typed"), editors[next].securePanel)
            editors[next].onSecureBodyChange("typed on")
            settle(h)
            assertEquals("$next", setOf("typed on"), h.secureBodies())
        }
    }
}
