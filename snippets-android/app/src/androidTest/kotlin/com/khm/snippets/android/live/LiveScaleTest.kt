package com.khm.snippets.android.live

import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.view.Choreographer
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.data.KeywordDraft
import com.khm.snippets.android.data.LibraryQuery
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.feature.editor.EditorViewModel
import com.khm.snippets.core.model.Snippet
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import androidx.compose.ui.text.input.TextFieldValue

/**
 * How long a change takes in a large library. The numbers go to the instrumentation output
 * (`scale: …`); the assertions are generous, they catch a change of the order of magnitude.
 */
@RunWith(AndroidJUnit4::class)
class LiveScaleTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val app by lazy { LiveApp(rule) }

    @After
    fun close() = app.close()

    private fun library(count: Int) = List(count) { n ->
        Snippet(
            id = UUID(0x4000L, Long.MIN_VALUE + n), name = "Snippet number $n", keyword = "key-$n", content = "Line one of $n\n" + "lorem ipsum dolor ".repeat(12),
            tags = listOf("tag${n % 40}", "group${n % 7}"), isEnabled = n % 5 != 0, createdAt = n.toDouble(), updatedAt = n.toDouble(),
        )
    }

    private fun report(text: String) = app.instrumentation.sendStatus(0, Bundle().apply { putString("scale", text) })

    private inline fun millis(times: Int, block: (Int) -> Unit): Pair<Double, Double> {
        val each = DoubleArray(times) { n ->
            val start = SystemClock.elapsedRealtimeNanos()
            block(n)
            (SystemClock.elapsedRealtimeNanos() - start) / 1e6
        }.sorted()
        return each[times / 2] to each.last()
    }

    private fun measure(count: Int) {
        app.launch()
        runBlocking { app.container.library.importSnippets(library(count)) }
        runBlocking { app.container.library.flush() }
        val size = java.io.File(app.root, "snippets.json").length() / 1024
        val opening = SystemClock.elapsedRealtime()
        app.launch()
        report("$count snippets, $size KB, ready ${SystemClock.elapsedRealtime() - opening} ms after launch")
        assertEquals(count, app.entries().size)

        val library = app.container.library
        val id = app.entries()[count / 2].id
        val (change, changeWorst) = millis(15) { n -> runBlocking { library.update(id, SnippetEdit(content = "edit $n")) } }
        val (write, writeWorst) = millis(8) { n ->
            runBlocking {
                library.update(id, SnippetEdit(content = "write $n"))
                library.flush()
            }
        }
        val engine = app.container.newQueryEngine()
        val (search, searchWorst) = millis(5) { n -> runBlocking { engine.search(library.snapshot.value, LibraryQuery("line ${n + 1}")) } }
        report("$count: change shown %.0f (worst %.0f), change on disk %.0f (%.0f), search %.0f (%.0f) ms".format(change, changeWorst, write, writeWorst, search, searchWorst))

        // What one keystroke costs the main thread, and the longest gap between frames while the
        // library is saved behind it.
        lateinit var editor: EditorViewModel
        app.instrumentation.runOnMainSync {
            editor = EditorViewModel.factory(app.container, id, "[clip]").create(EditorViewModel::class.java, androidx.lifecycle.viewmodel.CreationExtras.Empty)
        }
        val keys = ArrayList<Double>()
        val gaps = ArrayList<Double>()
        var last = 0L
        val frames = object : Choreographer.FrameCallback {
            override fun doFrame(now: Long) {
                if (last != 0L) gaps += (now - last) / 1e6
                last = now
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        app.instrumentation.runOnMainSync { Choreographer.getInstance().postFrameCallback(frames) }
        val garbage = Debug.getRuntimeStat("art.gc.gc-count").toLong()
        repeat(40) { n ->
            app.instrumentation.runOnMainSync {
                val start = SystemClock.elapsedRealtimeNanos()
                editor.onBodyChange(TextFieldValue("typing character number $n"), editor.textVersion)
                keys += (SystemClock.elapsedRealtimeNanos() - start) / 1e6
            }
            Thread.sleep(90)
        }
        repeat(10) { n ->
            app.instrumentation.runOnMainSync {
                val start = SystemClock.elapsedRealtimeNanos()
                editor.onKeywordSuggestion("key-$n")
                keys += (SystemClock.elapsedRealtimeNanos() - start) / 1e6
            }
            Thread.sleep(90)
        }
        app.instrumentation.runOnMainSync { Choreographer.getInstance().removeFrameCallback(frames) }
        keys.sort()
        gaps.sort()
        report(
            "$count: keystroke on the main thread %.1f (worst %.1f) ms, frame gap median %.0f, 95%% %.0f, worst %.0f ms, %d collections".format(
                keys[keys.size / 2], keys.last(), gaps[gaps.size / 2], gaps[gaps.size * 95 / 100], gaps.last(),
                Debug.getRuntimeStat("art.gc.gc-count").toLong() - garbage,
            ),
        )
        assertTrue("a keystroke blocks the main thread for ${keys[keys.size / 2]} ms", keys[keys.size / 2] < 50)
    }

    @Test fun aThousandSnippets() = measure(1_000)

    @Test fun tenThousandSnippets() = measure(10_000)
}
