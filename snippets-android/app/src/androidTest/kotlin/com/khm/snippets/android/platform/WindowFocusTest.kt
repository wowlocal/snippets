package com.khm.snippets.android.platform

import android.app.Activity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The order in which Android tells two activities who has the focus. */
@RunWith(AndroidJUnit4::class)
class WindowFocusTest {
    @Test
    fun onlyTheActivityThatHasTheFocusCanLoseIt() = InstrumentationRegistry.getInstrumentation().runOnMainSync {
        val focus = WindowFocus()
        val (library, insertion) = Activity() to Activity()
        fun after(activity: Activity, hasFocus: Boolean): Boolean {
            focus.changed(activity, hasFocus)
            return focus.isFocused.value
        }
        assertEquals("nobody had it", false, after(library, false))
        assertEquals(true, after(library, true))
        assertEquals(true, after(insertion, true))
        assertEquals("the other one hears late that it lost it", true, after(library, false))
        assertEquals("and is destroyed", true, after(library, false))
        assertEquals(false, after(insertion, false))
        assertEquals(true, after(library, true))
    }
}
