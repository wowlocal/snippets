package com.khm.snippets.core.sync.app

import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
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
            when (val pair = ProviderFiles(storage, provider, io).load()) {
                is ProviderFiles.Pair.Usable -> pair.base?.let { raise(provider, it, reviewed) }
                // It cannot take a fence now, and one day it is repaired, or readable again.
                is ProviderFiles.Pair.Broken, is ProviderFiles.Pair.TooNew ->
                    io.writeAtomically(ByteArray(0), mark(provider), storage.tmpFolder)
            }
        }
    }

    private fun raise(provider: ProtocolLocations, base: SyncBase, reviewed: Map<UUID, SyncEnvelope>) =
        ProviderFiles(storage, provider, io).write(base.reviewingRecoveredPrimary(reviewed, base.resumableReviewId ?: UUID.randomUUID()))

    /** Whether the library was restored while the files of [provider] could not take a fence: they prove no deletion. */
    suspend fun isOwedTo(provider: ProtocolLocations): Boolean = withContext(background) { io.exists(mark(provider)) }

    /** Raises the fence [provider] is still owed, now that its files can be used again as they are. */
    @Throws(IOException::class)
    suspend fun settle(provider: ProtocolLocations, base: SyncBase?, current: Map<UUID, SyncEnvelope>) = withContext(background) {
        if (base != null) raise(provider, base, current)
        io.removeDurably(mark(provider))
    }

    /** A repair has made new files that prove no deletion. */
    @Throws(IOException::class)
    suspend fun forgive(provider: ProtocolLocations) = withContext(background) { io.removeDurably(mark(provider)) }

    private fun mark(provider: ProtocolLocations) = File(provider.folder, MARK)

    private companion object {
        /** Beside base and journal. It goes last: found once too often it only keeps a deletion from being sent. */
        const val MARK = "library-restored"
    }
}
