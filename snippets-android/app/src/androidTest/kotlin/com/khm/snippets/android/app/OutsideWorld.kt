package com.khm.snippets.android.app

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import androidx.compose.ui.semantics.SemanticsNode
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList

/** Records what the app asks of other apps and answers each request with "cancelled", so nothing opens. */
internal class IntentTrap : Instrumentation.ActivityMonitor(), AutoCloseable {
    val intents = CopyOnWriteArrayList<Intent>()

    init {
        InstrumentationRegistry.getInstrumentation().addMonitor(this)
    }

    override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult {
        intents += intent
        return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
    }

    /** What the user would share: the request inside the system's chooser. */
    @Suppress("DEPRECATION")
    fun shared(): Intent? = intents.lastOrNull { it.action == Intent.ACTION_CHOOSER }?.getParcelableExtra(Intent.EXTRA_INTENT)

    override fun close() = InstrumentationRegistry.getInstrumentation().removeMonitor(this)
}

/**
 * How many colours the system's own screenshot has where [node] is. `captureToImage` is no use for
 * this: it draws the app's window, also a protected one. A protected window is a plain area.
 */
internal fun coloursOnScreenshot(node: SemanticsNode): Int {
    val shot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return 0
    val screen = shot.copy(Bitmap.Config.ARGB_8888, false)
    val at = node.positionOnScreen
    val area = Rect(at.x.toInt(), at.y.toInt(), at.x.toInt() + node.size.width, at.y.toInt() + node.size.height)
    check(area.intersect(0, 0, screen.width, screen.height)) { "not on the screen: $area" }
    val pixels = IntArray(area.width() * area.height())
    screen.getPixels(pixels, 0, area.width(), area.left, area.top, area.width(), area.height())
    return pixels.toHashSet().size
}
