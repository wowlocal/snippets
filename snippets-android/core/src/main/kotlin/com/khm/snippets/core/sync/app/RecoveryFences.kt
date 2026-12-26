package com.khm.snippets.core.sync.app

import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * The merge fence of a restored library, for the providers no engine is running for.
 *
 * A library that was put back after damage may be incomplete. The engine makes sure that its own
 * provider takes nothing it lacks for a deletion. Every other provider this device has synced
 * with still has a base that says otherwise, and would act on it when the user goes back to it.
 * (Swift protects the active one only.)
 */
internal class RecoveryFences(
    private val storage: StorageLocations,
    private val io: DurableFileIo,
    private val background: CoroutineDispatcher,
) {
    /**
     * Requires that the library cannot be edited yet. Repeating it is harmless.
     *
     * @param reviewed the restored library.
     * @param except the provider whose engine does this itself.
     */
    @Throws(IOException::class)
    suspend fun raise(reviewed: Map<UUID, SyncEnvelope>, except: ProtocolLocations?): Unit = withContext(background) {
        for (provider in ProviderFiles.all(storage)) {
            if (provider == except) continue
            val files = ProviderFiles(storage, provider, io)
            // A pair that cannot be used stays stopped until its repair, which raises its own fence.
            val base = (files.load() as? ProviderFiles.Pair.Usable)?.base ?: continue
            files.write(base.reviewingRecoveredPrimary(reviewed, base.resumableReviewId ?: UUID.randomUUID()))
        }
    }
}
