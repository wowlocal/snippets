package com.khm.snippets.android.platform

import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.state.DurableFileIo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException

/**
 * A few texts by name in one small JSON file that is replaced as a whole. What [save] was given
 * survives a crash of the device once it returns, which `SharedPreferences` does not promise.
 *
 * Blocks; safe from any thread.
 *
 * @param io What replaces and removes the file; a test ends the process there.
 */
class DurableMapFile(private val file: File, private val io: DurableFileIo = DurableFileIo.Default) {
    private val lock = Any()
    private var known: Map<String, String>? = null

    /** The file is there and means nothing. Reading it again will not help; [save] replaces it. */
    class Damaged internal constructor(message: String) : IOException(message)

    /** Empty when there is no file. A file that cannot be understood is [Damaged], never "nothing saved". */
    @Throws(IOException::class)
    fun load(): Map<String, String> = synchronized(lock) {
        known ?: read().also { known = it }
    }

    @Throws(IOException::class)
    fun save(values: Map<String, String>): Unit = synchronized(lock) {
        val copy = values.toMap()
        // Whatever fails half way, the file is asked again.
        known = null
        val folder = file.absoluteFile.parentFile ?: throw IOException("no folder")
        if (copy.isEmpty()) {
            if (folder.exists()) io.removeDurably(file)
        } else {
            io.writeAtomically(Utf8.encode(JsonObject(copy.mapValues { JsonPrimitive(it.value) }).toString()), file, folder)
        }
        known = copy
    }

    private fun read(): Map<String, String> {
        val folder = file.absoluteFile.parentFile
        if (!file.exists()) {
            // `exists` also answers false when the folder cannot be read.
            if (folder != null && folder.exists() && folder.list() == null) throw IOException("the folder cannot be read")
            return emptyMap()
        }
        val text = Utf8.decodeStrict(file.readBytes()) ?: throw Damaged("not a text")
        try {
            return (Json.parseToJsonElement(text) as JsonObject).mapValues { (it.value as JsonPrimitive).content }
        } catch (failure: RuntimeException) {
            // Neither the text nor the parser's message, which quotes it, goes any further.
            throw Damaged("not a map of texts: ${failure.javaClass.simpleName}")
        }
    }
}
