package com.khm.snippets.android.feature.shared

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/** An import or export flow to start. */
sealed interface TransferRequest {
    /** Import, from a document the user picks. */
    data object Import : TransferRequest

    /** Export for Sharing: readable JSON without secure entries. */
    data object ExportForSharing : TransferRequest
    data object EncryptedBackup : TransferRequest

    /** Another app opened a document with Snippets. */
    data class OpenDocument(val uri: String) : TransferRequest {
        override fun toString(): String = "OpenDocument(<hidden>)"
    }
}

/**
 * Starts the flows of `feature.transfer` from wherever they are offered: the library's More
 * menu, the empty states, Settings › Backup, another app. They run on top of the current screen
 * (screens-settings-data.md §7).
 */
class TransferRequests {
    private val channel = Channel<TransferRequest>(Channel.BUFFERED)

    val flow: Flow<TransferRequest> = channel.receiveAsFlow()

    fun send(request: TransferRequest) {
        channel.trySend(request)
    }
}
