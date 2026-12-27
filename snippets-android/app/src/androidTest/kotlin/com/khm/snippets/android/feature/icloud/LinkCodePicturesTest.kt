package com.khm.snippets.android.feature.icloud

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.window.DialogWindowProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.ui.theme.SnippetsTheme
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Pictures of the code screen for a person to compare: with the large button and without it, at the
 * size, density and font scale the device is set to. They land in `screenshots/variants-…`.
 */
class LinkCodePicturesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private data class Look(val name: String, val large: Boolean, val dark: Boolean, val symbols: String, val decision: ICloudDecision.LinkCode)

    @Test
    fun pictures() {
        val looks = buildList {
            for (large in listOf(true, false)) for (dark in listOf(false, true)) {
                val v = (if (large) "both" else "icon") + (if (dark) "-dark" else "-light")
                add(Look("$v-1-empty", large, dark, "", ICloudDecision.LinkCode()))
                add(Look("$v-2-typed", large, dark, "7K2M9QXD4F", ICloudDecision.LinkCode()))
                add(Look("$v-3-error", large, dark, "", ICloudDecision.LinkCode(ICloudError.ScannedSomethingElse, refusals = 1)))
                add(Look("$v-4-checking", large, dark, "7K2M9QXD4FTRHV3NP8WC6YJAB44", ICloudDecision.LinkCode(isChecking = true)))
            }
        }
        var look by mutableStateOf(looks.first())
        rule.setContent {
            key(look) {
                SnippetsTheme(darkTheme = look.dark) {
                    LinkCodeDialog(look.decision, false, canScan = true, symbols = look.symbols, hasLargeButton = look.large, onChange = {}, onAnswer = {})
                }
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val c = context.resources.configuration
        val folder = File(context.getExternalFilesDir(null), "screenshots/variants-${c.screenWidthDp}x${c.screenHeightDp}-${c.fontScale}").apply { mkdirs() }
        for (next in looks) {
            rule.runOnUiThread { look = next }
            rule.waitForIdle()
            val window = rule.onAllNodes(isRoot()).fetchSemanticsNodes().mapNotNull { root ->
                generateSequence<Any>((root.root as ViewRootForTest).view) { (it as? View)?.parent }.filterIsInstance<DialogWindowProvider>().firstOrNull()
            }.last().window
            val bitmap = Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888)
            val result = CompletableFuture<Int>()
            PixelCopy.request(window, bitmap, result::complete, Handler(Looper.getMainLooper()))
            result.get(10, TimeUnit.SECONDS)
            File(folder, "${next.name}.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
