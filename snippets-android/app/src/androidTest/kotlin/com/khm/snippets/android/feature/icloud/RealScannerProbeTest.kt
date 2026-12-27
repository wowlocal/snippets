package com.khm.snippets.android.feature.icloud

import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.khm.snippets.android.platform.QrScanner
import com.khm.snippets.android.platform.qrScanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import java.lang.reflect.InvocationTargetException

/**
 * Google's scanner itself, in a build that has it: it starts with the first scan and not before.
 * What the scan comes to depends on the device, so that is only logged (`ScanProbe`).
 */
class RealScannerProbeTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    /** By name: a build without the scanner has no such class. */
    private fun isMlKitRunning(): Boolean = try {
        Class.forName("com.google.mlkit.common.sdkinternal.MlKitContext").getMethod("getInstance").invoke(null)
        true
    } catch (failure: InvocationTargetException) {
        check(failure.targetException is IllegalStateException)
        false
    }

    @Test
    fun mlKitStartsWithTheFirstScan() = runBlocking {
        val found: QrScanner? = qrScanner(rule.activity.applicationContext)
        assumeNotNull(found)
        val scanner = found!!
        assertFalse("before the first scan", isMlKitRunning())
        val scan = CoroutineScope(Dispatchers.Main).async { scanner.scan() }
        val end = withTimeoutOrNull(25_000) { scan.await() }
        Log.i("ScanProbe", "the scan ended with $end (null: the scanner is open)")
        assertTrue("after it", isMlKitRunning())
    }
}
