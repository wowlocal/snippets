package com.khm.snippets.android.baselineprofile

import android.content.Intent
import android.view.KeyEvent
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The journeys of docs/design/screens-system.md §8. The result is committed as
 * `app/src/release/generated/baselineProfiles/`; the README says how to make it again.
 *
 * It runs the release build, which has no demo library, so the snippets come in the way a user's
 * would: shared from another app. All of them are fictional.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule
    val rule = BaselineProfileRule()

    private val target = checkNotNull(InstrumentationRegistry.getArguments().getString("targetAppId")) { "no targetAppId" }

    private var isFilled = false

    @Test
    fun startup() = rule.collect(packageName = target, includeInStartupProfile = true) {
        pressHome()
        startActivityAndWait()
        waitFor("library.screen")
    }

    @Test
    fun journeys() = rule.collect(packageName = target, maxIterations = 6) {
        if (!isFilled) for (number in 1..SNIPPETS) share(number)
        isFilled = true
        pressHome()
        startActivityAndWait()

        waitFor("library.list").apply {
            // Swipes that start at the edge would be the system's.
            setGestureMargin(device.displayWidth / 5)
            fling(Direction.DOWN)
            // Not back to the top: from there it would be a pull to refresh.
            scroll(Direction.UP, 0.4f)
        }

        waitFor("library.search").click()
        waitFor("library.search").text = "checklist"
        device.waitForIdle()
        waitFor("library.search.clear").click()
        leaveKeyboard()

        // A swipe to the right opens the editor.
        val row = checkNotNull(device.wait(Until.findObject(By.res(ROW)), TIMEOUT)) { "no row" }
        val y = row.visibleCenter.y
        device.swipe(row.visibleBounds.left + row.visibleBounds.width() / 4, y, row.visibleBounds.right - 20, y, 20)
        waitFor("editor.screen")
        waitFor("editor.tab.details").click()
        waitFor("editor.keyword")
        waitFor("topbar.back").click()

        waitFor("library.more").click()
        // The menu is a window of its own, where tags are not resource names.
        checkNotNull(device.wait(Until.findObject(By.text("Settings")), TIMEOUT)) { "no Settings in the menu" }.click()
        waitFor("settings.row.sync").click()
        waitFor("settings.sync")
        device.pressBack()
        waitFor("settings.screen")
        device.pressBack()
        waitFor("library.screen")
    }

    private fun MacrobenchmarkScope.share(number: Int) {
        val text = "Checklist $number\n- Pack the charger\n- Send the notes to {name}\n- Book the room for {date}"
        // An intent like the one before would only bring the task to the front.
        killProcess()
        startActivityAndWait(
            Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(target)
                .putExtra(Intent.EXTRA_SUBJECT, "Travel checklist $number").putExtra(Intent.EXTRA_TEXT, text)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        waitFor("editor.screen")
        leaveKeyboard()
        waitFor("topbar.back").click()
        waitFor("library.screen")
    }

    private fun MacrobenchmarkScope.leaveKeyboard() {
        if ("mInputShown=true" in device.executeShellCommand("dumpsys input_method")) device.pressKeyCode(KeyEvent.KEYCODE_BACK)
        device.waitForIdle()
    }

    private fun MacrobenchmarkScope.waitFor(tag: String): UiObject2 =
        checkNotNull(device.wait(Until.findObject(By.res(tag)), TIMEOUT)) {
            "no $tag on screen, but " + device.findObjects(By.res(TAG)).map { it.resourceName }.distinct().take(12)
        }

    private companion object {
        const val SNIPPETS = 14
        const val TIMEOUT = 10_000L
        val TAG: java.util.regex.Pattern = java.util.regex.Pattern.compile("(library|editor|topbar|settings|dialog)\\..*")
        val ROW: java.util.regex.Pattern = java.util.regex.Pattern.compile("library\\.row\\.[0-9a-fA-F-]{36}")
    }
}
