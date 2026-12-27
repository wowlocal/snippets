package com.khm.snippets.android.feature.shared

import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A start into the search on a hardware keyboard: the first row is asked for by an effect of the
 * composition, the search by a view model's effect on `Main.immediate`, which the same frame resumes first.
 */
@RunWith(AndroidJUnit4::class)
class FocusMovesTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val row = FocusRequester()
    private val search = FocusRequester()
    private val moves = FocusMoves()
    private val effects = CoroutineScope(Dispatchers.Main.immediate)
    private lateinit var composition: CoroutineScope
    private val answers = LinkedHashMap<String, Boolean>()

    @After
    fun stop() = effects.cancel()

    private fun show() {
        rule.setContent {
            composition = rememberCoroutineScope()
            Column {
                Box(Modifier.size(40.dp).testTag("row").focusRequester(row).focusable())
                Box(Modifier.size(40.dp).testTag("search").focusRequester(search).focusable())
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun theLastTargetAskedForKeepsTheFocus() {
        show()
        rule.runOnUiThread {
            composition.launch(start = CoroutineStart.UNDISPATCHED) { answers["row"] = moves.onceAttached(row) }
            effects.launch { answers["search"] = moves.onceAttached(search) }
        }
        rule.waitUntil(15_000) { answers.size == 2 }
        rule.onNodeWithTag("search").assertIsFocused()
        assertEquals(mapOf("search" to true, "row" to false), answers)
    }

    @Test
    fun aMoveAtOnceOutlastsAnEarlierRequest() {
        show()
        rule.runOnUiThread {
            composition.launch(start = CoroutineStart.UNDISPATCHED) { answers["row"] = moves.onceAttached(row) }
            answers["search"] = moves.to(search)
        }
        rule.waitUntil(15_000) { answers.size == 2 }
        rule.onNodeWithTag("search").assertIsFocused()
    }
}
