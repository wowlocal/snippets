package com.khm.snippets.android

import android.app.Application
import androidx.annotation.VisibleForTesting
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.BuildVariant
import com.khm.snippets.core.text.FoundationTables
import kotlinx.coroutines.launch

/** Builds the [AppContainer] once per process, warms the text tables and starts loading the library. */
class SnippetsApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        BuildVariant.onProcessStart()
        container = AppContainer(this)
        // Another process of ours (a debug build has one) must not open the library a second time.
        if (getProcessName() != packageName) return
        // The fold and grapheme tables take a few milliseconds to parse; never on the main thread.
        container.appScope.launch(container.dispatchers.default) { FoundationTables.warmUp() }
        container.open()
    }

    /** Instrumented tests and the debug demo start from a graph of their own, before an activity uses it. */
    @VisibleForTesting
    fun replaceContainer(replacement: AppContainer) {
        container = replacement
    }
}
