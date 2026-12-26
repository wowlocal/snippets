package com.khm.snippets.core.text

import com.khm.snippets.core.assist.KeywordSuggestions
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.merge.FieldMerge
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.search.FuzzyMatch
import com.khm.snippets.core.testing.Growth.assertLinear
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A name, a body, a tag or a keyword can come from an import, a link or another device, and
 * whoever made it chose its shape. Each case is a shape that once cost the square of its length.
 */
class ForeignTextGrowthTest {

    private val thumb = "\uD83D\uDC4D"
    private val toned = "$thumb\uD83C\uDFFD"

    @Test fun aLongNeedleThatAlwaysEndsInsideACharacter() = assertLinear("overlapping half matches", 2_000) { count ->
        assertFalse(SwiftStrings.contains(toned.repeat(count), toned.repeat(count / 2) + thumb))
    }

    @Test fun marksOfAlternatingClasses() = assertLinear("alternating marks", 10_000) { count ->
        // The letter takes the first acute; what is left is in the order of the classes.
        assertEquals(
            "\u00E1" + "\u0316".repeat(count) + "\u0301".repeat(count - 1), FoundationText.nfc("a" + "\u0301\u0316".repeat(count)),
        )
        FoundationText.nfd("\u4E2D" + "\u0344\u0F73\u0316".repeat(count))
    }

    @Test fun aKeywordOfBackslashes() = assertLinear("backslashes", 60_000) { count ->
        assertEquals("end", Snippet.sanitizedKeyword("\\ ".repeat(count) + "\\".repeat(count) + "end"))
    }

    @Test fun completingAnEndlessKeyword() = assertLinear("completion", 2_000) { count ->
        assertNull(KeywordSuggestions.tabCompletion("\u044F", listOf("\u044F".repeat(count), "\u044F".repeat(count) + "z")))
    }

    @Test fun aNameOfOneLetterSearchedForThatLetter() = assertLinear("one letter", 2_000) { count ->
        val result = FuzzyMatch.score("a".repeat(100), "a".repeat(count))
        assertEquals(listOf(FuzzyMatch.MatchRange(0, 100)), result.highlightRanges)
    }

    @Test fun mergingManyTags() = assertLinear("tags", 5_000) { count ->
        val base = List(count) { "t$it" }
        val merged = FieldMerge.mergeTags(base, base + List(count) { "a$it" }, base + List(count) { "b$it" }, localWins = false)
        assertEquals(3 * count, merged.size)
    }

    @Test fun mergingManyExtensionMembers() = assertLinear("extension members", 3_000) { count ->
        // Both the plain keys and those whose equivalence needs normalization.
        for (letter in listOf("k", "\u044F")) {
            val first = (0 until count).associate { "${letter}a$it" to JsonValue.of(it) }
            val second = (0 until count).associate { "${letter}b$it" to JsonValue.of(it) }
            val merged = SwiftSemantics.merging(first, second, preferFirst = true)
            assertEquals(2 * count, merged.size)
        }
        val composed = (0 until count).associate { "\u00E9$it" to JsonValue.of(it) }
        val decomposed = (0 until count).associate { "e\u0301$it" to JsonValue.of(it) }
        assertTrue(SwiftSemantics.dictionariesEqual(composed, decomposed))
    }

    @Test fun manyQueryItemsBeforeTheFirstValue() = assertLinear("query items", 50_000) { count ->
        assertEquals("x", SnippetDeepLink.snippet("snippets://new?" + "a&".repeat(count) + "content=x" + "&b".repeat(count)).content)
    }

    @Test fun anInternationalHostFullOfMarks() = assertLinear("host", 20_000) { count ->
        assertFalse(SnippetDeepLink.canHandle("snippets://" + "\u4E2D" + "\u0301\u0316".repeat(count)))
    }
}
