package com.khm.snippets.core.text

import com.khm.snippets.core.model.Snippet
import org.junit.Test
import java.text.Normalizer
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The one-pass text helpers against the plain definitions they stand for, on random strings. */
class SwiftStringsReferenceTest {

    private val pieces = listOf(
        "a", "b", ",", "\\", " ", "\n", "\r", "\r\n", "\u0301", "\u0316", "e\u0301", "\u00E9", "\u200D", "\u200B",
        "\uD83D\uDC4D", "\uD83C\uDFFD", "\uD83C\uDDE9", "\uD83C\uDDEA", "\u0939", "\u094B", "\u094D", "\u1100", "\u1161", "\uAC00", "\u0600", "\uD83D",
    )

    private fun text(random: SeededRandom, maximum: Int): String = buildString { repeat(random.int(maximum + 1)) { append(random.pick(pieces)) } }

    @Test fun aHitIsARunOfWholeCharacters() {
        val random = SeededRandom(11)
        var hits = 0
        repeat(60_000) {
            val text = FoundationText.nfc(text(random, 14))
            val needle = FoundationText.nfc(if (random.bool()) text(random, 3) else text.substring(random.int(text.length + 1)).take(1 + random.int(5)))
            // Both sides cut into characters; a half pair cannot be compared that way.
            val boundaries = HashSet<Int>().apply {
                var index = 0
                while (index < text.length) {
                    add(index)
                    index = FoundationText.nextCharacterBoundary(text, index)
                }
                add(text.length)
            }
            val expected = needle.isNotEmpty() && (0..text.length - needle.length).any {
                text.startsWith(needle, it) && it in boundaries && it + needle.length in boundaries
            }
            assertEquals(expected, SwiftStrings.containsNormalized(text, needle))
            if (expected) hits += 1

            val walk = SwiftStrings.BoundaryWalk(text)
            var index = 0
            while (index <= text.length) {
                assertEquals(index in boundaries, walk.isBoundary(index))
                assertEquals(index in boundaries, SwiftStrings.isCharacterBoundary(text, index))
                index += random.int(3)   // also the same index again
                if (random.int(20) == 0) index += 1
            }
        }
        assertTrue(hits > 5_000, "$hits")
        assertFailsWith<IllegalArgumentException> { SwiftStrings.BoundaryWalk("abc").run { isBoundary(2); isBoundary(1) } }
    }

    /** `Snippet.sanitizedKeyword` in Swift, statement for statement. */
    private fun sanitizedKeyword(raw: String): String {
        var keyword = FoundationText.trimWhitespaceAndNewlines(raw)
        while (SwiftStrings.hasPrefix(keyword, "\\")) keyword = FoundationText.trimWhitespaceAndNewlines(keyword.substring(1))
        return FoundationText.splitOnWhitespaceAndNewlines(keyword).filter { it.isNotEmpty() }.joinToString("-")
    }

    @Test fun aKeywordLosesItsBackslashesAsInSwift() {
        val random = SeededRandom(12)
        val keywordPieces = listOf("\\", "\\", "\\", " ", "\n", "\u200B", "\u0301", "a", "\u00E9")
        repeat(40_000) {
            val raw = buildString { repeat(random.int(10)) { append(random.pick(keywordPieces)) } }
            assertEquals(sanitizedKeyword(raw), Snippet.sanitizedKeyword(raw))
        }
    }

    /** Sorting the marks first may not change what the platform's normalizer answers. */
    @Test fun longRunsOfMarksNormalizeAsThePlatformNormalizesThem() {
        val marks = (0x0300..0x1FFFF).filter {
            when (Character.getType(it).toByte()) {
                Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
                else -> false
            }
        }
        assertTrue(marks.size > 1_500, "${marks.size}")
        // Marks that decompose, move in unusual ways, or compose with their base.
        val special = listOf(0x0340, 0x0341, 0x0343, 0x0344, 0x0F73, 0x0F75, 0x0F81, 0x0301, 0x0316, 0x0345, 0x0334, 0x3099, 0x05B0, 0x1D165, 0x0DCA, 0x09BE)
        val random = SeededRandom(13)
        val bases = listOf("a", "\u1EA5", "\u4E2D", "\uAC00", "\u0344", "\uD834\uDD5E", "", "x ", "\u0928")
        repeat(3_000) {
            val text = buildString {
                repeat(1 + random.int(3)) {
                    append(random.pick(bases))
                    val pool = if (random.bool()) special else List(1 + random.int(6)) { random.pick(marks) } + special[random.int(special.size)]
                    repeat(random.int(200)) { appendCodePoint(random.pick(pool)) }
                }
            }
            assertEquals(Normalizer.normalize(text, Normalizer.Form.NFC), FoundationText.nfc(text))
            assertEquals(Normalizer.normalize(text, Normalizer.Form.NFD), FoundationText.nfd(text))
        }
        // Every mark once, between two that would have to pass it.
        for (mark in marks) {
            val text = "a" + "\u0345\u0334".repeat(40) + String(Character.toChars(mark)) + "\u0301\u0334"
            assertEquals(Normalizer.normalize(text, Normalizer.Form.NFC), FoundationText.nfc(text), mark.toString(16))
        }
    }
}
