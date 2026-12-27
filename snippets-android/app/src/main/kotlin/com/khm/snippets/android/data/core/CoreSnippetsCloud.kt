package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.core.cloud.CloudAccount
import com.khm.snippets.core.cloud.CloudAccountFailure
import com.khm.snippets.core.cloud.CloudStage
import com.khm.snippets.core.sync.app.CloudBackend
import com.khm.snippets.core.sync.app.SyncBackend
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The Snippets Cloud account beside the library: what sync needs of it, and when it is told. */
class CoreSnippetsCloud(val account: CloudAccount, private val scope: CoroutineScope, private val io: CoroutineDispatcher) {
    val backend: SyncBackend = CloudBackend(account)

    /**
     * The library this device can sync with. Never waits for the network: what is saved is read once,
     * and an operation that runs now says itself when something has changed.
     */
    suspend fun connection(): SyncProvider.SnippetsCloud? {
        if (account.state.value.stage == CloudStage.UNAVAILABLE) quietly { account.refresh() }
        val state = account.state.value
        return state.library?.takeIf { state.stage == CloudStage.READY }?.let { SyncProvider.SnippetsCloud(it.displayId) }
    }

    /**
     * Sync has started: from here on it hears of changes. Before, it would have waited for itself.
     * Sign-ins that were given up are ended at the server now; that can wait, and the next sign-in
     * does it as well.
     */
    fun start(connectionsChanged: suspend () -> Unit) {
        account.connectionChanged = connectionsChanged
        scope.launch(io) { quietly { account.cleanUp() } }
    }

    /** What goes wrong here is said by the state of the account, or tried again by itself. */
    private suspend fun quietly(operation: suspend () -> Unit) {
        try {
            operation()
        } catch (_: CloudAccountFailure) {
            return
        }
    }
}
