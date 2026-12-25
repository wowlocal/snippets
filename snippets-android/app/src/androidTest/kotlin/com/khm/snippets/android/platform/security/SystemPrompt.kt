package com.khm.snippets.android.platform.security

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry

/** The system's authentication prompt as a user meets it: found by its words, answered with the PIN. */
internal class SystemPrompt {
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation

    init {
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
    }

    fun approve(title: String) {
        await(title)
        enter(TEST_PIN)
        awaitGone(title)
    }

    fun dismiss(title: String) {
        await(title)
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        // The first Back closes the prompt's keyboard, the next one the prompt.
        while (shows(title)) {
            check(System.currentTimeMillis() < deadline) { "the prompt was not dismissed" }
            shell("input keyevent KEYCODE_BACK")
            Thread.sleep(POLL_MILLIS * 5)
        }
    }

    fun shows(text: String): Boolean = automation.windows.mapNotNull { it.root }.any { it.contains(text) }

    private fun enter(pin: String) {
        // The field takes a moment to get the focus.
        Thread.sleep(POLL_MILLIS * 5)
        shell("input text $pin")
        shell("input keyevent KEYCODE_ENTER")
    }

    private fun await(text: String) = until("the system prompt does not show “$text”") { shows(text) }

    private fun awaitGone(text: String) = until("the system prompt is still up") { !shows(text) }

    private fun until(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { message }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun AccessibilityNodeInfo.contains(text: String): Boolean =
        this.text?.contains(text) == true || (0 until childCount).any { getChild(it)?.contains(text) == true }

    private companion object {
        const val TIMEOUT_MILLIS = 10_000L
        const val POLL_MILLIS = 100L
    }
}
