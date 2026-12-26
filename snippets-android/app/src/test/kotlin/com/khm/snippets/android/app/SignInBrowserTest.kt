package com.khm.snippets.android.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Which browser opens Apple's page. What each can do is asked of the system: a device test. */
class SignInBrowserTest {
    private fun choose(default: String?, vararg withAuthTab: String, installed: List<String> = listOf("a.browser", "b.browser", CHROME)) =
        signInBrowser(default, installed) { it in withAuthTab }

    @Test
    fun theDefaultBrowserComesFirstThenChromeThenAnyOther() {
        assertEquals("b.browser", choose("b.browser", "a.browser", "b.browser", CHROME))
        assertEquals("not every app that says it is a browser is one", CHROME, choose("b.browser", "a.browser", CHROME))
        assertEquals("a.browser", choose("b.browser", "a.browser"))
        assertEquals(CHROME, choose(null, CHROME))
    }

    @Test
    fun aBrowserWithoutAuthTabsIsNeverUsed() {
        assertNull(choose("b.browser"))
        assertNull(choose(null, installed = emptyList()))
    }

    private companion object {
        const val CHROME = "com.android.chrome"
    }
}
