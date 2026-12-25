package com.khm.snippets.android.platform

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri

/** The Android Sharesheet for plain text. */
interface ShareSheet {
    /** @param title Shown as the preview title (`EXTRA_TITLE`), or null. */
    fun shareText(text: String, title: String?)

    /** Shares a document this app has just written, with read access for the chosen app. */
    fun shareDocument(uri: String, mimeType: String)
}

class AndroidShareSheet(context: Context) : ShareSheet {
    private val appContext = context.applicationContext

    override fun shareText(text: String, title: String?) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text)
        if (title != null) send.putExtra(Intent.EXTRA_TITLE, title)
        choose(send)
    }

    override fun shareDocument(uri: String, mimeType: String) {
        val document = uri.toUri()
        val send = Intent(Intent.ACTION_SEND)
            .setType(mimeType)
            .putExtra(Intent.EXTRA_STREAM, document)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, document)
        choose(send)
    }

    // The system default chooser title is kept (screens-system.md §10).
    private fun choose(send: Intent) =
        appContext.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
