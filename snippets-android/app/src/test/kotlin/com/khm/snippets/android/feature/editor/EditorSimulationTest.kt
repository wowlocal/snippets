package com.khm.snippets.android.feature.editor

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.fake.FakeSecureRecord
import com.khm.snippets.android.testing.EditorHarness
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.android.ui.model.SecurePanelState
import com.khm.snippets.core.model.Snippet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.random.Random

/**
 * Random orders of typing, tagging, saving, saves that the library or the vault refuses, changes from
 * another device, deletions here and there, conversions, locks, leaving and coming back in a new
 * editor, against a simple model.
 *
 * Every change appends a word of its own to the body it was made on, here and on the other device.
 * A body is then the history it came from, and the model needs no merge: at the end every word is
 * in some body, unless the user deleted a snippet that had it; a copy whose words are all in the
 * snippet beside it was needless; and a word typed into a secure body is in no ordinary one. Every
 * tag is new as well, and is on the snippet at the end unless that was deleted since.
 */
class EditorSimulationTest {
    @get:Rule val main = MainDispatcherRule()

    private class Run(val scope: TestScope, seed: Int) {
        val random = Random(seed)
        val h = EditorHarness(scope).also {
            it.fakes.seed(listOf(seed(snippet(1, name = "Mail", keyword = "mail", content = "w0"))))
            it.fakes.vault.setVault(exists = true)
        }
        val log = ArrayList<String>()

        /** Where the screens call from: calls made one after the other arrive in that order. */
        private val ui = CoroutineScope(Dispatchers.Main.immediate)
        private var editor: EditorViewModel? = null
        private var drawnVersion = 0
        private var drawn = ""
        private var wasConverted = false
        private var halfTyped: String? = null
        private var words = 0

        /** Words that have to be somewhere, and words that were typed into a secure body. */
        val kept = sortedSetOf("w0")
        val secret = HashSet<String>()

        /** Bodies that were beside the snippet before it was deleted here and came back: no copies of what it is now. */
        private val older = HashSet<String>()

        /** Tags the snippet has to have. */
        val tags = sortedSetOf<String>()

        private fun word() = "w${++words}"
        private fun wordsOf(text: String) = text.split(' ').filter { it.isNotEmpty() }
        private fun ordinary(): Snippet? = h.stored(id(1))?.takeIf { h.fakes.library.snapshot.value.entry(id(1))?.isSecure == false }
        private fun main(): String? = h.fakes.store.read { ordinary.firstOrNull { it.id == id(1) }?.content ?: secure[id(1)]?.body }
        private fun say(what: String) { log += "${scope.testScheduler.currentTime} $what" }

        private fun open(): EditorViewModel? {
            if (editor == null && h.stored(id(1)) != null) {
                editor = h.editor(id(1))
                draw()
                say("open")
            }
            return editor
        }

        private fun draw() {
            drawnVersion = editor?.textVersion ?: 0
            drawn = editor?.body ?: ""
            wasConverted = false
        }

        private fun typeTag(isCommitted: Boolean) {
            val editor = open() ?: return
            if (h.stored(id(1)) == null || editor.uiState.value.status != EditorStatus.Ready) return
            val tag = "t${++words}"
            editor.onTagInputChange(tag)
            if (isCommitted) editor.onTagCommit()
            // One input holds one half-typed tag; the next one takes its place.
            halfTyped = if (isCommitted) null else tag
            if (isCommitted) tags += tag
            say("tag $tag${if (isCommitted) "" else " half"}")
        }

        private fun tagElsewhere() = h.fakes.store.mutate {
            val tag = "t${++words}"
            val index = ordinaryIndex(id(1))
            if (index >= 0) {
                ordinary[index] = ordinary[index].let { it.copy(tags = it.tags + tag, updatedAt = it.updatedAt + 1) }
            } else {
                val record = secure[id(1)] ?: return@mutate
                secure[id(1)] = record.copy(shell = record.shell.let { it.copy(tags = it.tags + tag, updatedAt = it.updatedAt + 1) })
            }
            say("tag elsewhere $tag")
            tags += tag
        }

        fun leave() {
            say("leave")
            // Leaving commits it, unless the editor said that the snippet is deleted.
            if (editor?.uiState?.value?.status == EditorStatus.Ready && h.stored(id(1)) != null) halfTyped?.let { tags += it }
            halfTyped = null
            h.store.clear()
            editor = null
        }

        /**
         * At once, before the last save; or some time later, up to so late that refused text is not
         * offered any more and the vault has locked by itself.
         */
        private fun leaveAndComeBack() {
            leave()
            when (random.nextInt(5)) {
                0, 1 -> Unit
                2, 3 -> scope.advanceTimeBy(random.nextLong(1, 4_000))
                4 -> scope.advanceTimeBy(random.nextLong(4_000, 400_000))
            }
            open()
            if (random.nextBoolean()) editor?.onReveal()
        }

        private fun allowWrites() {
            h.fakes.controls.writeError = null
            h.fakes.controls.bodyError = null
        }

        /** @param isLate the field was not drawn again since the last change from elsewhere. */
        private fun type(isLate: Boolean) {
            val editor = open() ?: return
            val panel = editor.securePanel
            if (panel is SecurePanelState.Revealed) {
                val word = word()
                editor.onSecureBodyChange("${panel.body} $word")
                kept += word
                secret += word
                say("type secure $word")
                return
            }
            // A field is drawn again within a frame: it is a few changes behind, and none of them a conversion.
            if (!isLate || editor.textVersion - drawnVersion > 3 || wasConverted) draw()
            if (editor.uiState.value.isSecure || h.stored(id(1)) == null || editor.uiState.value.isConverting || drawn.isEmpty()) return
            val word = word()
            val text = "$drawn $word"
            editor.onBodyChange(TextFieldValue(text, TextRange(text.length)), drawnVersion)
            if (editor.body != text) return
            kept += word
            draw()
            say("type $word${if (isLate) " late" else ""}")
        }

        private fun changeElsewhere() {
            val word = word()
            say("elsewhere $word")
            h.fakes.store.mutate {
                val index = ordinaryIndex(id(1))
                if (index >= 0) {
                    ordinary[index] = ordinary[index].let { it.copy(content = "${it.content} $word", updatedAt = it.updatedAt + 1) }
                } else {
                    val record = secure[id(1)] ?: return@mutate
                    secure[id(1)] = record.copy(shell = record.shell.copy(updatedAt = record.shell.updatedAt + 1), body = "${record.body} $word")
                    secret += word
                }
                kept += word
            }
        }

        private fun renameElsewhere() = h.fakes.store.mutate {
            say("rename elsewhere")
            val index = ordinaryIndex(id(1))
            if (index >= 0) ordinary[index] = ordinary[index].let { it.copy(name = "${it.name}+", updatedAt = it.updatedAt + 1) }
        }

        private fun deleteElsewhere() = h.fakes.store.mutate {
            say("delete elsewhere")
            val index = ordinaryIndex(id(1))
            val body = if (index >= 0) ordinary.removeAt(index).content else secure.remove(id(1))?.body ?: return@mutate
            kept -= wordsOf(body).toSet()
            tags.clear()
        }

        private fun convertElsewhere() = h.fakes.store.mutate {
            wasConverted = true
            val index = ordinaryIndex(id(1))
            if (index >= 0) {
                say("secure elsewhere")
                val moved = ordinary.removeAt(index)
                secure[moved.id] = FakeSecureRecord(moved.copy(content = "", updatedAt = moved.updatedAt + 1), moved.content)
            } else {
                val record = secure.remove(id(1)) ?: return@mutate
                say("ordinary elsewhere")
                ordinary.add(record.shell.copy(content = record.body, updatedAt = record.shell.updatedAt + 1))
                secret -= wordsOf(record.body).toSet()
            }
        }

        private fun convertHere() {
            val editor = open() ?: return
            if (h.stored(id(1)) == null || editor.uiState.value.isSecure || editor.uiState.value.isConverting) return
            say("secure here")
            wasConverted = true
            editor.onSecureChange(true)
        }

        fun deleteHere() {
            if (h.stored(id(1)) == null) return
            say("delete here")
            allowWrites()
            ui.launch { h.operations.delete(id(1)) }
        }

        /** Another device had changed it before it heard of the deletion: the change wins, and sync brings it back. */
        private fun deleteHereAndBringBack() {
            val isSecure = ordinary() == null
            val body = main() ?: return
            deleteHere()
            scope.advanceTimeBy(1_000)
            if (random.nextBoolean()) leave()
            // The user deleted what was typed as well, saved or not. What is still there are copies.
            val copies = bodies().toList().flatten().flatMapTo(HashSet(), ::wordsOf)
            kept.retainAll(copies)
            older += bodies().toList().flatten()
            tags.clear()
            val word = word()
            say("back with $word")
            h.fakes.store.mutate {
                val shell = snippet(1, name = "Mail", keyword = "mail", content = "")
                if (isSecure) secure[id(1)] = FakeSecureRecord(shell, "$body $word") else ordinary.add(shell.copy(content = "$body $word"))
            }
            if (isSecure) secret += word
            wasConverted = true
            kept += wordsOf(body) + word
        }

        fun step() {
            when (random.nextInt(26)) {
                in 0..5 -> type(isLate = false)
                6, 7 -> type(isLate = true)
                8, 9 -> changeElsewhere()
                10 -> renameElsewhere()
                11 -> if (random.nextInt(3) == 0) deleteElsewhere()
                12 -> if (random.nextInt(2) == 0) convertElsewhere()
                13 -> if (random.nextInt(2) == 0) convertHere()
                14 -> open()?.let { say("reveal"); it.onReveal() }
                15 -> ui.launch { say("lock"); h.vault.lock(VaultLockCause.Manual) }
                16 -> leaveAndComeBack()
                17 -> open()?.let { say("blur"); it.onFieldFocusChanged(EditorField.Body, false) }
                18 -> {
                    h.fakes.controls.writeError = if (random.nextBoolean()) LibraryError.RecoveryRequired else null
                    say("refusing ${h.fakes.controls.writeError != null}")
                }
                20, 21 -> typeTag(isCommitted = random.nextBoolean())
                22 -> tagElsewhere()
                23, 24 -> {
                    h.fakes.controls.bodyError = listOf(null, VaultError.WriteFailed, VaultError.Unknown).random(random)
                    say("vault ${h.fakes.controls.bodyError}")
                }
                25 -> if (random.nextInt(2) == 0) deleteHereAndBringBack()
                19 -> {
                    // Calls to the library take effect in the order they were made: none may overtake another.
                    scope.advanceTimeBy(1_000)
                    h.fakes.controls.latencyMillis = listOf(0L, 0L, 20L, 400L).random(random)
                    say("latency ${h.fakes.controls.latencyMillis}")
                }
            }
            when (random.nextInt(4)) {
                0 -> Unit
                1 -> scope.runCurrent()
                else -> scope.advanceTimeBy(random.nextLong(1, 900))
            }
        }

        fun settle() {
            allowWrites()
            // Text that waits for the lock or for the key gets it.
            ui.launch {
                h.vault.lock(VaultLockCause.Manual)
                h.vault.unlock("")
            }
            // Refused for long, an edit is offered every minute.
            scope.advanceTimeBy(65_000)
            scope.runCurrent()
        }

        fun bodies(): Pair<List<String>, List<String>> = h.fakes.store.read { ordinary.map { it.content } to secure.values.map { it.body } }

        fun check() {
            val (ordinary, secure) = bodies()
            val stored = (ordinary + secure).flatMapTo(HashSet(), ::wordsOf)
            assertEquals("lost", emptyList<String>(), kept.filter { it !in stored })
            assertEquals("in the clear", emptyList<String>(), secret.filter { word -> ordinary.any { word in wordsOf(it) } })
            val main = main()
            if (main != null) {
                val needless = (ordinary + secure).filter { it != main && it !in older && wordsOf(main).containsAll(wordsOf(it)) }
                assertEquals("needless copies beside '$main'", emptyList<String>(), needless)
            }
            assertEquals("the same body twice", (ordinary + secure).size, (ordinary + secure).toSet().size)
            val snippet = h.stored(id(1)) ?: return
            assertEquals("tags lost", emptyList<String>(), tags.filter { it !in snippet.tags })
            editor?.let {
                assertEquals("on screen", ordinary()?.content ?: "", it.body)
                assertEquals("tags on screen", snippet.tags, it.uiState.value.tags.map { tag -> tag.name })
            }
        }
    }

    private fun simulate(seeds: IntRange, steps: Int, end: (Run) -> Unit) {
        val failures = ArrayList<String>()
        for (seed in seeds) runTest(main.dispatcher) {
            val run = Run(this, seed)
            repeat(steps) { run.step() }
            end(run)
            try {
                run.check()
            } catch (failure: AssertionError) {
                failures += "seed $seed: ${failure.message}\n  ${run.log.joinToString("\n  ")}\n  ${run.bodies()}"
            }
            run.leave()
        }
        assertTrue("${failures.size} failed\n${failures.sortedBy { it.length }.take(4).joinToString("\n")}\n${failures.take(400).map { it.lineSequence().first() }.joinToString("\n")}", failures.isEmpty())
    }

    @Test
    fun noOrderOfEventsLosesAWordOrMakesANeedlessCopy() = simulate(1..SEEDS, 14) { it.settle() }

    @Test
    fun leavingAtAnyMomentLosesNothing() = simulate(1..SEEDS, 9) {
        it.leave()
        it.settle()
    }

    /** What is deleted here stays deleted, whatever was being typed or saved. */
    @Test
    fun aDeletionHereIsFinal() = simulate(1..SEEDS, 9) { run ->
        val there = run.h.stored(id(1)) != null
        run.deleteHere()
        run.scope.runCurrent()
        if (run.random.nextBoolean()) run.leave()
        run.settle()
        if (there) assertEquals(run.log.joinToString("\n"), null, run.h.stored(id(1)))
        run.kept.clear()
        run.tags.clear()
    }

    private companion object {
        const val SEEDS = 1_500
    }
}
