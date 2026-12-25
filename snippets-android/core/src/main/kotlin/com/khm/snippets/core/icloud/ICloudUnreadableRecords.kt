package com.khm.snippets.core.icloud

import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.io.AtomicFileWriter
import com.khm.snippets.core.io.FileRead
import java.io.File
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Records of the library that did not open when its key was last proven by a link, by name
 * and generation: `unreadable.json` beside `base.json`. They say nothing about the key (see
 * [ICloudTransport.proveKeyAfterLinking]).
 *
 * Disposable. Without the file one damaged record can stop the phone's writes until any
 * device saves another record, or the phone is linked again.
 */
internal class ICloudUnreadableRecords(stateDirectory: File, private val temporaryDirectory: File) {
    private val file = File(stateDirectory, FILE_NAME)

    /** Name to generation. Empty when the file is missing or damaged. */
    fun read(): Map<String, String> {
        val text = (FileRead.read(file) as? FileRead.Bytes)?.data?.let(Utf8::decodeStrict) ?: return emptyMap()
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
        if ((root?.get("schemaVersion") as? JsonPrimitive)?.intOrNull != SCHEMA_VERSION) return emptyMap()
        val records = root["records"] as? JsonObject ?: return emptyMap()
        return records.mapNotNull { (name, tag) -> (tag as? JsonPrimitive)?.contentOrNull?.let { name to it } }.toMap()
    }

    @Throws(IOException::class)
    fun replace(records: Map<String, String>) {
        if (records.isEmpty()) return AtomicFileWriter.removeDurablyIfPresent(file)
        val json = buildJsonObject {
            put("schemaVersion", SCHEMA_VERSION)
            putJsonObject("records") { for ((name, tag) in records.toSortedMap()) put(name, tag) }
        }
        AtomicFileWriter.write(Utf8.encode(json.toString()), file, temporaryDirectory)
    }

    companion object {
        const val FILE_NAME = "unreadable.json"
        private const val SCHEMA_VERSION = 1
    }
}
