package com.khm.snippets.core.review.utilities

import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.placeholders.RaycastPlaceholders
import com.khm.snippets.core.search.SnippetSearchIndex
import org.junit.Test
import java.lang.management.ManagementFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Text that somebody else wrote must cost time in proportion to its length. Each case is
 * run at a size and at four times that size, and the CPU time of this thread is compared:
 * about 4 for linear work, about 16 for quadratic work, whatever else the machine does.
 */
class HostileInputGrowthTest {

    private val threads = ManagementFactory.getThreadMXBean()

    private fun cpuMillis(block: () -> Unit): Double = (1..3).minOf {
        val before = threads.currentThreadCpuTime
        block()
        (threads.currentThreadCpuTime - before) / 1e6
    }

    private fun assertLinear(what: String, size: Int, run: (Int) -> Unit) {
        run(size)
        val small = cpuMillis { run(size) }
        val large = cpuMillis { run(size * 4) }
        println("$what: %.1f ms at %d, %.1f ms at %d, ratio %.1f".format(small, size, large, size * 4, large / small))
        assertTrue(large < 50 || large / small < 9, "$what: four times the input costs ${(large / small).toInt()} times the time ($large ms)")
    }

    @Test
    fun `tags of a creation link`() = assertLinear("Cyrillic tags", 1_500) { count ->
        val tags = SnippetDeepLink.snippet("snippets://new?content=x&tags=" + "\u044F,".repeat(count)).tags
        assertEquals(listOf("\u044F"), tags)
    }

    @Test
    fun `query items without a value`() = assertLinear("empty query items", 50_000) { count ->
        assertEquals("x", SnippetDeepLink.snippet("snippets://new?content=x" + "&".repeat(count)).content)
    }

    @Test
    fun `an international host`() = assertLinear("distinct host characters", 5_000) { count ->
        assertEquals(false, SnippetDeepLink.canHandle("snippets://" + String(CharArray(count) { (0x4E00 + it).toChar() })))
    }

    private fun search(body: String, query: String): Int =
        SnippetSearchIndex().results(listOf(Snippet(name = "n", keyword = "", content = body)), query, emptySet()).size

    @Test
    fun `an emoji searched in a body full of its skin tones`() = assertLinear("emoji half matches", 1_000) { count ->
        assertEquals(0, search("\uD83D\uDC4D\uD83C\uDFFD".repeat(count), "\uD83D\uDC4D"))
    }

    @Test
    fun `one consonant searched in Hindi text`() = assertLinear("Hindi half matches", 1_000) { count ->
        // Every HA carries a spacing vowel sign, so the bare consonant is never a whole Character.
        assertEquals(0, search("\u0939\u094B ".repeat(count), "\u0939"))
    }

    @Test
    fun `unterminated legacy placeholders`() = assertLinear("open placeholders", 50_000) { count ->
        val text = "{date \"x".repeat(count)
        assertEquals(text, RaycastPlaceholders.converted(text))
    }
}
