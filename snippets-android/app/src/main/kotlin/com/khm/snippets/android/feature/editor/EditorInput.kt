package com.khm.snippets.android.feature.editor

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.khm.snippets.android.R
import com.khm.snippets.android.data.KeywordAdvice
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.ui.model.TagUi
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.text.FoundationText
import java.text.BreakIterator
import java.util.Locale

/** The editor's typing rules (screens-library-editor.md §6.5), as pure functions. */
object EditorInput {
    /** What an edit of the keyword field becomes. */
    sealed interface KeywordEdit {
        /** The text to show and store: the sanitised form of what was typed. */
        data class Text(val keyword: String) : KeywordEdit

        /** Space at the end: complete the next keyword part, if there is one. */
        data object CompleteAtEnd : KeywordEdit

        /** Space elsewhere: nothing happens. */
        data object Ignore : KeywordEdit
    }

    /**
     * Space never inserts a space: a single whitespace typed at the end asks for completion, one
     * typed elsewhere does nothing. Anything else is sanitised (trimmed, leading `\` removed,
     * whitespace runs become `-`), so pasted spaces become hyphens.
     */
    fun keywordEdit(old: String, new: String): KeywordEdit {
        val inserted = singleInsertion(old, new)
        if (inserted != null && FoundationText.isWhitespaceOrNewline(new[inserted].code)) {
            return if (inserted == old.length) KeywordEdit.CompleteAtEnd else KeywordEdit.Ignore
        }
        return KeywordEdit.Text(Snippet.sanitizedKeyword(new))
    }

    /**
     * The name after an edit. It wraps on the screen but is one line of text: a line break that was typed or pasted
     * becomes a space. One that has been in the name before stays, nobody asked to change it.
     */
    fun nameEdit(old: String, new: TextFieldValue): TextFieldValue {
        val text = new.text
        if (text.none(::isLineBreak)) return new
        val limit = minOf(old.length, text.length)
        var start = 0
        while (start < limit && old[start] == text[start]) start += 1
        var kept = 0
        while (kept < limit - start && old[old.length - 1 - kept] == text[text.length - 1 - kept]) kept += 1
        val end = text.length - kept
        val inserted = text.substring(start, end)
        if (inserted.none(::isLineBreak)) return new
        val oneLine = inserted.map { if (isLineBreak(it)) ' ' else it }.joinToString("")
        // As long as before, so the cursor and an input method's composition keep their place.
        return TextFieldValue(text.substring(0, start) + oneLine + text.substring(end), new.selection, new.composition)
    }

    private fun isLineBreak(character: Char): Boolean = character == '\n' || character == '\r'

    /** Index of the one character [new] adds to [old], or null when the edit is anything else. */
    private fun singleInsertion(old: String, new: String): Int? {
        if (new.length != old.length + 1) return null
        var index = 0
        while (index < old.length && old[index] == new[index]) index += 1
        return if (new.regionMatches(index + 1, old, index, old.length - index)) index else null
    }

    /**
     * [shown] with the library's [text] in it, for a field the user may be in: the change is taken
     * as one replaced stretch, and the cursor keeps its place around it. As iOS does it
     * (`SecureUIKit.swift`, `selection(_:mappedFrom:to:)`), an input method's composition ends.
     */
    fun replaced(shown: TextFieldValue, text: String): TextFieldValue {
        val old = shown.text
        if (old == text) return shown
        val limit = minOf(old.length, text.length)
        var prefix = 0
        while (prefix < limit && old[prefix] == text[prefix]) prefix += 1
        var suffix = 0
        while (suffix < limit - prefix && old[old.length - 1 - suffix] == text[text.length - 1 - suffix]) suffix += 1
        fun mapped(offset: Int): Int {
            val moved = when {
                offset <= prefix -> offset
                offset >= old.length - suffix -> offset + text.length - old.length
                else -> text.length - suffix
            }.coerceIn(0, text.length)
            return characterEnd(text, moved)
        }
        val start = mapped(shown.selection.min)
        val end = maxOf(start, mapped(shown.selection.max))
        return TextFieldValue(text, if (shown.selection.reversed) TextRange(end, start) else TextRange(start, end))
    }

    /** [offset], or the end of the character it is inside of. */
    private fun characterEnd(text: String, offset: Int): Int {
        if (offset == 0 || offset == text.length) return offset
        val characters = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }
        return if (characters.isBoundary(offset)) offset else characters.following(offset)
    }

    /** The result of an edit of the tag input. */
    data class TagInputEdit(val committed: List<String>, val pending: String)

    /** A comma or a line break commits what is before it; pasted lists become several tags. */
    fun tagInputEdit(text: String): TagInputEdit {
        if (text.none { it in TAG_SEPARATORS }) return TagInputEdit(emptyList(), text)
        val parts = text.split(*TAG_SEPARATORS)
        return TagInputEdit(parts.dropLast(1).filter { it.isNotBlank() }, parts.last())
    }

    /**
     * The tags after adding [added] to [current]: trimmed, inner whitespace collapsed, and
     * de-duplicated case- and diacritic-insensitively keeping the first spelling.
     */
    fun withTags(current: List<String>, added: List<String>): List<String> = SnippetTagging.normalizedTags(current + added)

    /** [current] without the tag whose folded key is [key]. */
    fun withoutTag(current: List<String>, key: String): List<String> = current.filterNot { SnippetTagging.filterKey(it) == key }

    /**
     * Up to eight library tags whose folded form starts with the typed text and that the entry
     * does not carry yet, alphabetical as the library lists them.
     */
    fun tagCompletions(input: String, libraryTags: List<TagUi>, entryTags: List<String>): List<TagUi> {
        val typed = SnippetTagging.filterKey(FoundationText.trimWhitespaceAndNewlines(input))
        if (typed.isEmpty()) return emptyList()
        val onEntry = entryTags.mapTo(HashSet(), SnippetTagging::filterKey)
        return libraryTags.filter { it.folded.startsWith(typed) && it.folded !in onEntry }.take(MAX_TAG_COMPLETIONS)
    }

    /** The keyword field's message (§6.5 table), or null when there is nothing to say. */
    fun keywordMessage(advice: KeywordAdvice): KeywordMessage? = when (advice) {
        KeywordAdvice.None -> null
        KeywordAdvice.MissingKeyword -> KeywordMessage(uiText(R.string.editor_keyword_missing), isWarning = false)
        is KeywordAdvice.EntryDisabled -> KeywordMessage(uiText(R.string.editor_keyword_disabled, advice.keyword), isWarning = false)
        is KeywordAdvice.InvalidCharacters -> KeywordMessage(uiText(R.string.editor_keyword_invalid, advice.keyword), isWarning = true)
        is KeywordAdvice.Duplicate -> KeywordMessage(uiText(R.string.editor_keyword_duplicate, advice.keyword, advice.otherName), isWarning = true)
        is KeywordAdvice.BlockedByLonger -> KeywordMessage(uiText(R.string.editor_keyword_blocked, advice.keyword, advice.longerKeyword), isWarning = true)
        is KeywordAdvice.BlocksShorter -> KeywordMessage(uiText(R.string.editor_keyword_blocks, advice.shorterKeyword), isWarning = true)
    }

    /**
     * The name field's placeholder: an unnamed ordinary entry with content shows its first
     * content line (cut to 50 characters), which the library lists it under; otherwise `Name`. A
     * secure body is never used.
     */
    fun namePlaceholder(content: String, isSecure: Boolean): UiText {
        val firstLine = if (isSecure) "" else Snippet(name = "", keyword = "", content = content).contentFirstLine
        return if (firstLine.isEmpty()) uiText(R.string.editor_name_caption) else UiText.Raw(firstLine)
    }

    /**
     * The title of the pane: the trimmed name, else the first content line of an ordinary entry;
     * blank when both are missing (the screen then shows `Untitled Snippet`).
     */
    fun title(name: String, content: String, isSecure: Boolean): String {
        val trimmed = FoundationText.trimWhitespaceAndNewlines(name)
        if (trimmed.isNotEmpty() || isSecure) return trimmed
        return Snippet(name = "", keyword = "", content = content).contentFirstLine
    }

    private val TAG_SEPARATORS = charArrayOf(',', '\n', '\r')
    private const val MAX_TAG_COMPLETIONS = 8
}

/**
 * The texts another device's changes took out of one field, each with the last
 * [EditorDraft.textVersion] that showed it. A keystroke or a moved cursor can still come from a
 * field that was drawn before the change; this tells what it was typed over. It empties with the
 * next edit, which the field answers for from then on.
 */
internal class ReplacedTexts {
    private val texts = ArrayDeque<Pair<Int, String>>()

    fun add(version: Int, text: String) {
        texts.addLast(version to text)
        while (texts.size > REMEMBERED) texts.removeFirst()
    }

    /**
     * What a field drawn in [version] showed, or null when it shows that still. Without a version
     * only a [typed] text that equals the one replaced last is known to be late.
     */
    fun under(version: Int, typed: String): String? {
        if (version == EditorActions.UNKNOWN_VERSION) return texts.lastOrNull()?.second?.takeIf { it == typed }
        return texts.firstOrNull { it.first >= version }?.second
    }

    fun clear() = texts.clear()

    private companion object {
        /** A field is drawn again within a frame. */
        const val REMEMBERED = 8
    }
}

/** A keyword message and its level: info is plain supporting text, a warning is coloured. */
data class KeywordMessage(val text: UiText, val isWarning: Boolean)
