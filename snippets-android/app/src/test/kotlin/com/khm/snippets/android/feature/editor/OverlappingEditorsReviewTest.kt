package com.khm.snippets.android.feature.editor

import androidx.lifecycle.ViewModelStore
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.fake.FakeSecureRecord
import com.khm.snippets.android.testing.EditorHarness
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.onBodyChange
import com.khm.snippets.android.testing.onNameChange
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.android.ui.model.SecurePanelState
import com.khm.snippets.core.model.Snippet
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Two editors of one snippet at a time, and an edit whose text and other fields are saved one after the other. */
class OverlappingEditorsReviewTest {
    @get:Rule val main = MainDispatcherRule()

    private val ordinary = seed(snippet(1, name = "Mail", keyword = "mail", content = "hello"))
    private val secure = seed(snippet(2, name = "Token", keyword = "tok"), secureBody = "s3cret")
    private fun TestScope.harness(libraryOf: (LibraryRepository) -> LibraryRepository = { it }) =
        EditorHarness(this, libraryOf = libraryOf).also { it.fakes.seed(listOf(ordinary, secure)) }

    private fun TestScope.revealed(h: EditorHarness, store: ViewModelStore) = h.editor(id(2), store).also {
        it.onReveal()
        runCurrent()
    }

    private fun EditorHarness.secureElsewhere(name: String? = null) = fakes.store.mutate {
        ordinary.removeAt(ordinaryIndex(id(1))).let {
            secure[it.id] = FakeSecureRecord(it.copy(content = "", name = name ?: it.name, updatedAt = it.updatedAt + 1), it.content)
        }
    }

    /** The older one still shows the body the newer one has replaced since. */
    @Ignore("Open: an older editor that still shows its body types over the newer one's")
    @Test
    fun theOlderEditorDoesNotTypeOverWhatTheNewerSaved() {
        for (isNewestOpen in listOf(false, true)) runTest(main.dispatcher) {
            val h = harness()
            val stores = List(2) { ViewModelStore() }
            val old = revealed(h, stores[0])
            revealed(h, stores[1]).onSecureBodyChange("typed in the newer")
            advanceTimeBy(3_000)
            assertEquals("typed in the newer", h.secureBody(id(2)))
            if (!isNewestOpen) stores[1].clear()
            runCurrent()
            old.onSecureBodyChange("s3cret, older")
            advanceTimeBy(3_000)
            assertTrue("newest open $isNewestOpen: ${h.secureBodies()}", "typed in the newer" in h.secureBodies())
        }
    }

    /** The newer one revealed what came from another device; the older one still shows the body before that. */
    @Test
    fun theOlderEditorDoesNotTypeOverWhatOnlyTheNewerHasShown() = runTest {
        val h = harness()
        val stores = List(2) { ViewModelStore() }
        val old = revealed(h, stores[0])
        h.changeSecureBody(id(2), "from elsewhere")
        val next = revealed(h, stores[1])
        assertEquals(SecurePanelState.Revealed("from elsewhere"), next.securePanel)
        old.onSecureBodyChange("s3cret, older")
        advanceTimeBy(3_000)
        assertTrue("${h.secureBodies()}", "from elsewhere" in h.secureBodies())
    }

    /** Whichever goes first, the lock still saves the one that stays. */
    @Test
    fun theEditorThatStaysIsSavedByTheLock() {
        for (gone in 0..2) runTest(main.dispatcher) {
            val h = harness()
            val stores = List(3) { ViewModelStore() }
            val editors = stores.map { h.editor(id(2), it) }
            stores[gone].clear()
            runCurrent()
            val left = editors.filterIndexed { index, _ -> index != gone }
            for (editor in left) {
                editor.onReveal()
                runCurrent()
                val text = "typed in ${editors.indexOf(editor)} without $gone"
                editor.onSecureBodyChange(text)
                h.vault.lock(VaultLockCause.IdleTimeout)
                assertEquals(text, h.secureBody(id(2)))
                assertTrue(editor.securePanel is SecurePanelState.Locked)
            }
        }
    }

    // The text first, then the rest

    /** Something happens between the two saves. */
    private class Between(private val library: LibraryRepository) : LibraryRepository by library {
        var between: () -> Unit = {}
        override suspend fun update(id: UUID, edit: SnippetEdit, base: Snippet?): Outcome<Unit, LibraryError> =
            library.update(id, edit, base).also { if (edit.content != null) between().also { between = {} } }
    }

    @Test
    fun theOtherFieldsAreNotLostWhateverHappensBetweenTheSaves() {
        val events = mapOf<String, (EditorHarness) -> Unit>(
            "nothing" to {},
            "ordinary again" to { h -> h.fakes.store.mutate { secure.remove(id(1))!!.let { ordinary += it.shell.copy(content = it.body) } } },
            "refused" to { h -> h.fakes.controls.writeError = LibraryError.VaultRefused(VaultError.WriteFailed) },
            "unreadable" to { h -> h.fakes.controls.writeError = LibraryError.RecoveryRequired },
        )
        for ((name, event) in events) runTest(main.dispatcher) {
            lateinit var library: Between
            val h = harness { Between(it).also { own -> library = own } }
            val editor = h.editor(id(1))
            h.fakes.controls.writeError = LibraryError.RecoveryRequired
            editor.onBodyChange("typed")
            editor.onNameChange("Renamed")
            advanceTimeBy(1_000)
            h.secureElsewhere()
            library.between = { event(h) }
            h.fakes.controls.writeError = null
            advanceTimeBy(2_100)
            h.fakes.controls.writeError = null
            advanceTimeBy(70_000)
            assertEquals(name, "Renamed", h.stored(id(1))?.name)
            assertEquals(name, 1, h.ordinaryBodies().count { it == "typed" })
        }
    }

    /** A field the user did not touch keeps what another device made of it, also after a refusal of the rest. */
    @Test
    fun theRestDoesNotGoOverNewerFieldsOfAnotherDevice() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        h.fakes.controls.writeError = LibraryError.RecoveryRequired
        editor.onBodyChange("typed")
        editor.onEnabledChange(false)
        advanceTimeBy(1_000)
        h.secureElsewhere(name = "Theirs")
        advanceTimeBy(3_000)
        h.fakes.store.mutate { secure[id(1)] = secure.getValue(id(1)).let { it.copy(shell = it.shell.copy(keyword = "newer")) } }
        h.fakes.controls.writeError = null
        advanceTimeBy(5_000)
        val stored = h.stored(id(1))!!
        assertEquals(listOf("Theirs", "newer", false), listOf(stored.name, stored.keyword, stored.isEnabled))
    }

    // Is the older text a part of the new one when its write fails?

    /** Replaced while the vault still had it, and then refused: it waits beside the new text. */
    @Test
    fun textThatWasReplacedDuringTheWriteIsKept() = runTest {
        val h = harness()
        h.fakes.controls.bodyError = VaultError.WriteFailed
        revealed(h, h.store).onSecureBodyChange("typed here")
        h.store.clear()
        runCurrent()
        val next = revealed(h, h.store)
        h.fakes.controls.latencyMillis = 5_000
        advanceTimeBy(2_100)
        next.onSecureBodyChange("new")
        advanceTimeBy(6_000)
        h.fakes.controls.latencyMillis = 0
        h.fakes.controls.bodyError = null
        advanceTimeBy(10_000)
        assertEquals("new", h.secureBody(id(2)))
        assertEquals(setOf("typed here", "new"), h.secureBodies())
    }

    /** The keystroke went on with it, and the text was replaced before the vault had answered. */
    @Test
    fun textThatWasContinuedAndThenReplacedDuringTheWrite() = runTest {
        val h = harness()
        h.fakes.controls.bodyError = VaultError.WriteFailed
        revealed(h, h.store).onSecureBodyChange("typed here")
        h.store.clear()
        runCurrent()
        val next = revealed(h, h.store)
        h.fakes.controls.latencyMillis = 5_000
        advanceTimeBy(2_100)
        next.onSecureBodyChange("typed here, on")
        next.onSecureBodyChange("new")
        advanceTimeBy(6_000)
        h.fakes.controls.latencyMillis = 0
        h.fakes.controls.bodyError = null
        advanceTimeBy(10_000)
        assertEquals("typing on ends the older text, as it does without a write", setOf("new"), h.secureBodies())
    }
}
