package com.khm.snippets.android

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.KeyboardShortcutGroup
import android.view.Menu
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.BuildVariant
import com.khm.snippets.android.app.AppleSignInTab
import com.khm.snippets.android.app.IncomingIntents
import com.khm.snippets.android.app.SnippetsApp
import com.khm.snippets.android.feature.library.LaunchSearch
import com.khm.snippets.android.platform.ScreenCaptureMonitor
import com.khm.snippets.android.platform.appShortcutFor
import com.khm.snippets.android.platform.keyboardShortcutGroup

/**
 * The one activity. A [FragmentActivity], which `BiometricPrompt` needs. It applies the launch
 * extras of debug builds once per process, keeps the splash until the library reports, feeds the hardware
 * keyboard shortcuts and capture state to the UI, and tells the container when the app leaves
 * the foreground.
 */
class MainActivity : FragmentActivity() {
    private val container: AppContainer get() = (application as SnippetsApplication).container
    private lateinit var captureMonitor: ScreenCaptureMonitor
    private lateinit var launch: LaunchSearch
    private val appleSignIn = AppleSignInTab(this) { container.iCloudFlow }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        BuildVariant.onLaunch(application as SnippetsApplication, intent)
        container.resumedActivity.follow(this)
        appleSignIn.follow()
        launch = LaunchSearch(isWanted = savedInstanceState == null && IncomingIntents.isFromLauncher(intent))
        // Recreated: the request of this intent was handled by the instance before.
        if (savedInstanceState == null) receive(intent)
        // Loading takes a moment; if it ever takes longer, the screen says so itself.
        val splashEnd = SystemClock.elapsedRealtime() + MAXIMUM_SPLASH_MILLIS
        splash.setKeepOnScreenCondition { !container.isReady && SystemClock.elapsedRealtime() < splashEnd }
        captureMonitor = ScreenCaptureMonitor(this, container.screenCapture)
        setContent { SnippetsApp(container, launch) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent?) {
        val request = IncomingIntents.read(intent) ?: return
        launch.drop()
        container.incoming.offer(request)
    }

    override fun onStart() {
        super.onStart()
        captureMonitor.start()
        container.onAppForegrounded()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        container.windowFocus.changed(this, hasFocus)
        if (hasFocus) container.clipboard.onForegrounded()
    }

    override fun onStop() {
        captureMonitor.stop()
        launch.drop()
        super.onStop()
        // A rotation is not leaving the app.
        if (!isChangingConfigurations) container.onAppBackgrounded()
    }

    override fun onProvideKeyboardShortcuts(data: MutableList<KeyboardShortcutGroup>, menu: Menu?, deviceId: Int) {
        super.onProvideKeyboardShortcuts(data, menu, deviceId)
        data += keyboardShortcutGroup(this)
    }

    /** A key press no view consumed may be an app shortcut (screens-library-editor.md §8). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (event.repeatCount == 0) {
            val shortcut = appShortcutFor(keyCode, ctrl = event.isCtrlPressed, shift = event.isShiftPressed)
            if (shortcut != null && container.shortcuts.dispatch(shortcut)) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private companion object {
        const val MAXIMUM_SPLASH_MILLIS = 1_500L
    }
}
