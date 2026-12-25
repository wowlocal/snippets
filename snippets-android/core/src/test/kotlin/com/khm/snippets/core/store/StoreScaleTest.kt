package com.khm.snippets.core.store

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.state.DurableFileIo
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 10,000 snippets of about half a kilobyte. The bounds are loose on purpose: they catch
 * something quadratic, not a slow machine. The times are printed for the port's report.
 */
class StoreScaleTest {

    private val times = LinkedHashMap<String, Double>()

    private suspend fun <T> timed(what: String, count: Int = 1, block: suspend () -> T): T {
        val started = System.nanoTime()
        val result = block()
        times[what] = (System.nanoTime() - started) / 1e6 / count
        return result
    }

    @Test fun tenThousandSnippets() = storeTest("scale", StoreFixture.PATIENT) { f ->
        val body = "A line of ordinary text, with an umlaut: ü. ".repeat(10)
        val library = (1..10_000).map {
            Snippet(
                id = UUID(0x4000L + it, Long.MIN_VALUE + it), name = "Snippet $it", keyword = "keyword-$it", content = "$it $body",
                tags = listOf("tag ${it % 50}"), createdAt = 700_000_000.0 + it, updatedAt = 700_000_000.0 + it,
            )
        }
        f.seed(library)
        f.opened() // Warm-up, as an app that has run for a while.
        val store = f.process(DurableFileIo.Default)
        timed("load") { store.load() }
        assertEquals(library, store.ordinary)

        timed("edit", 200) { repeat(200) { store.update(library[5_000].id, SnippetChanges(content = "text $it")).value() } }
        timed("flush") { store.saved() }
        timed("flush, nothing to do", 100) { repeat(100) { store.saved() } }
        timed("pin", 50) { repeat(50) { store.setPinned(library[it].id, true).value() } }
        store.saved()
        timed("read for sync") { store.readForSync { it.snippets.size }.value() }
        timed("remote round of 100") {
            store.changeOnDisk(ChangeOrigin.REMOTE_SYNC) {
                val changed = store.state.value.ordinary.mapIndexed { index, snippet -> if (index < 100) snippet.copy(name = "remote") else snippet }
                f.seed(changed)
            }.value()
        }
        assertEquals("remote", store.ordinary.first().name)
        timed("import of 10,000 over 10,000") { store.importSnippets(library).value() }
        timed("undo") { store.undo().value() }
        store.saved()
        assertEquals(store.ordinary, f.disk())
        println("StoreScaleTest, ms: " + times.entries.joinToString { "${it.key} %.2f".format(it.value) })
        assertTrue(times.getValue("edit") < 50 && times.getValue("flush, nothing to do") < 50, "$times")
        assertTrue(times.values.all { it < 10_000 }, "$times")
    }
}
