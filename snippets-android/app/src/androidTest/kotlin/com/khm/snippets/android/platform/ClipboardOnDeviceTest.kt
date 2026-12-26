package com.khm.snippets.android.platform

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.MainActivity
import com.khm.snippets.android.SnippetsApplication
import com.khm.snippets.android.app.AppContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The real clipboard: the sensitive flag, clearing in time, and leaving other clips alone. */
@RunWith(AndroidJUnit4::class)
class ClipboardOnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as SnippetsApplication
    private val manager = application.getSystemService(ClipboardManager::class.java)
    private lateinit var container: AppContainer

    @Before
    fun freshContainer() = instrumentation.runOnMainSync {
        container = AppContainer(application, hermetic = true)
        application.replaceContainer(container)
    }

    /** Reading the clipboard needs a focused window. */
    private fun inFocus(block: () -> Unit) {
        ActivityScenario.launch<MainActivity>(Intent(application, MainActivity::class.java)).use {
            waitUntil { container.windowFocus.isFocused.value }
            block()
        }
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun text(): String? = onMain { manager.primaryClip?.getItemAt(0)?.text?.toString() }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(20)
        }
    }

    @Test
    fun aSecureClipIsMarkedSensitiveNamesNothingAndIsCleared() = inFocus {
        onMain { container.clipboard.forSnippet("Atlas API token").writeSecureText("s3cret", 1_000) }
        assertEquals("s3cret", text())
        val description = onMain { manager.primaryClipDescription!! }
        assertTrue(description.extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        assertEquals("Snippets", description.label)
        waitUntil { text() == null }
    }

    @Test
    fun aClipOfSomeoneElseSurvivesTheDeadline() = inFocus {
        onMain { container.clipboard.copySecret("recovery", 700) }
        onMain { manager.setPrimaryClip(ClipData.newPlainText("other", "not ours")) }
        Thread.sleep(1_200)
        assertEquals("not ours", text())
    }

    /** The backstop runs when the process that copied is gone: only the alarm's extras are left. */
    @Test
    fun theAlarmClearsOurClipAndOnlyOurs() = inFocus {
        val token = onMain { AndroidSnippetClipboard(application).write("s3cret", sensitive = true) }
        val alarm = Intent(application, ClipClearReceiver::class.java)
        onMain { ClipClearReceiver().onReceive(application, Intent(alarm).putExtra(ClipClearReceiver.EXTRA_TIMESTAMP, token.timestamp)) }
        assertNull(text())
        onMain { manager.setPrimaryClip(ClipData.newPlainText("other", "not ours")) }
        onMain { ClipClearReceiver().onReceive(application, Intent(alarm).putExtra(ClipClearReceiver.EXTRA_TIMESTAMP, token.timestamp)) }
        assertEquals("not ours", text())
    }

    @Test
    fun aSecureClipIsClearedWhileTheAppIsInTheBackground() {
        ActivityScenario.launch<MainActivity>(Intent(application, MainActivity::class.java)).use { scenario ->
            waitUntil { container.windowFocus.isFocused.value }
            onMain { container.clipboard.copySecure("Atlas API token", "s3cret", 1_500) }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            Thread.sleep(2_000)
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            waitUntil { container.windowFocus.isFocused.value }
            assertNull(text())
        }
    }
}
