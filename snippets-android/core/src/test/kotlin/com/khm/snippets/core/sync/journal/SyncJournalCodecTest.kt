package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures.id
import com.khm.snippets.core.merge.MergeFixtures.plainEnvelope
import com.khm.snippets.core.state.StrictDecodeFailure
import com.khm.snippets.core.state.StrictDecodeFailure.Kind
import com.khm.snippets.core.state.anotherType
import com.khm.snippets.core.state.bytes
import com.khm.snippets.core.state.dotted
import com.khm.snippets.core.state.edited
import com.khm.snippets.core.state.objectAt
import com.khm.snippets.core.state.objectPaths
import com.khm.snippets.core.state.parseJson
import com.khm.snippets.core.state.utf8
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal.ConflictDependency
import com.khm.snippets.core.sync.journal.SyncJournal.ConflictRequirement
import com.khm.snippets.core.sync.journal.SyncJournal.Entry
import com.khm.snippets.core.sync.journal.SyncJournal.Offered
import com.khm.snippets.core.sync.journal.SyncJournalCodec.EncodeFailure
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.wire.SyncEnvelope
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The strict `journal.json` codec: the decoder tests of `SyncJournalTests` and
 * `SyncConflictDependencyTests`, and the strictness this app adds.
 */
class SyncJournalCodecTest {

    private val secure = SecureConflict()
    private val second = SecureConflict(losingBody = "second losing", losingRevision = 250)
    private val sealed = sealedCopy(secure)
    private val plain = PlainConflict()
    private val confirmed = SyncBase.EMPTY.recordingConfirmed(plain.copy, version("copy")).recordingConfirmed(sealed, version("sealed"))

    /** Every key of the format at least once: an entry under review with an offer, an accepted secure copy, an offered plain one, an arrival. */
    private val full: SyncJournal = run {
        val edited = plainEnvelope(id(1), 300, DEVICE_A, "desired")
        val offered = plainEnvelope(id(1), 200, DEVICE_A, "offered")
        val entry = Entry(
            edited, Offered(offered, 2, version("v1")), 3, plainEnvelope(id(1), 150, DEVICE_A, "reviewed"), true,
            plainEnvelope(id(1), 100, DEVICE_A, "older"), plainEnvelope(id(1), 120, DEVICE_A, "older offer"),
            SyncJournal.Seen(plainEnvelope(id(1), 130, DEVICE_B, "seen"), "b".repeat(64)),
        )
        val absent = Entry(plainEnvelope(id(2), 100, DEVICE_A, "known absence"), null, 1, null, true)
        val settled = SyncJournal.EMPTY.stageConflictDependency(plain.source, listOf(plain.copy)).markOffered(listOf(plain.copy))
            .acknowledge(listOf(plain.copy.id), confirmed).markOffered(listOf(plain.source), confirmed)
        val withCarrier = SyncJournal.EMPTY.stageConflictDependency(secure.source).recordConflictCopyEvidence(listOf(sealed))
            .markOffered(listOf(sealed), confirmed)
        val missing = withCarrier.conflictDependencies.mapValues { (_, edge) ->
            edge.with(requirements = edge.requirements.mapValues { it.value.with(isMissingFromRecovery = true) })
        }
        SyncJournal(mapOf(id(1) to entry, id(2) to absent), settled.conflictDependencies + missing, "a".repeat(64))
            .expectingArrivals(listOf(plainEnvelope(id(3), 100, DEVICE_B, "just fetched")))
    }

    private val document: JsonValue = parseJson(SyncJournalCodec.encode(full))

    private fun undecodable(bytes: ByteArray, label: String): StrictDecodeFailure {
        val result = SyncJournalCodec.read(bytes)
        if (result !is SyncJournalCodec.ReadResult.Undecodable) fail("$label decoded as $result")
        return result.failure
    }

    private fun stored(envelope: SyncEnvelope): JsonValue = JsonValue.of(Base64Std.encode(envelope.canonicalBytes()))

    @Test
    fun aFullJournalRoundTripsAndTheMinimalDocumentIsTheEmptyJournal() {
        val bytes = SyncJournalCodec.encode(full)
        val decoded = SyncJournalCodec.decode(bytes)
        assertEquals(full, decoded)
        assertContentEquals(bytes, SyncJournalCodec.encode(decoded))
        assertEquals(SyncJournalCodec.KEYS, document.objectOrNull!!.keys)
        assertEquals(
            SyncJournal.EMPTY,
            SyncJournalCodec.decode(utf8("{\"schemaVersion\":5,\"entries\":{},\"conflictDependencies\":{}}")),
        )
        assertTrue(decoded.entry(id(2))!!.reviewedLocalSnapshotKnown && !decoded.entry(id(2))!!.reviewedLocalExistence)
    }

    /** `schema-5.json` was written by the last build before schema 6: the journal of this test, as far as that build knew it. */
    @Test
    fun aJournalOfSchemaFiveOpensUnchangedAndIsWrittenAsSix() {
        val stored = javaClass.getResourceAsStream("/fixtures/journal/schema-5.json")!!.use { it.readBytes() }
        val number = Regex("\"schemaVersion\"( ?): 5")
        val text = String(stored)
        val decoded = assertIs<SyncJournalCodec.ReadResult.Decoded>(SyncJournalCodec.read(stored)).journal
        assertEquals(full.entries.keys, decoded.entries.keys)
        assertEquals(full.conflictDependencies.keys, decoded.conflictDependencies.keys)
        assertTrue(decoded.entries.values.all { it.seen == null })
        assertTrue(decoded.conflictDependencies.values.none { edge -> edge.requirements.values.any { it.isMissingFromRecovery } })
        assertTrue(text.lines().count { it.startsWith("  \"") && number.containsMatchIn(it) } == 1)
        val rewritten = text.lines().joinToString("\n") { if (it.startsWith("  \"")) it.replace(number, "\"schemaVersion\"$1: 6") else it }
        assertEquals(rewritten, String(SyncJournalCodec.encode(decoded)))
    }

    @Test
    fun theSeenVersionOfAnEntryIsChecked() {
        val entry = Entry(plainEnvelope(id(1), 300, DEVICE_A, "desired"), null, 1)
        val live = plainEnvelope(id(1), 200, DEVICE_B, "seen")
        fun journal(seen: SyncJournal.Seen) =
            SyncJournal(mapOf(id(1) to Entry(entry.desired, null, 1, seen = seen)), emptyMap(), null)
        val withoutBase = journal(SyncJournal.Seen(live, null))
        assertEquals(withoutBase, SyncJournalCodec.decode(SyncJournalCodec.encode(withoutBase)))
        for ((label, seen) in listOf(
            "another record" to SyncJournal.Seen(plainEnvelope(id(2), 200, DEVICE_B, "seen"), null),
            "a deletion" to SyncJournal.Seen(SyncEnvelope.tombstone(id(1), secure = false, hlc = live.hlc, origin = DEVICE_B), null),
            "no hash" to SyncJournal.Seen(live, "B".repeat(64)),
        )) {
            assertFailsWith<SyncJournalCodec.EncodeFailure>(label) { SyncJournalCodec.encode(journal(seen)) }
        }
    }

    /** Written only while an apply is unfinished, so that a settled journal is the same document as before. */
    @Test
    fun arrivalsAreLeftOutWhenThereAreNoneAndCheckedWhenThereAre() {
        assertTrue("arrivals" !in parseJson(SyncJournalCodec.encode(full.settlingArrivals())).objectOrNull!!.keys)
        fun with(arrivals: String) = utf8("{\"schemaVersion\":5,\"entries\":{},\"conflictDependencies\":{},\"arrivals\":$arrivals}")
        val live = plainEnvelope(id(3), 100, DEVICE_B, "just fetched")
        val deleted = SyncEnvelope.tombstone(id(3), secure = false, hlc = live.hlc, origin = DEVICE_B)
        fun text(envelope: SyncEnvelope) = Base64Std.encode(envelope.canonicalBytes())
        assertEquals(SyncJournal(arrivals = listOf(live)), SyncJournalCodec.decode(with("{\"${id(3)}\":\"${text(live)}\"}")))
        undecodable(with("{}"), "no arrivals")
        undecodable(with("null"), "null arrivals")
        undecodable(with("{\"${id(4)}\":\"${text(live)}\"}"), "an arrival under another id")
        undecodable(with("{\"${id(3)}\":\"${text(deleted)}\"}"), "a deletion does not arrive")
        undecodable(with("{\"${id(3)}\":\"####\"}"), "not Base64")
    }

    /** `syntacticallyValidTruncationsAreUnreadableRatherThanEmpty`, `malformedV2DependencyGraphFailsClosed`. */
    @Test
    fun syntacticallyValidTruncationsAreUnreadableRatherThanEmpty() {
        for (text in listOf(
            "{}", "[]", "null", "", "{\"schemaVersion\":5}", "{\"schemaVersion\":5,\"entries\":{}}",
            "{\"schemaVersion\":5,\"entries\":null,\"conflictDependencies\":{}}",
            "{\"schemaVersion\":5,\"entries\":{},\"conflictDependencies\":[]}",
            "{\"schemaVersion\":\"5\",\"entries\":{},\"conflictDependencies\":{}}",
            "{\"schemaVersion\":5,\"entries\":{},\"entries\":{},\"conflictDependencies\":{}}",
        )) {
            undecodable(utf8(text), text)
        }
        val bytes = SyncJournalCodec.encode(full)
        for (length in 0 until bytes.size - 1 step 97) undecodable(bytes.copyOf(length), "the first $length bytes")
    }

    /** `futureJournalWithDependencyGraphIsNotDecodedOrRewritten`; older schemas too: this app never wrote one. */
    @Test
    fun anyOtherSchemaIsUnsupportedAndNeverEmpty() {
        for (schema in listOf(0L, 1, 2, 3, 4, 7, 99)) {
            val result = SyncJournalCodec.read(utf8("{\"schemaVersion\":$schema,\"entries\":{\"future\":true}}"))
            assertEquals(SyncJournalCodec.ReadResult.Unsupported(schema), result)
            assertFailsWith<StrictDecodeFailure> { SyncJournalCodec.decode(utf8("{\"schemaVersion\":$schema,\"entries\":{},\"conflictDependencies\":{}}")) }
        }
    }

    /** Every key at every level: gone, null, of another type; and one key too many. */
    @Test
    fun everyKeyIsRequiredTypedAndKnown() {
        val optional = setOf(
            "offered", "recordVersion", "reviewedLocalAncestor", "preReviewMergeAncestor", "preReviewOffer",
            "sourceOffered", "acceptedRecordVersion", "reviewedRecoveryFingerprint", "arrivals", "seen", "confirmedHash",
            "missingFromRecovery",
        )
        var checked = 0
        for (path in objectPaths(document)) {
            undecodable(document.edited(path) { it["futureField"] = JsonValue.of(true) }.bytes(), "${dotted(path)}.futureField")
            val isMap = path.lastOrNull() in setOf("entries", "conflictDependencies", "requirements", "arrivals")
            for ((key, value) in document.objectAt(path)) {
                val label = "${dotted(path)}.$key"
                undecodable(document.edited(path) { it[key] = JsonValue.Null }.bytes(), "$label = null")
                undecodable(document.edited(path) { it[key] = anotherType(value) }.bytes(), "$label of another type")
                if (isMap) continue
                val without = document.edited(path) { it.remove(key) }.bytes()
                checked += 1
                if (key !in optional || path.isEmpty() && key !in setOf("reviewedRecoveryFingerprint", "arrivals")) {
                    undecodable(without, "$label removed")
                } else if (key == "reviewedLocalAncestor") {
                    assertEquals(Kind.INCONSISTENT, undecodable(without, label).kind, "`schemaFourRequiresEveryReviewedExistenceFact`")
                } else {
                    assertIs<SyncJournalCodec.ReadResult.Decoded>(SyncJournalCodec.read(without), label)
                }
            }
        }
        assertTrue(checked > 40, "$checked keys")
    }

    private fun entryPath() = listOf("entries", id(1).toString())

    private fun requirementPath(copy: SyncEnvelope): List<String> {
        val provenance = ConflictCopies.conflictCopyProvenance(copy)!!
        return listOf("conflictDependencies", provenance.sourceId.toString(), "requirements", provenance.fingerprint)
    }

    private fun refuses(label: String, path: List<String>, change: (MutableMap<String, JsonValue>) -> Unit) {
        undecodable(document.edited(path, change).bytes(), label)
    }

    @Test
    fun anEntryThatContradictsItselfIsRefused() {
        val other = stored(plainEnvelope(id(9), 100, DEVICE_A, "another record"))
        for (key in listOf("desired", "reviewedLocalAncestor", "preReviewMergeAncestor", "preReviewOffer")) {
            refuses("$key of another record", entryPath()) { it[key] = other }
            refuses("$key not base64", entryPath()) { it[key] = JsonValue.of("not-base64") }
            refuses("$key not an envelope", entryPath()) { it[key] = JsonValue.of(Base64Std.encode(utf8("{}"))) }
        }
        refuses("offer of another record", entryPath() + "offered") { it["envelope"] = other }
        refuses("unpadded base64", entryPath()) { entry ->
            val text = entry.getValue("desired").textOrNull!!
            entry["desired"] = JsonValue.of(if (text.endsWith("=")) text.trimEnd('=') else "$text\n")
        }
        refuses("generation 0", entryPath()) { it["generation"] = JsonValue.of(0) }
        refuses("offer generation 0", entryPath() + "offered") { it["generation"] = JsonValue.of(0) }
        refuses("offer from a later generation", entryPath() + "offered") { it["generation"] = JsonValue.of(4) }
        refuses("a deleted reviewed ancestor", entryPath()) {
            it["reviewedLocalAncestor"] = stored(plainEnvelope(id(1), 1, DEVICE_A, "x").tombstoned(plain.source.hlc, DEVICE_A))
        }
        refuses("ancestry without a review", entryPath()) {
            it["reviewedLocalSnapshotKnown"] = JsonValue.of(false)
            it["reviewedLocalExistence"] = JsonValue.of(false)
        }
        refuses("a wrong existence fact", entryPath()) { it["reviewedLocalExistence"] = JsonValue.of(false) }
        refuses("a malformed version", entryPath() + "offered" + "recordVersion") { it["schemaVersion"] = JsonValue.of(2) }
        refuses("an entry under another key", listOf("entries")) { it[id(3).toString()] = it.remove(id(1).toString())!! }
        refuses("a malformed fingerprint", emptyList()) { it["reviewedRecoveryFingerprint"] = JsonValue.of("A".repeat(64)) }
    }

    /** The `v3DecoderRejects…` tests, and `twoCarrierVariantsClaiming…`'s journal shape. */
    @Test
    fun aDependencyThatContradictsItselfIsRefused() {
        val carrying = requirementPath(sealed)
        val source = carrying.take(2)
        val ordinary = requirementPath(plain.copy)
        refuses("an untracked understood carrier", source) {
            it["sourceSnapshot"] = stored(secure.source.withExtension(second.variant.extensionKey, second.carrier))
        }
        refuses("a source without the tracked carrier", source) { it["sourceSnapshot"] = stored(secure.release) }
        refuses("another source", source) { it["sourceSnapshot"] = stored(plain.source) }
        refuses("a source offer with a carrier", source) {
            it["sourceOffered"] = JsonValue.obj("envelope" to stored(secure.source), "generation" to JsonValue.of(1))
        }
        refuses("a source offer of another record", ordinary.take(2) + "sourceOffered") { it["envelope"] = stored(secure.release) }
        refuses("no requirement", source) { it["requirements"] = JsonValue.Object(emptyMap()) }
        refuses("another copy id", carrying) { it["copyID"] = JsonValue.of(id(8).toString()) }
        refuses("a copy that is missing and was there", carrying) { it["reachedLibrary"] = JsonValue.of(true) }
        refuses("a copy that is not missing", carrying) { it["missingFromRecovery"] = JsonValue.of(false) }
        refuses("an uppercase copy id", carrying) { it["copyID"] = JsonValue.of(sealed.id.toString().uppercase()) }
        refuses("another fingerprint", carrying) { it["fingerprint"] = JsonValue.of("c".repeat(64)) }
        refuses("another carrier key", carrying) {
            it["carrierKey"] = JsonValue.of(ConflictCopies.CONTENT_CONFLICT_V1_EXTENSION_PREFIX + "c".repeat(64))
        }
        refuses("another carrier value", carrying) { it["carrierValue"] = JsonValue.of(Base64Std.encode(CanonicalJson.encode(JsonValue.Null))) }
        refuses("a carrier value that is not JSON", carrying) { it["carrierValue"] = JsonValue.of(Base64Std.encode(utf8("{"))) }
        refuses("a key without a value", carrying) { it.remove("carrierValue") }
        refuses("a value without a key", carrying) { it.remove("carrierKey") }
        refuses("an offer without the frozen copy", carrying) { it.remove("snapshot") }
        refuses("an acceptance without the frozen copy", ordinary) { it.remove("snapshot") }
        refuses("neither copy nor carrier", carrying) { for (key in listOf("carrierKey", "carrierValue", "snapshot", "offered")) it.remove(key) }
        refuses("an offer of other bytes", carrying + "offered") { it["envelope"] = stored(sealedCopy(secure, "nonce-2")) }
        refuses("a deleted copy", ordinary) { it["snapshot"] = stored(ConflictCopies.retainedCopyIdentity(plain.copy)!!) }
        refuses("a copy with another provenance", ordinary) {
            it["snapshot"] = stored(
                plain.copy.withExtension(ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY, ConflictCopies.conflictCopyProvenance(id(7), ordinary.last())),
            )
        }
        refuses("an acceptance of no version", ordinary) { it["acceptedRecordVersion"] = JsonValue.obj("version" to JsonValue.Null) }
        refuses("a dependency under another key", listOf("conflictDependencies")) { it[id(3).toString()] = it.remove(source.last())!! }
    }

    /** Whatever the reader would refuse is not written. */
    @Test
    fun theEncoderRefusesWhatTheDecoderWouldRefuse() {
        val desired = plainEnvelope(id(1), 100, DEVICE_A, "desired")
        val other = plainEnvelope(id(2), 100, DEVICE_A, "other")
        fun reason(journal: SyncJournal) = assertFailsWith<EncodeFailure> { SyncJournalCodec.encode(journal) }.reason
        fun entry(entry: Entry) = SyncJournal(mapOf(id(1) to entry))
        for (bad in listOf(
            Entry(desired, null, 0), Entry(desired, Offered(other, 1), 1), Entry(desired, Offered(desired, 2), 1),
            Entry(desired, null, 1, other), Entry(desired, null, 1, desired.tombstoned(desired.hlc, DEVICE_A)),
            Entry(desired, null, 1, desired, false), Entry(desired, null, 1, null, false, desired),
            Entry(desired, null, 1, null, false, null, desired), Entry(desired, null, 1, null, true, null, other),
        )) {
            assertEquals(EncodeFailure.Reason.INCONSISTENT_ENTRY, reason(entry(bad)))
        }
        assertEquals(
            EncodeFailure.Reason.RECORD_VERSION_TOO_LARGE,
            reason(entry(Entry(desired, Offered(desired, 1, SyncRecordVersion(ByteArray(SyncRecordVersion.MAXIMUM_DATA_BYTES + 1))), 1))),
        )
        assertEquals(EncodeFailure.Reason.INVALID_REVIEW_FINGERPRINT, reason(SyncJournal(reviewedRecoveryFingerprint = "x")))
        val unencodable = desired.withExtension("number", JsonValue.of(Double.NaN))
        assertEquals(EncodeFailure.Reason.ENVELOPE_NOT_CANONICAL, reason(entry(Entry(unencodable, null, 1))))

        val fingerprint = secure.variant.fingerprint
        fun edge(source: SyncEnvelope, vararg requirements: ConflictRequirement, offered: Offered? = null) =
            SyncJournal(emptyMap(), mapOf(source.id to ConflictDependency(source, requirements.associateBy { it.fingerprint }, offered)))
        val requirement = ConflictRequirement(sealed.id, fingerprint, secure.carrier, sealed)
        SyncJournalCodec.encode(edge(secure.source, requirement))
        for (bad in listOf(
            edge(secure.source), edge(secure.release, requirement), edge(secure.source, ConflictRequirement(sealed.id, fingerprint, null, sealed)),
            edge(secure.source, ConflictRequirement(id(5), fingerprint, secure.carrier)),
            edge(secure.source, ConflictRequirement(sealed.id, fingerprint, secure.carrier, sealed, Offered(sealedCopy(secure, "nonce-2"), 1))),
            edge(secure.source, requirement, offered = Offered(secure.source, 1)),
        )) {
            assertEquals(EncodeFailure.Reason.INCONSISTENT_DEPENDENCY, reason(bad))
        }
        assertFailsWith<IllegalArgumentException> { ConflictRequirement(sealed.id, fingerprint) }
        assertFailsWith<IllegalArgumentException> { ConflictRequirement(sealed.id, fingerprint, secure.carrier, null, null, version("v")) }
        assertFailsWith<IllegalArgumentException> { SyncJournal(mapOf(id(2) to Entry(desired, null, 1))) }
    }

    @Test
    fun aSecondEncodingReusesTextsAndWritesTheSameBytes() {
        val first = SyncJournalCodec.EncodedEnvelopes()
        val bytes = SyncJournalCodec.encode(full, first)
        assertContentEquals(bytes, SyncJournalCodec.encode(full, SyncJournalCodec.EncodedEnvelopes(first.detached())))
        assertContentEquals(bytes, SyncJournalCodec.encode(full))
    }

    @Test
    fun nothingOfARecordShowsInTextForms() {
        val text = full.toString() + full.entries + full.conflictDependencies + full.conflictDependencies.values.map { it.requirements }
        for (secret in listOf("desired\"", "winning edit", "losing edit", "Shared snippet", "sealed.")) assertTrue(secret !in text, secret)
    }
}
