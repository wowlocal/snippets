package com.khm.snippets.android.feature.editor

import androidx.lifecycle.ViewModelStore
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.testing.EditorHarness
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.onBodyChange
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
import kotlin.random.Random

/** One snippet, several editors after each other, and a vault that is slow or refuses. */
class UnsavedTextsReviewTest {
    @get:Rule val main = MainDispatcherRule()

    private val ordinary = seed(snippet(1, name = "Mail", keyword = "mail", content = "hello"))
    private val secure = seed(snippet(2, name = "Token", keyword = "tok"), secureBody = "s3cret")

    private fun TestScope.harness() = EditorHarness(this).also { it.fakes.seed(listOf(ordinary, secure)) }

    private fun TestScope.revealed(h: EditorHarness, store: ViewModelStore): EditorViewModel = h.editor(id(2), store).also {
        it.onReveal()
        advanceTimeBy(1)
        runCurrent()
    }

    /** What is held in memory. The harness and the holder keep nothing else. */
    private fun EditorHarness.held(): Map<*, *> =
        UnsavedTexts::class.java.getDeclaredField("texts").apply { isAccessible = true }.get(unsavedTexts) as Map<*, *>

    /** The next editor is open when the text of the last one is saved at last. */
    @Ignore("Open: the holder closes although the next editor is open")
    @Test
    fun theHolderStaysForTheEditorThatIsOpenWhenTheRestIsSaved() = runTest {
        val h = harness()
        h.fakes.controls.writeError = LibraryError.RecoveryRequired
        h.editor(id(1)).onBodyChange("hello, typed here")
        h.store.clear()
        runCurrent()
        val next = h.editor(id(1))
        h.fakes.controls.writeError = null
        advanceTimeBy(5_000)
        assertEquals("hello, typed here", h.stored(id(1))?.content)
        assertTrue("the open editor lost its place", h.held().isNotEmpty())
        next.onBodyChange("hello, typed here, and more")
        h.unsavedTexts.pendingEdits.saveAll()
        assertEquals("leaving the app saves", "hello, typed here, and more", h.stored(id(1))?.content)
    }

    @Ignore("Open: the holder closes although the next editor is open")
    @Test
    fun aLockStillSavesTheEditorThatIsOpenWhenTheRestIsSaved() = runTest {
        val h = harness()
        h.fakes.controls.bodyError = VaultError.WriteFailed
        revealed(h, h.store).onSecureBodyChange("s3cret, older")
        h.store.clear()
        runCurrent()
        val next = h.editor(id(2))
        h.fakes.controls.bodyError = null
        advanceTimeBy(5_000)
        assertEquals("s3cret, older", h.secureBody(id(2)))
        next.onReveal()
        runCurrent()
        next.onSecureBodyChange("s3cret, older, newer")
        h.vault.lock(VaultLockCause.IdleTimeout)
        assertEquals("s3cret, older, newer", h.secureBody(id(2)))
    }

    /** The old one is still on its way out when the next one opens, and goes after it. */
    @Test
    fun anEditorThatGoesLateLeavesTheNextOneItsPlace() = runTest {
        val h = harness()
        val stores = List(2) { ViewModelStore() }
        h.editor(id(2), stores[0])
        val next = revealed(h, stores[1])
        stores[0].clear()
        advanceTimeBy(5_000)
        next.onSecureBodyChange("s3cret, typed")
        h.vault.lock(VaultLockCause.IdleTimeout)
        assertEquals("s3cret, typed", h.secureBody(id(2)))
    }

    /**
     * The refused text of a slow write is let go when newer text of the same editor is there already.
     * No other editor can have typed by then: its reveal waits for the write.
     */
    @Test
    fun refusedTextMakesWayOnlyForNewerTextOfItsOwnEditor() = runTest {
        val h = harness()
        val stores = List(3) { ViewModelStore() }
        val first = revealed(h, stores[0])
        h.fakes.controls.latencyMillis = 10_000
        h.fakes.controls.bodyError = VaultError.WriteFailed
        first.onSecureBodyChange("first")
        advanceTimeBy(1_000)
        first.onSecureBodyChange("first, longer")
        stores[0].clear()
        val second = revealed(h, stores[1])
        assertEquals("it waits for the write", SecurePanelState.Unlocking, second.securePanel)
        second.onSecureBodyChange("second")
        stores[1].clear()
        val third = h.editor(id(2), stores[2])
        h.fakes.controls.latencyMillis = 0
        advanceTimeBy(60_000)
        h.fakes.controls.bodyError = null
        advanceTimeBy(5_000)
        assertEquals(setOf("first, longer"), h.secureBodies())
        third.onReveal()
        runCurrent()
        assertEquals(SecurePanelState.Revealed("first, longer"), third.securePanel)
    }

    /** What is saved needs no place in memory, least of all behind a lock. */
    @Ignore("Open: a saved body stays in memory after the lock, and comes back as a copy")
    @Test
    fun aChangeOfTheStoredBodyAfterALockMakesNoCopyOfIt() = runTest {
        val h = harness()
        h.fakes.controls.bodyError = VaultError.WriteFailed
        revealed(h, h.store).onSecureBodyChange("typed here")
        h.store.clear()
        runCurrent()
        val next = h.editor(id(2))
        h.fakes.controls.bodyError = null
        advanceTimeBy(5_000)
        h.vault.lock(VaultLockCause.LeftApp)
        advanceTimeBy(60 * 60_000)
        next.onReveal()
        runCurrent()
        assertEquals(SecurePanelState.Revealed("typed here"), next.securePanel)
        next.onSecureBodyChange("typed her")
        advanceTimeBy(5_000)
        assertEquals(setOf("typed her"), h.secureBodies())
    }

    /** The next editor goes on with the text while it is being written. */
    @Ignore("Open: typing on during the write makes a second snippet")
    @Test
    fun goingOnWithTextThatIsBeingWrittenMakesNoCopyOfIt() = runTest {
        val h = harness()
        h.fakes.controls.bodyError = VaultError.WriteFailed
        revealed(h, h.store).onSecureBodyChange("typed here")
        h.store.clear()
        runCurrent()
        val next = revealed(h, h.store)
        assertEquals(SecurePanelState.Revealed("typed here"), next.securePanel)
        h.fakes.controls.bodyError = null
        h.fakes.controls.latencyMillis = 1_000
        advanceTimeBy(2_100)
        next.onSecureBodyChange("typed here, and more")
        advanceTimeBy(20_000)
        assertEquals(setOf("typed here, and more"), h.secureBodies())
    }

    /**
     * Editors overlap, the vault is slow, refuses and locks, and another device writes: every word is
     * in the vault at the end, and nothing of it is left in memory.
     */
    @Test
    fun noOrderOfEditorsLosesAWordOrKeepsOne() {
        val failures = ArrayList<String>()
        for (seed in 1..SEEDS) runTest(main.dispatcher) {
            val random = Random(seed)
            val h = harness()
            val log = ArrayList<String>()
            val open = ArrayList<Pair<ViewModelStore, EditorViewModel>>()
            var words = 0
            fun newest() = open.lastOrNull()?.second
            fun openNext() {
                val store = ViewModelStore()
                open += store to h.editor(id(2), store)
                log += "open"
            }
            val hooks = h.hooks()
            repeat(18) {
                when (random.nextInt(12)) {
                    0 -> openNext()
                    1 -> open.removeFirstOrNull()?.let { it.first.clear(); log += "close the oldest" }
                    2, 3 -> newest()?.let { launch { it.onReveal() }; log += "reveal" }
                    4, 5, 6 -> (newest()?.securePanel as? SecurePanelState.Revealed)?.let { panel ->
                        words += 1
                        newest()!!.onSecureBodyChange("${panel.text()} w$words")
                        log += "type w$words"
                    }
                    7 -> { launch { h.vault.lock(VaultLockCause.LeftApp) }; log += "lock" }
                    8 -> { h.fakes.controls.bodyError = listOf(null, VaultError.WriteFailed).random(random); log += "vault ${h.fakes.controls.bodyError}" }
                    9 -> { h.fakes.controls.latencyMillis = listOf(0L, 700L, 5_000L).random(random); log += "latency ${h.fakes.controls.latencyMillis}" }
                    10 -> { words += 1; h.changeSecureBody(id(2), h.secureBody(id(2)) + " w$words"); log += "elsewhere w$words" }
                    else -> Unit
                }
                advanceTimeBy(random.nextLong(1, if (random.nextInt(6) == 0) 90_000 else 2_500))
            }
            h.fakes.controls.bodyError = null
            h.fakes.controls.latencyMillis = 0
            open.forEach { it.first.clear() }
            advanceTimeBy(20_000)
            h.vault.lock(VaultLockCause.Manual)
            advanceTimeBy(1_000)
            h.vault.unlock("")
            advanceTimeBy(65_000)
            val stored = h.secureBodies().flatMap { it.split(' ') }.toSet()
            val lost = (1..words).map { "w$it" }.filter { it !in stored }
            if (lost.isNotEmpty() || h.held().isNotEmpty() || h.hooks() != hooks) {
                failures += "seed $seed: lost $lost, held ${h.held().size}, hooks ${h.hooks() - hooks}\n  ${log.joinToString("\n  ")}\n  ${h.secureBodies()}"
            }
        }
        assertTrue("${failures.size} of $SEEDS\n${failures.minByOrNull { it.length }}", failures.isEmpty())
    }

    private fun EditorHarness.hooks(): Int =
        (fakes.vault.javaClass.getDeclaredField("hooks").apply { isAccessible = true }.get(fakes.vault) as Collection<*>).size

    private fun SecurePanelState.Revealed.text() = body

    private companion object {
        const val SEEDS = 300
    }
}
