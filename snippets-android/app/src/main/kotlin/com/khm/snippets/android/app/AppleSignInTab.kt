package com.khm.snippets.android.app

import android.content.ActivityNotFoundException
import androidx.activity.ComponentActivity
import androidx.browser.auth.AuthTabIntent
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.khm.snippets.android.feature.icloud.ICloudFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Opens Apple's page for [ICloudFlow] in an Auth Tab, which hands the address back as a result and
 * to nobody else. A browser without Auth Tabs opens a Custom Tab instead; the address then comes
 * as an intent of `MainActivity`. Never a WebView: the app could read the password there (D45).
 *
 * Make it while the activity is being created: the result of a tab reaches the next instance of an
 * activity that the system took meanwhile.
 *
 * @param flow Looked up when it is needed; null in a build without iCloud.
 */
class AppleSignInTab(private val activity: ComponentActivity, private val flow: () -> ICloudFlow?) {
    private val launcher = AuthTabIntent.registerActivityResultLauncher(activity) { result ->
        val address = result.resultUri?.toString()
        if (result.resultCode == AuthTabIntent.RESULT_OK && address != null) flow()?.onCallback(address) else flow()?.onBrowserClosed()
    }

    fun follow() {
        val flow = flow() ?: return
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                flow.state.map { it.page }.distinctUntilChanged().filterNotNull().collect { page ->
                    flow.onPageOpened()
                    try {
                        AuthTabIntent.Builder().build().launch(launcher, page.toUri(), CALLBACK_SCHEME)
                    } catch (_: ActivityNotFoundException) {
                        flow.onNoBrowser()
                    }
                }
            }
        }
    }

    private companion object {
        /** The container's own scheme, the only one Apple accepts besides `https` (`docs/spec/05-icloud.md` §3.1). */
        const val CALLBACK_SCHEME = "cloudkit-icloud.com.khm.snippets"
    }
}
