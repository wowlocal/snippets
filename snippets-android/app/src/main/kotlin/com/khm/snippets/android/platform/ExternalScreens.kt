package com.khm.snippets.android.platform

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.core.net.toUri

/** Opens [url] in a Custom Tab, or in the browser where there is none. Does nothing without either. */
fun Context.openWebPage(url: String) {
    // The documented wire form of an empty `CustomTabsIntent`; the library would add nothing else.
    val extras = Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) }
    startIfPossible(Intent(Intent.ACTION_VIEW, url.toUri()).putExtras(extras))
}

/** The system screen where a screen lock is set. */
fun Context.openSecuritySettings() = startIfPossible(Intent(Settings.ACTION_SECURITY_SETTINGS))

private fun Context.startIfPossible(intent: Intent) {
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // A device without a browser or without this settings screen.
    }
}
