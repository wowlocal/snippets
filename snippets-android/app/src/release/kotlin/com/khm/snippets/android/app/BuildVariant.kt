package com.khm.snippets.android.app

import android.content.Intent
import com.khm.snippets.android.SnippetsApplication

/** What differs between build types. Release builds: nothing is watched and every launch extra is ignored. */
@Suppress("UNUSED_PARAMETER")
object BuildVariant {
    fun onProcessStart() = Unit

    fun onLaunch(application: SnippetsApplication, intent: Intent?) = Unit
}
