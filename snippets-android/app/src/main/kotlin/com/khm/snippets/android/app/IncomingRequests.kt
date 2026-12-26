package com.khm.snippets.android.app

import android.content.Intent
import kotlinx.coroutines.channels.Channel

/** Something another app, a link or a launcher shortcut asked of this one. */
sealed interface IncomingRequest {
    data class Link(val url: String) : IncomingRequest {
        /** A share link carries a whole snippet. */
        override fun toString(): String = "Link(<hidden>)"
    }

    data class SharedText(val text: String?, val subject: String?) : IncomingRequest {
        override fun toString(): String = "SharedText(<hidden>)"
    }

    data class Document(val uri: String) : IncomingRequest {
        override fun toString(): String = "Document(<hidden>)"
    }

    /** Apple's page has returned (`docs/spec/05-icloud.md` §3.4); the address holds the sign-in. */
    data class ICloudCallback(val address: String) : IncomingRequest {
        override fun toString(): String = "ICloudCallback(<hidden>)"
    }

    /** `snippets://icloud-link?code=…`, from the QR code on an Apple device. */
    data class ICloudLinkCode(val code: String) : IncomingRequest {
        override fun toString(): String = "ICloudLinkCode(<hidden>)"
    }

    data object NewSnippet : IncomingRequest
    data object NewFromClipboard : IncomingRequest
    data object Search : IncomingRequest
}

/** Requests in arrival order, kept until the UI handles them one by one. */
class IncomingRequests {
    private val channel = Channel<IncomingRequest>(Channel.BUFFERED)

    fun offer(request: IncomingRequest) {
        channel.trySend(request)
    }

    suspend fun next(): IncomingRequest = channel.receive()
}

/** Reads the intents of `MainActivity`. Anything it does not recognise is a plain launch. */
object IncomingIntents {
    const val ACTION_NEW_SNIPPET = "com.khm.snippets.android.action.NEW_SNIPPET"
    const val ACTION_NEW_FROM_CLIPBOARD = "com.khm.snippets.android.action.NEW_FROM_CLIPBOARD"
    const val ACTION_SEARCH = "com.khm.snippets.android.action.SEARCH"
    private const val LINK_SCHEME = "snippets"
    private const val ICLOUD_SCHEME = "cloudkit-icloud.com.khm.snippets"
    private const val ICLOUD_LINK_HOST = "icloud-link"

    /** Generous for 27 symbols with separators. */
    private const val MAXIMUM_CODE_LENGTH = 64

    /** Opened again from Recents after it was finished: the request was handled then. */
    internal fun isReplay(flags: Int): Boolean = flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

    fun read(intent: Intent?): IncomingRequest? {
        if (intent == null || isReplay(intent.flags)) return null
        return when (intent.action) {
            ACTION_NEW_SNIPPET -> IncomingRequest.NewSnippet
            ACTION_NEW_FROM_CLIPBOARD -> IncomingRequest.NewFromClipboard
            ACTION_SEARCH -> IncomingRequest.Search
            Intent.ACTION_SEND -> IncomingRequest.SharedText(
                text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
                subject = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString(),
            )
            Intent.ACTION_VIEW -> {
                // The text as it was sent: parsing is `core.interchange`'s, not `Uri`'s.
                val url = intent.dataString
                when {
                    url == null -> null
                    intent.scheme.equals(ICLOUD_SCHEME, ignoreCase = true) -> IncomingRequest.ICloudCallback(url)
                    intent.scheme.equals(LINK_SCHEME, ignoreCase = true) && intent.data?.host.equals(ICLOUD_LINK_HOST, ignoreCase = true) ->
                        intent.data?.getQueryParameter("code")?.takeIf { it.length <= MAXIMUM_CODE_LENGTH }?.let(IncomingRequest::ICloudLinkCode)
                    intent.scheme.equals(LINK_SCHEME, ignoreCase = true) -> IncomingRequest.Link(url)
                    else -> IncomingRequest.Document(url)
                }
            }
            else -> null
        }
    }
}
