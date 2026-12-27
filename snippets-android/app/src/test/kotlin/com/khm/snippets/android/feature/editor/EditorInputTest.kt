package com.khm.snippets.android.feature.editor

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.khm.snippets.android.R
import com.khm.snippets.android.data.KeywordAdvice
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.ui.model.TagUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorInputTest {
    @Test
    fun aSpaceTypedAtTheEndAsksForCompletion() {
        assertEquals(EditorInput.KeywordEdit.CompleteAtEnd, EditorInput.keywordEdit("git", "git "))
    }

    @Test
    fun aSpaceTypedElsewhereDoesNothing() {
        assertEquals(EditorInput.KeywordEdit.Ignore, EditorInput.keywordEdit("git", "g it"))
        // In an empty field the end is the only place: a space asks for completion there.
        assertEquals(EditorInput.KeywordEdit.CompleteAtEnd, EditorInput.keywordEdit("", "\t"))
    }

    @Test
    fun otherEditsAreSanitised() {
        assertEquals(EditorInput.KeywordEdit.Text("a-b-c"), EditorInput.keywordEdit("", "a b  c"))
        assertEquals(EditorInput.KeywordEdit.Text("sig"), EditorInput.keywordEdit("", "\\sig"))
        assertEquals(EditorInput.KeywordEdit.Text("sigx"), EditorInput.keywordEdit("sig", "sigx"))
        assertEquals(EditorInput.KeywordEdit.Text("si"), EditorInput.keywordEdit("sig", "si"))
    }

    @Test
    fun commasAndLineBreaksCommitTags() {
        assertEquals(EditorInput.TagInputEdit(emptyList(), "wor"), EditorInput.tagInputEdit("wor"))
        assertEquals(EditorInput.TagInputEdit(listOf("work"), ""), EditorInput.tagInputEdit("work,"))
        // Committed parts are raw; withTags trims and normalises them.
        assertEquals(EditorInput.TagInputEdit(listOf("a", " b"), "c"), EditorInput.tagInputEdit("a, b\nc"))
        assertEquals(EditorInput.TagInputEdit(listOf("a"), ""), EditorInput.tagInputEdit("a,,"))
    }

    @Test
    fun tagsAreNormalisedAndDeduplicatedKeepingTheFirstSpelling() {
        assertEquals(listOf("Café", "work"), EditorInput.withTags(listOf("Café"), listOf("cafe", "  work  ", "WORK")))
        assertEquals(listOf("a b"), EditorInput.withTags(emptyList(), listOf(" a   b ")))
        assertEquals(listOf("x"), EditorInput.withoutTag(listOf("Work", "x"), "work"))
    }

    @Test
    fun tagCompletionsArePrefixMatchesNotOnTheEntryAtMostEight() {
        val library = (1..10).map { TagUi("work$it", "work$it") } + TagUi("home", "home")
        val completions = EditorInput.tagCompletions("WO", library, listOf("work1"))
        assertEquals(8, completions.size)
        assertFalse(completions.any { it.folded == "work1" })
        assertTrue(EditorInput.tagCompletions("", library, emptyList()).isEmpty())
        assertEquals(listOf("home"), EditorInput.tagCompletions(" ho", library, emptyList()).map { it.name })
    }

    @Test
    fun keywordMessagesFollowTheTable() {
        assertNull(EditorInput.keywordMessage(KeywordAdvice.None))
        assertEquals(KeywordMessage(uiText(R.string.editor_keyword_missing), false), EditorInput.keywordMessage(KeywordAdvice.MissingKeyword))
        assertEquals(
            KeywordMessage(uiText(R.string.editor_keyword_disabled, "sig"), false),
            EditorInput.keywordMessage(KeywordAdvice.EntryDisabled("sig")),
        )
        assertEquals(
            KeywordMessage(uiText(R.string.editor_keyword_invalid, "a"), true),
            EditorInput.keywordMessage(KeywordAdvice.InvalidCharacters("a")),
        )
        assertEquals(
            KeywordMessage(uiText(R.string.editor_keyword_duplicate, "sig", "Mail"), true),
            EditorInput.keywordMessage(KeywordAdvice.Duplicate("sig", "Mail")),
        )
        assertEquals(
            KeywordMessage(uiText(R.string.editor_keyword_blocked, "sig", "sig-x"), true),
            EditorInput.keywordMessage(KeywordAdvice.BlockedByLonger("sig", "sig-x")),
        )
        assertEquals(
            KeywordMessage(uiText(R.string.editor_keyword_blocks, "si"), true),
            EditorInput.keywordMessage(KeywordAdvice.BlocksShorter("si")),
        )
    }

    @Test
    fun theNamePlaceholderNeverUsesASecureBody() {
        assertEquals(UiText.Raw("Hello"), EditorInput.namePlaceholder("\n  Hello  \nWorld", isSecure = false))
        assertEquals(uiText(R.string.editor_name_caption), EditorInput.namePlaceholder("Hello", isSecure = true))
        assertEquals(uiText(R.string.editor_name_caption), EditorInput.namePlaceholder("   ", isSecure = false))
        val long = "x".repeat(60)
        assertEquals(UiText.Raw("x".repeat(50) + "…"), EditorInput.namePlaceholder(long, isSecure = false))
    }

    @Test
    fun titleIsTheDisplayName() {
        assertEquals("Mail", EditorInput.title("  Mail ", "body", isSecure = false))
        assertEquals("body", EditorInput.title("", "body", isSecure = false))
        assertEquals("", EditorInput.title("", "body", isSecure = true))
        assertEquals("", EditorInput.title("", "", isSecure = false))
    }

    private fun moved(from: String, selection: TextRange, to: String) = EditorInput.replaced(TextFieldValue(from, selection), to).selection

    /** `SecureUIKit.swift`, `selection(_:mappedFrom:to:)`. */
    @Test
    fun aReplacedTextKeepsTheCursorsPlace() {
        assertEquals("before the change", TextRange(2), moved("hello world", TextRange(2), "hello big world"))
        assertEquals("after the change", TextRange(12), moved("hello world", TextRange(8), "hello big world"))
        assertEquals("in what was removed", TextRange(6), moved("hello big world", TextRange(8), "hello world"))
        assertEquals("a selection around it", TextRange(1, 14), moved("hello world", TextRange(1, 10), "hello big world"))
        assertEquals("its direction", TextRange(14, 1), moved("hello world", TextRange(10, 1), "hello big world"))
        assertEquals("nothing left", TextRange(0), moved("hello", TextRange(5), ""))
    }

    @Test
    fun aReplacedTextNeverSplitsACharacter() {
        assertEquals("an accent joins the letter", TextRange(2), moved("e", TextRange(1), "e\u0301"))
        // The surrogates share their first half: the common prefix ends inside a character.
        assertEquals(TextRange(2), moved("\uD83D\uDC68", TextRange(1), "\uD83D\uDC69"))
    }

    @Test
    fun aReplacedTextEndsTheCompositionAndTheSameTextDoesNot() {
        val typing = TextFieldValue("hell", TextRange(4), TextRange(0, 4))
        assertEquals(typing, EditorInput.replaced(typing, "hell"))
        assertNull(EditorInput.replaced(typing, "hello").composition)
    }

    @Test
    fun aNameStaysOneLineOfText() {
        val pasted = TextFieldValue("Dear\r\nAlex,", TextRange(6), TextRange(0, 4))
        val edited = EditorInput.nameEdit("Dear,", pasted)
        assertEquals("Dear  Alex,", edited.text)
        assertEquals("the cursor and the word being composed stay", pasted.selection to pasted.composition, edited.selection to edited.composition)
        // A line break nobody typed now is not touched.
        assertEquals("One\nTwo!", EditorInput.nameEdit("One\nTwo", TextFieldValue("One\nTwo!")).text)
        assertEquals("One\nTwo ", EditorInput.nameEdit("One\nTwo", TextFieldValue("One\nTwo\n")).text)
        val plain = TextFieldValue("Plain")
        assertEquals(plain, EditorInput.nameEdit("Plai", plain))
    }
}
