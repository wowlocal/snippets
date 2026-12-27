package com.khm.snippets.android.app

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.khm.snippets.android.feature.editor.EditorTags
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Pictures of the library for a person to look at: phone, small phone with the largest text, tablet.
 * Dark or light as the device is set. They land in `screenshots/library-…`.
 */
class LibraryPicturesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule)

    private fun picture(name: String) {
        val mode = app.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val look = if (mode == Configuration.UI_MODE_NIGHT_YES) "dark" else "light"
        val folder = File(app.context.getExternalFilesDir(null), "screenshots/library-$look").apply { mkdirs() }
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun phone() {
        app.start()
        app.row(Demo.MEETING_ROOM)
        picture("phone")
        app.row(Demo.QUICK_REPLY).performClick()
        rule.mainClock.autoAdvance = false
        rule.mainClock.advanceTimeBy(400)
        picture("copied")
        rule.mainClock.autoAdvance = true
    }

    @Test
    fun smallPhoneWithTheLargestText() {
        app.size = DpSize(360.dp, 640.dp)
        app.fontScale = 2f
        app.start()
        app.row(Demo.MEETING_ROOM)
        picture("small-large-text")
    }

    @Test
    fun tablet() {
        app.size = AppHarness.TABLET
        app.start()
        app.row(Demo.MEETING_NOTES).performClick()
        app.waitFor(EditorTags.PREVIEW_TEXT)
        picture("tablet")
    }
}
