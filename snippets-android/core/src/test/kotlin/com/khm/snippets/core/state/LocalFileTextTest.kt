package com.khm.snippets.core.state

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.projection.ProjectionSidecarFile
import com.khm.snippets.core.projection.ProjectionSidecarLoad
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseCodec
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.SyncJournalCodec
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncTokenCodingFailure
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * Swift reads the four local sync files with `JSONDecoder`, for which a leading U+FEFF is
 * part of a string and of a key like any other scalar.
 */
class LocalFileTextTest {

    private val mark = "\uFEFF"

    @Test fun textKeepsItsLeadingByteOrderMark() {
        val halt = Halt(HaltReason.MASS_DELETION, HaltDetail.of("code", mapOf("first" to "$mark${mark}value", "second" to mark)), 1.0)
        val state = SyncState(TEST_DEVICE, halt = halt)
        assertEquals(state, SyncStateCodec.decode(SyncStateCodec.encode(state)))
        val cursor = SyncCursor("${mark}9")
        assertEquals(cursor, SyncCursor.fromJsonValue(cursor.toJsonValue()))
        assertEquals(cursor, SyncBaseCodec.decode(SyncBaseCodec.encode(SyncBase.EMPTY.adoptingCursor(cursor, null))).cursor)
    }

    /** Dropping the mark accepted a key or a base64 text this app never wrote. */
    @Test fun aMarkBeforeAKeyOrABase64TextIsNotOverlooked() {
        val base = SyncBase.EMPTY.recording(listOf(testEnvelope(1)))
        val journal = SyncJournal.EMPTY
        fun marked(data: ByteArray, key: String) = String(data, Charsets.UTF_8).replaceFirst("\"$key\"", "\"$mark$key\"").toByteArray()

        assertFailsWith<StrictDecodeFailure> { SyncBaseCodec.decode(marked(SyncBaseCodec.encode(base), "envelopes")) }
        assertFailsWith<StrictDecodeFailure> { SyncJournalCodec.decode(marked(SyncJournalCodec.encode(journal), "entries")) }
        assertFailsWith<StrictDecodeFailure> { SyncStateCodec.decode(marked(SyncStateCodec.encode(SyncState(TEST_DEVICE)), "generation")) }

        val encoded = SyncBaseCodec.encode(base)
        val text = String(encoded, Charsets.UTF_8)
        val body = Regex("\"([A-Za-z0-9+/=\\\\]{200,})\"").find(text)!!.groupValues[1]
        val damaged = text.replace(body, mark + body).toByteArray()
        assertFailsWith<StrictDecodeFailure> { SyncBaseCodec.decode(damaged) }
        assertIs<ProjectionSidecarLoad.Unreadable>(ProjectionSidecarFile.decode(FileRead.Bytes(damaged)))
        assertIs<ProjectionSidecarLoad.Loaded>(ProjectionSidecarFile.decode(FileRead.Bytes(encoded)))

        val identity = SyncAccountIdentity(byteArrayOf(1, 2, 3)).toJsonValue()
        val members = identity.objectOrNull!!.toMutableMap()
        members["data"] = JsonValue.of(mark + members.getValue("data").textOrNull)
        assertFailsWith<SyncTokenCodingFailure.Decoding> { SyncAccountIdentity.fromJsonValue(parseJson(JsonValue.Object(members).bytes())) }
    }
}
