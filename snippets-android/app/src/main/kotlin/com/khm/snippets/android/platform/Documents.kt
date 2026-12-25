package com.khm.snippets.android.platform

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** What reading a document gave. */
sealed interface DocumentRead {
    /** @param name Display name of the document, for a dialog. Never logged. */
    class Content(val data: ByteArray, val name: String) : DocumentRead

    data object TooLarge : DocumentRead
    data object Unreadable : DocumentRead
}

/**
 * Documents the user picked, or that another app handed over, by their URI as text. Permissions
 * are used once and never persisted. Every function is main-safe unless it says otherwise.
 */
interface Documents {
    /** Reads at most [maximumBytes]; a longer document is [DocumentRead.TooLarge] and not kept. */
    suspend fun read(uri: String, maximumBytes: Int): DocumentRead

    /** Replaces the content. False when it could not be written completely. */
    suspend fun write(uri: String, data: ByteArray): Boolean

    /** A stream that replaces the content. Blocking: for a caller already off the main thread. */
    @Throws(IOException::class)
    fun openForWriting(uri: String): OutputStream

    /** Removes a document this app has just created and could not fill. Best effort. */
    suspend fun discard(uri: String)
}

class AndroidDocuments(context: Context, private val io: CoroutineDispatcher = Dispatchers.IO) : Documents {
    private val appContext = context.applicationContext
    private val resolver: ContentResolver get() = appContext.contentResolver

    override suspend fun read(uri: String, maximumBytes: Int): DocumentRead = withContext(io) {
        val parsed = uri.toUri()
        if (!isForeign(parsed)) return@withContext DocumentRead.Unreadable
        providerCall {
            resolver.openInputStream(parsed)?.use { stream ->
                // One byte more than allowed tells a full document from one that goes on.
                val data = readUpTo(stream, maximumBytes + 1)
                if (data.size > maximumBytes) DocumentRead.TooLarge else DocumentRead.Content(data, displayName(parsed))
            }
        } ?: DocumentRead.Unreadable
    }

    override suspend fun write(uri: String, data: ByteArray): Boolean = withContext(io) {
        providerCall {
            openForWriting(uri).use { it.write(data) }
            true
        } ?: false
    }

    override fun openForWriting(uri: String): OutputStream =
        // "wt": without truncation a shorter export would keep the tail of a longer old file.
        resolver.openOutputStream(uri.toUri(), "wt") ?: throw IOException("the document cannot be opened")

    override suspend fun discard(uri: String) {
        withContext(io) { providerCall { DocumentsContract.deleteDocument(resolver, uri.toUri()) } }
    }

    /** A `file` URI from outside must not name this app's own private files. */
    private fun isForeign(uri: Uri): Boolean = when (uri.scheme) {
        ContentResolver.SCHEME_CONTENT -> true
        ContentResolver.SCHEME_FILE -> try {
            val path = File(uri.path.orEmpty()).canonicalPath
            !path.startsWith(appContext.dataDir.canonicalPath + File.separator)
        } catch (_: IOException) {
            false
        }
        else -> false
    }

    private fun displayName(uri: Uri): String {
        val fromProvider = if (uri.scheme != ContentResolver.SCHEME_CONTENT) {
            null
        } else {
            providerCall {
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
                }
            }
        }
        return fromProvider?.takeIf(String::isNotBlank) ?: uri.lastPathSegment?.substringAfterLast('/').orEmpty()
    }

    /** Null for anything a foreign provider throws at us; it is not our code and may throw what it likes. */
    private inline fun <T> providerCall(block: () -> T?): T? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    private fun readUpTo(stream: java.io.InputStream, limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_BYTES)
        while (out.size() < limit) {
            val count = stream.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (count < 0) break
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
    }
}
