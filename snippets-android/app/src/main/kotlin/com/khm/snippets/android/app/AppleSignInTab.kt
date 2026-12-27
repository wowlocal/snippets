package com.khm.snippets.android.app

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.browser.auth.AuthTabIntent
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsService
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
 * to nobody else. A browser without Auth Tabs would open a Custom Tab, whose address comes as an
 * intent that anybody can send, so none is used (`docs/spec/05-icloud.md` §3.4). Never a WebView: the
 * app could read the password there (D45).
 *
 * Make it while the activity is being created: the result of a tab reaches the next instance of an
 * activity that the system took meanwhile.
 *
 * @param flow Looked up when it is needed; null in a build without iCloud.
 */
class AppleSignInTab(private val activity: ComponentActivity, private val flow: () -> ICloudFlow?) {
    private val launcher = AuthTabIntent.registerActivityResultLauncher(activity) { result ->
        val address = result.resultUri?.toString()
        val flow = flow() ?: return@registerActivityResultLauncher
        // The tab is closed in any case: an address that holds no sign-in is the end of the attempt too.
        if (result.resultCode != AuthTabIntent.RESULT_OK || address == null || !flow.onCallback(address)) flow.onBrowserClosed()
    }

    fun follow() {
        val flow = flow() ?: return
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                flow.state.map { it.page }.distinctUntilChanged().filterNotNull().collect { page ->
                    open(flow, page.toUri())
                }
            }
        }
    }

    private fun open(flow: ICloudFlow, page: Uri) {
        val packages = activity.packageManager
        val view = Intent(Intent.ACTION_VIEW, page).addCategory(Intent.CATEGORY_BROWSABLE)
        val browser = signInBrowser(
            default = packages.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName,
            installed = packages.queryIntentServices(Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION), 0).mapNotNull { it.serviceInfo?.packageName },
        ) { CustomTabsClient.isAuthTabSupported(activity, it) }
        flow.onPageOpened()
        if (browser == null) return flow.onNoBrowser()
        val isPrivate = flow.state.value.asksForAccount && CustomTabsClient.isEphemeralBrowsingSupported(activity, browser)
        val tab = AuthTabIntent.Builder().setEphemeralBrowsingEnabled(isPrivate).build()
        // Another browser might open a Custom Tab.
        tab.intent.setPackage(browser)
        try {
            tab.launch(launcher, page, CALLBACK_SCHEME)
        } catch (_: ActivityNotFoundException) {
            // Removed or switched off in this very moment.
            flow.onNoBrowser()
        }
    }

    private companion object {
        /** The container's own scheme, the only one Apple accepts besides `https` (`docs/spec/05-icloud.md` §3.1). */
        const val CALLBACK_SCHEME = "cloudkit-icloud.com.khm.snippets"
    }
}

private const val CHROME = "com.android.chrome"

/**
 * The browser for Apple's page: the user's own, then Chrome, then any other, and only one with Auth
 * Tabs. Chrome comes before the rest because any app can say of itself that it is such a browser,
 * and the user types the password of the Apple Account there.
 */
internal fun signInBrowser(default: String?, installed: List<String>, hasAuthTab: (String) -> Boolean): String? =
    (listOfNotNull(default, CHROME) + installed).firstOrNull(hasAuthTab)
