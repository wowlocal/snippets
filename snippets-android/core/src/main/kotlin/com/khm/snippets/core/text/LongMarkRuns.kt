package com.khm.snippets.core.text

import java.text.Normalizer

/**
 * Keeps normalization linear for text that somebody made to be slow.
 *
 * ICU and the JDK put combining marks into canonical order one by one, each time walking
 * back over the marks before it. A few marks per letter cost nothing; one letter with a
 * hundred thousand marks of alternating classes costs minutes. Text like that is given to
 * the normalizer with its marks decomposed and in order already. That is canonically
 * equivalent, so the result is the same.
 *
 * Marks the runtime does not know are left where they are, as its normalizer leaves them.
 */
internal object LongMarkRuns {

    /** More marks than this on one base are sorted here first. No writing system comes near it. */
    private const val LONG_RUN = 64

    private const val FIRST_MARK = 0x0300

    /** `Normalizer.normalize(text, form)` for a canonical [form]. */
    fun normalize(text: String, form: Normalizer.Form): String {
        val start = nextLongRun(text, 0)
        return Normalizer.normalize(if (start < 0) text else ordered(text, start), form)
    }

    /** The start of the first long run at or after [from], or -1. */
    private fun nextLongRun(text: String, from: Int): Int {
        var index = from
        while (index < text.length) {
            if (text[index].code < FIRST_MARK) {
                index += 1
                continue
            }
            val start = index
            var marks = 0
            while (index < text.length && isMark(text.codePointAt(index))) {
                index += Character.charCount(text.codePointAt(index))
                marks += 1
            }
            if (marks > LONG_RUN) return start
            if (marks == 0) index += Character.charCount(text.codePointAt(index))
        }
        return -1
    }

    private fun isMark(scalar: Int): Boolean {
        if (scalar < FIRST_MARK) return false
        return when (Character.getType(scalar).toByte()) {
            Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> true
            else -> false
        }
    }

    private fun ordered(text: String, firstRun: Int): String {
        val out = StringBuilder(text.length)
        var copied = 0
        var start = firstRun
        while (start >= 0) {
            out.append(text, copied, start)
            var end = start
            while (end < text.length && isMark(text.codePointAt(end))) end += Character.charCount(text.codePointAt(end))
            appendOrdered(text, start, end, out)
            copied = end
            start = nextLongRun(text, end)
        }
        return out.append(text, copied, text.length).toString()
    }

    /** The marks of one run, decomposed, each stretch without a class-0 scalar stably sorted by class. */
    private fun appendOrdered(text: String, start: Int, end: Int, out: StringBuilder) {
        val byClass = HashMap<Int, StringBuilder>()
        fun flush() {
            for (combiningClass in byClass.keys.sorted()) out.append(byClass.getValue(combiningClass))
            byClass.clear()
        }
        val decompositions = HashMap<Int, String>()
        var index = start
        while (index < end) {
            val mark = text.codePointAt(index)
            index += Character.charCount(mark)
            val scalars = decompositions.getOrPut(mark) {
                Normalizer.normalize(String(Character.toChars(mark)), Normalizer.Form.NFD)
            }
            var position = 0
            while (position < scalars.length) {
                val scalar = scalars.codePointAt(position)
                position += Character.charCount(scalar)
                val combiningClass = FoundationPrecomposed.combiningClass(scalar)
                if (combiningClass == 0) {
                    flush()
                    out.appendCodePoint(scalar)
                } else {
                    byClass.getOrPut(combiningClass) { StringBuilder() }.appendCodePoint(scalar)
                }
            }
        }
        flush()
    }
}
