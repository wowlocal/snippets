package com.khm.snippets.android.app

import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.core.LocalSyncController
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.StoreSyncDelegate
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.SecureSyncBookkeeping
import com.khm.snippets.core.vault.VaultProviderPolicy

/**
 * Everything sync takes part in while the library is built, opened and left. [None] is a device
 * without a provider; the sync coordinator replaces it in [CoreBackends].
 */
interface SyncSeams {
    /** Who owns the vault, and whether sync is on. Read before the vault store exists. */
    val policy: VaultProviderPolicy

    /** The projection sidecar, base and journal a move in or out of the vault has to respect. */
    fun bookkeeping(locations: StorageLocations): SecureSyncBookkeeping

    /** What hears every change, from before the first one. */
    fun delegate(store: LibraryStore): StoreSyncDelegate?

    fun controller(store: LibraryStore, locations: StorageLocations): SyncController

    /** The library and its vault are open, no edit has been accepted yet. */
    suspend fun onOpened(store: LibraryStore, vault: SecureSnippetStore) = Unit

    /** Everything is saved and the app is in the background: push a change that is still waiting. */
    suspend fun pushWaitingChange() = Unit

    object None : SyncSeams {
        override val policy: VaultProviderPolicy get() = VaultProviderPolicy.LocalOnly
        override fun bookkeeping(locations: StorageLocations): SecureSyncBookkeeping = SecureSyncBookkeeping.None
        override fun delegate(store: LibraryStore): StoreSyncDelegate? = null
        override fun controller(store: LibraryStore, locations: StorageLocations): SyncController = LocalSyncController(store, locations)
    }
}
