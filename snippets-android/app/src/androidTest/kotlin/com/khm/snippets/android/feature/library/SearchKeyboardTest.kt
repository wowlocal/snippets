package com.khm.snippets.android.feature.library

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** When the search ends because its keyboard went. */
@RunWith(AndroidJUnit4::class)
class SearchKeyboardTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private var hasKeyboard by mutableStateOf(false)
    private var searchHasFocus by mutableStateOf(false)
    private var ends = 0

    private fun show(keyboard: Boolean, focus: Boolean) {
        hasKeyboard = keyboard
        searchHasFocus = focus
        rule.mainClock.autoAdvance = false
        rule.setContent { SearchKeyboardEffect(hasKeyboard, searchHasFocus) { ends += 1 } }
        frames()
    }

    private fun frames() = repeat(3) { rule.mainClock.advanceTimeByFrame() }

    private fun change(keyboard: Boolean = hasKeyboard, focus: Boolean = searchHasFocus) {
        rule.runOnUiThread {
            hasKeyboard = keyboard
            searchHasFocus = focus
        }
        frames()
    }

    @Test
    fun theSearchEndsAtOnceWithItsOwnKeyboard() {
        show(keyboard = false, focus = true)
        change(keyboard = true)
        assertEquals(0, ends)
        change(keyboard = false)
        assertEquals(1, ends)
    }

    /** The search shortcut over the editor: the editor's keyboard goes, the search's comes. */
    @Test
    fun theKeyboardOfTheScreenBeforeMayGoAndComeBack() {
        show(keyboard = true, focus = false)
        change(focus = true)
        change(keyboard = false)
        assertEquals("the editor's keyboard went", 0, ends)
        change(keyboard = true)
        change(keyboard = false)
        assertEquals("the search's own went", 1, ends)
    }

    @Test
    fun aKeyboardThatStaysBecomesTheSearchs() {
        show(keyboard = true, focus = false)
        change(focus = true)
        rule.mainClock.advanceTimeBy(600)
        change(keyboard = false)
        assertEquals(1, ends)
    }

    @Test
    fun withoutTheFocusNothingEnds() {
        show(keyboard = true, focus = false)
        rule.mainClock.advanceTimeBy(600)
        change(keyboard = false)
        change(focus = true)
        assertEquals(0, ends)
    }
}
