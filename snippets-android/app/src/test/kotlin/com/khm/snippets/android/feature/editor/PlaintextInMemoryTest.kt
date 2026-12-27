package com.khm.snippets.android.feature.editor

import androidx.lifecycle.ViewModelStore
import com.khm.snippets.android.data.EditorNotice
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.VaultState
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.lang.reflect.Modifier
import java.util.UUID
import kotlin.random.Random

/** The table "Plaintext in memory" of `docs/design/screens-secure.md` §3.2: which field holds a body, and what ends it. */
class PlaintextInMemoryTest {
    @get:Rule val main = MainDispatcherRule()

    private val ordinary = seed(snippet(1, name = "Mail", keyword = "mail", content = "hello"))
    private val secure = seed(snippet(2, name = "Token", keyword = "tok"), secureBody = "s3cret")

    private fun TestScope.harness() = EditorHarness(this).also { it.fakes.seed(listOf(ordinary, secure)) }

    private fun Any.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun EditorHarness.held(): Map<*, *> = unsavedTexts.field("texts") as Map<*, *>

    private fun EditorHarness.hooks(): Int = (fakes.vault.field("hooks") as Collection<*>).size

    /** The fields of the holder that have [text] in them. */
    private fun EditorHarness.fieldsWith(text: String, id: UUID = id(2)): Set<String> {
        val holder = held()[id] ?: return emptySet()
        return PLAINTEXT.filterTo(sortedSetOf()) { name ->
            val plaintext = when (val value = holder.field(name)) {
                null -> ""
                is String -> value
                is SnippetEdit -> value.content.orEmpty()
                is Snippet -> value.content
                is Collection<*> -> value.joinToString("|")
                else -> value.field("text") as String
            }
            text in plaintext
        }
    }

    /** What the screen's model has of [text]. */
    private fun EditorViewModel.fieldsWith(text: String): Set<String> = buildMap {
        put("securePanel", (securePanel as? SecurePanelState.Revealed)?.body.orEmpty())
        put("bodyField", body)
        put("uiState", uiState.value.toString())
        put("replacedBodies", (this@fieldsWith.field("replacedBodies")!!.field("texts") as Collection<*>).joinToString())
        put("adviceRequests", (this@fieldsWith.field("adviceRequests") as StateFlow<*>).value?.field("draft")?.field("contentFirstLine")?.toString().orEmpty())
    }.filterValues { text in it }.keys

    private fun TestScope.revealed(h: EditorHarness, store: ViewModelStore = h.store): EditorViewModel = h.editor(id(2), store).also {
        it.onReveal()
        runCurrent()
    }

    /** "typed" is refused, in an editor that is open. */
    private fun TestScope.refused(h: EditorHarness): EditorViewModel {
        val editor = revealed(h)
        h.fakes.controls.bodyError = VaultError.WriteFailed
        editor.onSecureBodyChange("typed")
        advanceTimeBy(1_000)
        assertEquals(setOf("body"), h.fieldsWith("typed"))
        return editor
    }

    /** "typed" of an editor that has gone was saved, and the next one is open. */
    private fun TestScope.savedLeft(h: EditorHarness): EditorViewModel {
        refused(h)
        h.store.clear()
        runCurrent()
        val next = h.editor(id(2))
        assertEquals(setOf("leftBodies"), h.fieldsWith("typed"))
        h.fakes.controls.bodyError = null
        advanceTimeBy(3_000)
        assertEquals("typed", h.secureBody(id(2)))
        assertEquals(setOf("savedLeftBody"), h.fieldsWith("typed"))
        return next
    }

    /** "typed" was typed into the ordinary snippet, which was secured elsewhere before the save. The vault is open and refuses. */
    private suspend fun TestScope.refusedOrdinary(h: EditorHarness): EditorViewModel {
        val editor = h.editor(id(1))
        h.vault.unlock("")
        h.fakes.controls.bodyError = VaultError.WriteFailed
        editor.onBodyChange("typed")
        h.secureElsewhere()
        advanceTimeBy(1_000)
        assertEquals(setOf("pending"), h.fieldsWith("typed", id(1)))
        return editor
    }

    private fun EditorHarness.secureElsewhere() = fakes.store.mutate {
        val index = ordinaryIndex(id(1))
        if (index >= 0) ordinary.removeAt(index).let { secure[it.id] = FakeSecureRecord(it.copy(content = ""), it.content) }
    }

    /** A new field has to be in the table, and here. */
    @Test
    fun everyFieldOfTheHolderIsKnown() {
        val fields = UnsavedText::class.java.declaredFields.filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }.map { it.name }.toSet()
        assertEquals(PLAINTEXT + NO_PLAINTEXT, fields)
    }

    // body

    @Test
    fun savedTextIsNotHeld() = runTest {
        val h = harness()
        refused(h)
        h.fakes.controls.bodyError = null
        advanceTimeBy(3_000)
        assertEquals("typed", h.secureBody(id(2)))
        assertEquals(emptySet<String>(), h.fieldsWith("typed"))
    }

    @Test
    fun refusedTextWaitsUnseenBehindTheLockForHalfAnHour() = runTest {
        val h = harness()
        val editor = refused(h)
        h.vault.lock(VaultLockCause.LeftApp)
        advanceTimeBy(UnsavedText.LOCKED_TEXT_MILLIS - 1_000)
        assertEquals(setOf("body"), h.fieldsWith("typed"))
        assertEquals(emptySet<String>(), editor.fieldsWith("typed"))
        advanceTimeBy(2_000)
        assertEquals(emptySet<String>(), h.fieldsWith("typed"))
    }

    /** Also when the tries have ended and it waits for the lock; with its editor, the next one, or none. */
    @Test
    fun aDeletionHereEndsItAtOnce() = runTest {
        for (editors in listOf("its own", "the next", "none")) for (state in listOf("offered", "waits for the lock", "locked")) {
            val h = harness()
            refused(h)
            if (editors != "its own") h.store.clear()
            runCurrent()
            if (editors == "the next") h.editor(id(2))
            if (state == "waits for the lock") advanceTimeBy(70_000)
            if (state == "locked") h.vault.lock(VaultLockCause.Manual)
            runCurrent()
            assertEquals(1, h.fieldsWith("typed").size)
            h.operations.delete(id(2))
            runCurrent()
            assertEquals("$editors, $state", emptySet<String>(), h.fieldsWith("typed"))
            h.store.clear()
            runCurrent()
            assertEquals("$editors, $state", 0, h.held().size)
        }
    }

    @Test
    fun aDeletionElsewhereKeepsItUntilItIsSaved() = runTest {
        for (hasLeft in listOf(true, false)) {
            val h = harness()
            refused(h)
            if (hasLeft) h.store.clear()
            h.fakes.store.mutate { secure.clear() }
            advanceTimeBy(3_000)
            assertEquals(setOf("body"), h.fieldsWith("typed"))
            h.fakes.controls.bodyError = null
            advanceTimeBy(3_000)
            assertEquals("typed", h.secureBody(id(2)))
            assertEquals(emptySet<String>(), h.fieldsWith("typed"))
            h.store.clear()
        }
    }

    @Test
    fun theHolderGoesWithTheLastEditorWhenAllIsSaved() = runTest {
        val h = harness()
        val hooks = h.hooks()
        refused(h)
        h.store.clear()
        advanceTimeBy(5_000)
        assertEquals("still offered, and by the lock", setOf("body"), h.fieldsWith("typed"))
        assertEquals(hooks + 1, h.hooks())
        h.fakes.controls.bodyError = null
        advanceTimeBy(3_000)
        assertEquals(0, h.held().size)
        assertEquals(hooks, h.hooks())
    }

    // leftBodies: as body, and

    @Test
    fun textOfAnEarlierEditorIsDroppedAfterHalfAnHourToo() = runTest {
        val h = harness()
        refused(h)
        h.store.clear()
        runCurrent()
        revealed(h).onSecureBodyChange("another")
        advanceTimeBy(1_000)
        assertEquals(setOf("leftBodies"), h.fieldsWith("typed"))
        assertEquals(setOf("body"), h.fieldsWith("another"))
        h.vault.lock(VaultLockCause.LeftApp)
        advanceTimeBy(UnsavedText.LOCKED_TEXT_MILLIS + 1_000)
        assertEquals(emptySet<String>(), h.fieldsWith("typed") + h.fieldsWith("another"))
    }

    // savedLeftBody

    @Test
    fun textThatIsSavedIsForgottenAtTheNextOccasion() = runTest {
        val ends = mapOf<String, suspend (EditorHarness, EditorViewModel) -> Unit>(
            "lock" to { h, _ -> h.vault.lock(VaultLockCause.Manual) },
            "reveal" to { _, next -> next.onReveal() },
            "deleted here" to { h, _ -> h.operations.delete(id(2)) },
            "deleted elsewhere" to { h, _ -> h.fakes.store.mutate { secure.clear() } },
            "next editor" to { h, _ -> h.editor(id(2), ViewModelStore()) },
            "left" to { h, _ -> h.store.clear() },
        )
        for ((name, end) in ends) {
            val h = harness()
            val next = savedLeft(h)
            end(h, next)
            runCurrent()
            assertEquals(name, emptySet<String>(), h.fieldsWith("typed"))
            h.store.clear()
        }
    }

    /** A reveal that saves the text itself: typing over it leaves it a version of its own, and one keystroke ends it. */
    @Test
    fun theFirstKeystrokeEndsIt() = runTest {
        for ((text, bodies) in listOf("typed on" to setOf("typed on"), "new" to setOf("typed", "new"))) {
            val h = harness()
            refused(h)
            h.store.clear()
            runCurrent()
            val next = h.editor(id(2))
            h.fakes.controls.bodyError = null
            next.onReveal()
            runCurrent()
            assertEquals(setOf("savedLeftBody"), h.fieldsWith("typed"))
            next.onSecureBodyChange(text)
            assertEquals(null, h.held()[id(2)]!!.field("savedLeftBody"))
            advanceTimeBy(3_000)
            assertEquals(bodies, h.secureBodies())
            h.store.clear()
        }
    }

    // writing

    @Test
    fun aWriteEndsWithItsAnswer() = runTest {
        for (isDeleted in listOf(true, false)) for (error in listOf(null, VaultError.WriteFailed)) {
            val h = harness()
            val editor = revealed(h)
            h.fakes.controls.latencyMillis = 1_000
            h.fakes.controls.bodyError = error
            editor.onSecureBodyChange("typed")
            advanceTimeBy(500)
            assertEquals(setOf("writing"), h.fieldsWith("typed"))
            // The lock waits for it, so it never is behind one for long.
            val lock = launch { h.vault.lock(VaultLockCause.Manual) }
            if (isDeleted) h.operations.delete(id(2))
            advanceTimeBy(5_000)
            assertTrue(lock.isCompleted)
            val isKept = error != null && !isDeleted
            assertEquals("deleted $isDeleted, $error", if (isKept) setOf("body") else emptySet(), h.fieldsWith("typed"))
            h.store.clear()
        }
    }

    // pending, saving and agreed

    @Test
    fun ordinaryTextForASecureSnippetEndsWithTheLock() = runTest {
        for (hasLeft in listOf(true, false)) {
            val h = harness()
            refusedOrdinary(h)
            if (hasLeft) h.store.clear()
            advanceTimeBy(70_000)
            assertEquals("waits for the lock", setOf("pending"), h.fieldsWith("typed", id(1)))
            h.vault.lock(VaultLockCause.Manual)
            runCurrent()
            assertEquals(setOf("typed"), h.ordinaryBodies())
            assertEquals(emptySet<String>(), h.fieldsWith("typed", id(1)) + h.fieldsWith("hello", id(1)))
            h.store.clear()
        }
    }

    @Test
    fun ordinaryTextEndsWithADeletionHere() = runTest {
        for (hasLeft in listOf(true, false)) for (isPatient in listOf(true, false)) {
            val h = harness()
            refusedOrdinary(h)
            if (hasLeft) h.store.clear()
            if (isPatient) advanceTimeBy(70_000)
            h.operations.delete(id(1))
            runCurrent()
            assertEquals(emptySet<String>(), h.fieldsWith("typed", id(1)) + h.fieldsWith("hello", id(1)))
            h.store.clear()
            runCurrent()
            assertEquals(0, h.held().size)
        }
    }

    @Test
    fun ordinaryTextBringsBackWhatWasDeletedElsewhere() = runTest {
        val h = harness()
        h.fakes.controls.writeError = LibraryError.RecoveryRequired
        h.editor(id(1)).onBodyChange("typed")
        h.store.clear()
        h.fakes.store.mutate { ordinary.clear() }
        advanceTimeBy(70_000)
        assertEquals("ordinary text has no limit", setOf("pending"), h.fieldsWith("typed", id(1)))
        h.fakes.controls.writeError = null
        advanceTimeBy(61_000)
        assertEquals(setOf("typed"), h.ordinaryBodies())
        assertEquals(0, h.held().size)
    }

    /** The body on screen is a secret from then on, whoever made it one. */
    @Test
    fun aBodyThatBecomesSecureIsNowhere() = runTest {
        for (isHere in listOf(true, false)) {
            val h = harness()
            h.fakes.vault.setVault(exists = true)
            val editor = h.editor(id(1))
            h.fakes.library.update(id(1), SnippetEdit(content = "hello, changed elsewhere"))
            runCurrent()
            assertTrue("bodyField" in editor.fieldsWith("hello") && "replacedBodies" in editor.fieldsWith("hello"))
            if (isHere) editor.onSecureChange(true) else h.secureElsewhere()
            advanceTimeBy(1_000)
            assertEquals(true, editor.uiState.value.isSecure)
            assertEquals(emptySet<String>(), editor.fieldsWith("hello") + h.fieldsWith("hello", id(1)))
            h.store.clear()
        }
    }

    @Test
    fun theRevealedBodyEndsWithTheSnippetTheLockAndTheScreen() = runTest {
        val ends = mapOf<String, suspend (EditorHarness, EditorViewModel) -> Unit>(
            "lock" to { h, _ -> h.vault.lock(VaultLockCause.IdleTimeout) },
            "deleted here" to { h, _ -> h.operations.delete(id(2)) },
            "deleted elsewhere" to { h, _ -> h.fakes.store.mutate { secure.clear() } },
            "left" to { h, _ -> h.store.clear() },
        )
        for ((name, end) in ends) {
            val h = harness()
            val editor = revealed(h)
            assertEquals(setOf("securePanel"), editor.fieldsWith("s3cret"))
            end(h, editor)
            runCurrent()
            assertEquals(name, emptySet<String>(), editor.fieldsWith("s3cret") + h.fieldsWith("s3cret"))
            h.store.clear()
        }
    }

    /** Something else keeps the holder: a new name the library does not take. */
    @Test
    fun aRefusedNameKeepsNoBody() = runTest {
        val h = harness()
        savedLeft(h).let {
            h.fakes.controls.writeError = LibraryError.RecoveryRequired
            it.onNameChange("Renamed")
        }
        h.store.clear()
        advanceTimeBy(1_000)
        assertEquals(1, h.held().size)
        assertEquals("saved, and its screen has gone", emptySet<String>(), h.fieldsWith("typed"))

        h.editor(id(1)).onNameChange("Renamed")
        h.store.clear()
        advanceTimeBy(1_000)
        assertEquals(setOf("agreed"), h.fieldsWith("hello", id(1)))
        h.secureElsewhere()
        advanceTimeBy(3_000)
        assertEquals("a secret by now", emptySet<String>(), h.fieldsWith("hello", id(1)))
        h.fakes.controls.writeError = null
        advanceTimeBy(3_000)
        assertEquals(0, h.held().size)
    }

    /** Back in the editor before the last one: it does not type over what that one could not save. */
    @Test
    fun theEditorBeforeTheLastLeavesTheLastOnesText() = runTest {
        val h = harness()
        val first = h.editor(id(2))
        val stores = ViewModelStore()
        h.fakes.controls.bodyError = VaultError.WriteFailed
        revealed(h, stores).onSecureBodyChange("typed")
        stores.clear()
        runCurrent()
        assertEquals(setOf("leftBodies"), h.fieldsWith("typed"))
        first.onReveal()
        runCurrent()
        assertEquals(SecurePanelState.Revealed("typed"), first.securePanel)
        first.onSecureBodyChange("another")
        h.fakes.controls.bodyError = null
        advanceTimeBy(3_000)
        assertEquals(setOf("typed", "another"), h.secureBodies())
        assertEquals("another", h.secureBody(id(2)))
    }

    // Only one editor shows the body

    /** What the older one has not saved yet, or could not, is what the newer one goes on with. */
    @Test
    fun anEditorThatOpensTakesTheBodyFromTheOneBefore() = runTest {
        for (isRefused in listOf(false, true)) {
            val h = harness()
            val stores = ViewModelStore()
            val old = revealed(h, stores)
            if (isRefused) h.fakes.controls.bodyError = VaultError.WriteFailed
            old.onSecureBodyChange("typed")
            if (isRefused) advanceTimeBy(1_000)
            val next = h.editor(id(2))
            assertEquals(SecurePanelState.Locked(), old.securePanel)
            assertEquals(setOf("leftBodies"), h.fieldsWith("typed"))
            next.onReveal()
            runCurrent()
            assertEquals(SecurePanelState.Revealed("typed"), next.securePanel)
            next.onSecureBodyChange("typed on")
            h.fakes.controls.bodyError = null
            advanceTimeBy(3_000)
            assertEquals("refused $isRefused", setOf("typed on"), h.secureBodies())
            stores.clear()
            h.store.clear()
        }
    }

    /** Its own text it may replace, as if it had never been locked: that makes no second version. */
    @Test
    fun anEditorThatRevealsAgainGoesOnWithItsOwnText() = runTest {
        val h = harness()
        val editor = refused(h)
        editor.onMenuOpened()
        editor.onReveal()
        runCurrent()
        assertEquals(SecurePanelState.Revealed("typed"), editor.securePanel)
        editor.onSecureBodyChange("new")
        h.fakes.controls.bodyError = null
        advanceTimeBy(3_000)
        assertEquals(setOf("new"), h.secureBodies())
    }

    /** Also without a reveal in the newer one. */
    @Test
    fun theOlderEditorsTypingIsSavedWhenAnotherOpens() = runTest {
        val h = harness()
        revealed(h, ViewModelStore()).onSecureBodyChange("typed")
        h.editor(id(2))
        advanceTimeBy(3_000)
        assertEquals("typed", h.secureBody(id(2)))
    }

    /** Both are open, and the body is revealed in one and then in the other, whichever is older. */
    @Test
    fun aRevealTakesTheBodyFromTheOtherEditor() = runTest {
        for (isOlderLast in listOf(true, false)) for (isRefused in listOf(false, true)) {
            val h = harness()
            val stores = List(2) { ViewModelStore() }
            val editors = stores.map { h.editor(id(2), it) }.let { if (isOlderLast) it.reversed() else it }
            editors[0].onReveal()
            runCurrent()
            if (isRefused) h.fakes.controls.bodyError = VaultError.WriteFailed
            editors[0].onSecureBodyChange("typed")
            editors[1].onReveal()
            runCurrent()
            assertEquals(SecurePanelState.Locked(), editors[0].securePanel)
            assertEquals(SecurePanelState.Revealed("typed"), editors[1].securePanel)
            // Not the text of the one that goes: it stays where it is shown.
            stores[if (isOlderLast) 1 else 0].clear()
            editors[1].onSecureBodyChange("another")
            h.fakes.controls.bodyError = null
            advanceTimeBy(5_000)
            assertEquals("another", h.secureBody(id(2)))
            assertEquals("older last $isOlderLast, refused $isRefused", setOf("typed", "another"), h.secureBodies())
            stores.forEach(ViewModelStore::clear)
        }
    }

    /** The answer to the first prompt comes after the second editor asked for the body as well. */
    @Test
    fun twoRevealsAtOnceShowItInTheLastOne() = runTest {
        val h = harness()
        val editors = List(2) { h.editor(id(2), ViewModelStore()) }
        h.fakes.controls.latencyMillis = 1_000
        editors[1].onReveal()
        advanceTimeBy(500)
        editors[0].onReveal()
        advanceTimeBy(5_000)
        assertEquals(listOf(SecurePanelState.Revealed("s3cret"), SecurePanelState.Locked()), editors.map { it.securePanel })
    }

    /** Editors of a secure snippet reveal, type, lock and go in any order: one shows the body at a time, and no word is lost. */
    @Test
    fun noOrderOfRevealsLosesAWordOfASecureSnippet() {
        val failures = ArrayList<String>()
        for (seed in 1..SEEDS) runTest(main.dispatcher) {
            val random = Random(seed)
            val h = harness()
            val hooks = h.hooks()
            val log = ArrayList<String>()
            val open = ArrayList<Pair<ViewModelStore, EditorViewModel>>()
            val typed = ArrayList<String>()
            val problems = ArrayList<String>()
            fun word() = "w${typed.size + 1}w".also(typed::add)
            repeat(20) {
                val index = if (open.isEmpty()) -1 else random.nextInt(open.size)
                val editor = open.getOrNull(index)?.second
                when (random.nextInt(15)) {
                    0, 1 -> ViewModelStore().let { open += it to h.editor(id(2), it); log += "open" }
                    2 -> if (editor != null) { open.removeAt(index).first.clear(); log += "close $index" }
                    3, 4, 5 -> if (editor != null) { launch { editor.onReveal() }; log += "reveal $index" }
                    6, 7, 8, 9 -> open.forEachIndexed { at, (_, shown) ->
                        val panel = shown.securePanel as? SecurePanelState.Revealed ?: return@forEachIndexed
                        word().let { shown.onSecureBodyChange("${panel.body} $it"); log += "type $it in $at" }
                    }
                    10 -> { launch { h.vault.lock(VaultLockCause.LeftApp) }; log += "lock" }
                    11 -> { h.fakes.controls.bodyError = listOf(null, VaultError.WriteFailed).random(random); log += "vault ${h.fakes.controls.bodyError}" }
                    12 -> { h.fakes.controls.latencyMillis = listOf(0L, 700L, 5_000L).random(random); log += "latency ${h.fakes.controls.latencyMillis}" }
                    13 -> if (editor != null) { editor.onLock(); log += "lock $index" }
                    14 -> word().let { h.changeSecureBody(id(2), "${h.secureBody(id(2))} $it"); log += "elsewhere $it" }
                }
                advanceTimeBy(random.nextLong(1, if (random.nextInt(6) == 0) 90_000 else 2_500))
                runCurrent()
                if (open.count { it.second.securePanel is SecurePanelState.Revealed } > 1) problems += "shown twice after ${log.size}"
            }
            h.fakes.controls.apply { bodyError = null; latencyMillis = 0 }
            while (open.isNotEmpty()) open.removeAt(0).first.clear()
            advanceTimeBy(65_000)
            // After its tries the holder waits for this, also when a last save has emptied it.
            h.vault.lock(VaultLockCause.Manual)
            advanceTimeBy(1_000)
            h.vault.unlock("")
            advanceTimeBy(65_000)
            val stored = h.secureBodies().flatMapTo(HashSet()) { it.split(' ') }
            if (typed.any { it !in stored }) problems += "lost ${typed.filter { it !in stored }}"
            if (h.held().isNotEmpty() || h.hooks() != hooks) problems += "held ${h.held().size}, hooks ${h.hooks() - hooks}"
            if (problems.isNotEmpty()) failures += "seed $seed: $problems\n  ${log.joinToString("\n  ")}\n  ${h.secureBodies()}"
        }
        assertTrue("${failures.size} of $SEEDS\n${failures.minByOrNull { it.length }}", failures.isEmpty())
    }

    // What the refusal of the rest leaves

    /** The vault takes the text and not the new name: the copy is the user's from then on. */
    @Test
    fun textThatWasKeptIsNotOfferedWithTheRest() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        h.fakes.controls.writeError = LibraryError.RecoveryRequired
        editor.onBodyChange("typed")
        editor.onNameChange("Renamed")
        advanceTimeBy(1_000)
        h.secureElsewhere()
        h.fakes.controls.writeError = null
        advanceTimeBy(3_000)
        val copy = h.unseen().single() as EditorNotice.KeptAsOrdinary
        assertTrue("the copy has the name it was typed under", h.stored(copy.copyId)!!.name.startsWith("Renamed (conflict"))
        assertEquals("Renamed", h.stored(id(1))?.name)
        assertEquals(emptySet<String>(), h.fieldsWith("typed", id(1)))
    }

    private fun EditorHarness.unseen() = fakes.settings.editorNotices.value

    // Random orders

    /**
     * Editors of an ordinary snippet overlap while the library and the vault are slow, refuse and lock,
     * and another device edits, secures and unsecures it: every word is somewhere at the end, no secret
     * one in the clear, and nothing stays in memory.
     */
    @Test
    fun noOrderOfEditorsLosesOrKeepsAWordOfAnOrdinarySnippet() {
        val failures = ArrayList<String>()
        for (seed in 1..SEEDS) runTest(main.dispatcher) {
            val random = Random(seed)
            val h = harness()
            h.fakes.vault.setVault(exists = true)
            val hooks = h.hooks()
            val log = ArrayList<String>()
            val open = ArrayList<Pair<ViewModelStore, EditorViewModel>>()
            val typed = ArrayList<String>()
            val secret = HashSet<String>()
            val problems = ArrayList<String>()
            fun word() = "w${typed.size + 1}w".also(typed::add)
            fun close(index: Int) = open.removeAt(index).first.clear()
            repeat(20) {
                val newest = open.lastOrNull()?.second
                when (random.nextInt(18)) {
                    0, 1 -> ViewModelStore().let { open += it to h.editor(id(1), it); log += "open" }
                    2 -> if (open.isNotEmpty()) { close(0); log += "close the oldest" }
                    3 -> if (open.isNotEmpty()) { close(open.lastIndex); log += "close the newest" }
                    4, 5, 6, 7, 8 -> if (newest != null) {
                        val panel = newest.securePanel
                        if (panel is SecurePanelState.Revealed) {
                            word().let { newest.onSecureBodyChange("${panel.body} $it"); secret += it; log += "type secret $it" }
                        } else if (!newest.uiState.value.isSecure) {
                            word().let { newest.onBodyChange("${newest.body} $it"); log += "type $it" }
                        }
                    }
                    9 -> newest?.let { it.onNameChange("${it.name}+"); log += "rename" }
                    10 -> newest?.let { launch { it.onReveal() }; log += "reveal" }
                    11 -> { launch { h.vault.lock(VaultLockCause.LeftApp) }; log += "lock" }
                    12 -> { launch { h.vault.unlock("") }; log += "unlock" }
                    13 -> { h.fakes.controls.bodyError = listOf(null, VaultError.WriteFailed).random(random); log += "vault ${h.fakes.controls.bodyError}" }
                    14 -> { h.fakes.controls.writeError = listOf(null, LibraryError.RecoveryRequired).random(random); log += "library ${h.fakes.controls.writeError}" }
                    15 -> { h.fakes.controls.latencyMillis = listOf(0L, 700L, 5_000L).random(random); log += "latency ${h.fakes.controls.latencyMillis}" }
                    16 -> h.fakes.store.mutate {
                        val index = ordinaryIndex(id(1))
                        if (index >= 0) {
                            ordinary.removeAt(index).let { secure[it.id] = FakeSecureRecord(it.copy(content = ""), it.content) }
                            log += "secure elsewhere"
                        } else {
                            val record = secure.remove(id(1))!!
                            ordinary.add(record.shell.copy(content = record.body))
                            secret -= record.body.split(' ').toSet()
                            log += "ordinary elsewhere"
                        }
                    }
                    17 -> h.fakes.store.mutate {
                        val index = ordinaryIndex(id(1))
                        val word = word()
                        if (index >= 0) {
                            ordinary[index] = ordinary[index].let { it.copy(content = "${it.content} $word", updatedAt = it.updatedAt + 1) }
                        } else {
                            secret += word
                            secure[id(1)] = secure.getValue(id(1)).let { it.copy(shell = it.shell.copy(updatedAt = it.shell.updatedAt + 1), body = "${it.body} $word") }
                        }
                        log += "elsewhere $word"
                    }
                }
                advanceTimeBy(random.nextLong(1, if (random.nextInt(6) == 0) 90_000 else 2_500))
                runCurrent()
                if (h.vault.state.value is VaultState.Locked && open.any { it.second.securePanel is SecurePanelState.Revealed }) problems += "shown behind the lock"
                if (h.vault.state.value is VaultState.Locked && h.held()[id(1)]?.field("savedLeftBody") != null) problems += "a saved body behind the lock"
            }
            h.fakes.controls.apply { bodyError = null; writeError = null; latencyMillis = 0 }
            while (open.isNotEmpty()) close(0)
            advanceTimeBy(65_000)
            h.vault.lock(VaultLockCause.Manual)
            advanceTimeBy(1_000)
            h.vault.unlock("")
            advanceTimeBy(65_000)
            val clear = h.ordinaryBodies().flatMapTo(HashSet()) { it.split(' ') }
            val stored = clear + h.secureBodies().flatMap { it.split(' ') }
            if (typed.any { it !in stored }) problems += "lost ${typed.filter { it !in stored }}"
            if (secret.any { it in clear }) problems += "in the clear ${secret.filter { it in clear }}"
            if (h.held().isNotEmpty() || h.hooks() != hooks) problems += "held ${h.held().size}, hooks ${h.hooks() - hooks}"
            if (problems.isNotEmpty()) failures += "seed $seed: $problems\n  ${log.joinToString("\n  ")}\n  ${h.ordinaryBodies()} ${h.secureBodies()}"
        }
        assertTrue("${failures.size} of $SEEDS\n${failures.minByOrNull { it.length }}", failures.isEmpty())
    }

    private companion object {
        const val SEEDS = 1_000
        val PLAINTEXT = setOf("pending", "saving", "agreed", "body", "leftBodies", "savedLeftBody", "writing")
        val NO_PLAINTEXT = setOf(
            "id", "all", "editors", "shownIn", "isSecure", "isGone", "typedOver", "bodyVersion", "editingSince", "bodyEditingSince", "lockedSince",
            "isRefusedByVault", "editError", "bodyError", "editMutex", "bodyMutex", "offeringEdit", "offeringBody", "preLockHook", "pendingEdit",
        )
    }
}
