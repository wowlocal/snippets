package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFixtures.canonical
import com.khm.snippets.core.merge.MergeFixtures.hlc
import com.khm.snippets.core.merge.MergeFixtures.id
import com.khm.snippets.core.merge.MergeFixtures.plainEnvelope
import com.khm.snippets.core.state.FaultInjectingIo
import com.khm.snippets.core.state.SimulatedCrash
import com.khm.snippets.core.state.StateSandbox
import com.khm.snippets.core.state.anotherType
import com.khm.snippets.core.state.bytes
import com.khm.snippets.core.state.edited
import com.khm.snippets.core.state.entriesOf
import com.khm.snippets.core.state.parseJson
import com.khm.snippets.core.state.sandbox
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseCodec
import com.khm.snippets.core.sync.base.SyncBaseWrite
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.wire.SyncEnvelope
import org.junit.Test
import java.nio.file.Files
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The sidecar half of `SyncRestoredConflictCopyTests.swift`, and the strictness and crash behaviour of the file. */
class ProjectionSidecarTest {

    private val provenanceKey = ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY
    private val sourceId = UUID.fromString("40000000-0000-4000-8000-000000000001")

    /** The survivor and the copy every client makes of the losing edit. */
    private fun mintedConflict(losing: Long = 200, body: String = "phone edit"): Pair<SyncEnvelope, SyncEnvelope> {
        val merge = EnvelopeMerge.merge(
            plainEnvelope(sourceId, 100, DEVICE_B, "ancestor"),
            plainEnvelope(sourceId, losing, DEVICE_B, body),
            plainEnvelope(sourceId, 10_000, DEVICE_A, "mac edit"),
        )
        return merge.survivor!! to merge.conflictCopies.single()
    }

    private fun sidecar(vararg envelopes: SyncEnvelope) = ProjectionSidecar(known(*envelopes))

    @Test fun aCopyLeavingPrimaryLeavesOnlyItsIdentityBehind() {
        val (source, copy) = mintedConflict()
        val other = plainEnvelope(id(9), 400, DEVICE_A, "ordinary")
        val next = sidecar(source, copy, other).replacedBy(known(source))

        assertSame(source, next.envelopes[source.id])
        assertNull(next.envelopes[other.id], "an ordinary deleted record leaves nothing behind")
        val identity = next.envelopes.getValue(copy.id)
        assertTrue(identity.deleted && !identity.secure)
        assertNull(identity.fields)
        assertEquals(mapOf(provenanceKey to copy.x.getValue(provenanceKey)), identity.x)
        assertEquals(copy.hlc, identity.hlc)
        assertEquals(copy.origin, identity.origin)
        assertTrue(ConflictCopies.hasValidConflictCopyIdentity(identity))
    }

    @Test fun aRetainedIdentityLastsUntilTheCopyReturns() {
        val (source, copy) = mintedConflict()
        val retired = sidecar(source, copy).replacedBy(known(source))
        val later = retired.replacedBy(known(source))
        assertEquals(retired, later)
        val returned = later.replacedBy(known(source, copy))
        assertEquals(copy, returned.envelopes[copy.id])
        assertEquals(2, returned.envelopes.size)
    }

    @Test fun onlyAVerifiedPlainIdentityIsRetained() {
        val (_, copy) = mintedConflict()
        val forged = plainEnvelope(id(9), 500, DEVICE_A, "ordinary", x = mapOf(provenanceKey to copy.x.getValue(provenanceKey)))
        val widened = sidecar(copy).replacedBy(emptyMap()).envelopes.getValue(copy.id).withExtension("future", JsonValue.of(true))
        for (previous in listOf(forged, widened)) {
            assertEquals(ProjectionSidecar.EMPTY, sidecar(previous).replacedBy(emptyMap()))
        }
    }

    /** A demotion leaves the secure envelope here, and the user may delete the copy before the next projection. */
    @Test fun aSecureCopyLeavesTheSameIdentity() {
        val (_, copy) = mintedConflict()
        assertEquals(sidecar(copy).replacedBy(emptyMap()), sidecar(copy.copy(secure = true)).replacedBy(emptyMap()))
    }

    @Test fun retainedIdentitiesAreBoundedNewestFirst() {
        val limit = ProjectionSidecar.MAXIMUM_RETAINED_COPY_IDENTITIES
        val copies = (0 until limit + 3).map { mintedConflict(losing = 200L + it, body = "phone edit $it").second }
        val next = sidecar(*copies.toTypedArray()).replacedBy(emptyMap())
        assertEquals(copies.drop(3).map { it.id }.toSet(), next.envelopes.keys)
    }

    @Test fun aCopyRestoredOverItsTombstoneIsProjectedWithItsProvenance() {
        val (source, copy) = mintedConflict()
        val retained = sidecar(source, copy).replacedBy(known(source))
        val tombstone = copy.tombstoned(hlc(9_000, 0, DEVICE_A), DEVICE_A).withExtension(
            SyncEnvelope.USER_INITIATED_DELETION_EXTENSION_KEY, JsonValue.array(JsonValue.of(copy.envelopeHash())),
        )
        val restored = LibraryProjection.currentEnvelopes(
            listOf(source.plainSnippet!!, copy.plainSnippet!!), emptyList(), DEVICE_A, retained.envelopes, known(source, tombstone),
        ).getValue(copy.id)
        assertFalse(restored.deleted)
        assertEquals(copy.fields, restored.fields)
        assertEquals(copy.x, restored.x, "provenance returns, the proof of the deletion does not")
        assertTrue(restored.hlc > tombstone.hlc)
        assertEquals(DEVICE_A, restored.origin)
    }

    @Test fun anApplyReplacesWhatItInstalledAndForgetsWhatItDeleted() {
        val (source, copy) = mintedConflict()
        val other = plainEnvelope(id(9), 400, DEVICE_A, "ordinary")
        val changed = plainEnvelope(id(9), 500, DEVICE_B, "changed")
        val next = sidecar(source, copy, other).afterApplying(
            listOf(changed, copy.tombstoned(hlc(9_000), DEVICE_B), source.tombstoned(hlc(9_000), DEVICE_B)),
        )
        assertEquals(changed, next.envelopes[id(9)])
        assertNull(next.envelopes[source.id])
        assertTrue(next.envelopes.getValue(copy.id).deleted)
    }

    @Test fun forgettingTheVaultDropsItsRecordsAndTheLosingVersionsItSealed() {
        val conflict = SecureConflict()
        val future = "contentConflict.v2." + "a".repeat(64)
        val plainCarrier = plainEnvelope(
            id(5), 10, DEVICE_A, "body",
            x = mapOf(conflict.variant.extensionKey to conflict.variantValue, future to JsonValue.of(1), "kept" to JsonValue.of(2)),
        )
        val demoted = plainEnvelope(id(6), 10, DEVICE_A, "body")
        val before = sidecar(conflict.survivor, plainCarrier, demoted)
        assertTrue(before.holdsSecureHistory && before.holdsUnresolvedConflicts)
        val after = before.forgettingVault(setOf(id(6)))
        assertEquals(setOf(id(5)), after.envelopes.keys)
        assertEquals(setOf(future, "kept"), after.envelopes.getValue(id(5)).x.keys)
        assertFalse(after.holdsSecureHistory)
        assertTrue(after.holdsUnresolvedConflicts, "a newer format is not this build's to drop")
    }

    // The file

    private fun StateSandbox.file(io: FaultInjectingIo = FaultInjectingIo()) = ProjectionSidecarFile(locations, io)

    private fun loaded(load: ProjectionSidecarLoad): ProjectionSidecar = assertIs<ProjectionSidecarLoad.Loaded>(load).sidecar

    @Test fun whatIsWrittenIsReadBackByteForByte() = sandbox("sidecar-round-trip") { s ->
        val (source, copy) = mintedConflict()
        val written = sidecar(source, copy, SecureConflict().survivor).replacedBy(known(source, SecureConflict().survivor))
        assertSame(ProjectionSidecarLoad.Missing, s.file().load())
        assertIs<SyncBaseWrite.Written>(s.file().write(written, 1_000))
        val read = loaded(s.file().load())
        assertEquals(written, read)
        for ((id, envelope) in written.envelopes) assertEquals(canonical(envelope), canonical(read.envelopes.getValue(id)))
    }

    @Test fun anythingButASidecarIsRefusedAndLeftAlone() = sandbox("sidecar-strict") { s ->
        val good = SyncBaseCodec.encode(sidecar(mintedConflict().first).base)
        val document = parseJson(good)
        val path = s.locations.syncLibraryMetadataFile.toPath()
        fun load(bytes: ByteArray): ProjectionSidecarLoad {
            Files.write(path, bytes)
            val load = s.file().load()
            assertContentEquals(bytes, Files.readAllBytes(path))
            return load
        }
        loaded(load(good))
        for (key in document.objectOrNull!!.keys) {
            assertIs<ProjectionSidecarLoad.Unreadable>(load(document.edited(emptyList()) { it.remove(key) }.bytes()), "without $key")
            val retyped = load(document.edited(emptyList()) { it[key] = anotherType(it.getValue(key)) }.bytes())
            assertIs<ProjectionSidecarLoad.Unreadable>(retyped, "$key retyped")
        }
        assertIs<ProjectionSidecarLoad.Unreadable>(load(document.edited(emptyList()) { it["extra"] = JsonValue.of(1) }.bytes()))
        val envelopes = document.objectOrNull!!.getValue("envelopes").objectOrNull!!
        val (key, value) = envelopes.entries.single()
        assertIs<ProjectionSidecarLoad.Unreadable>(load(document.edited(listOf("envelopes")) { it[key] = JsonValue.of("AAAA") }.bytes()))
        val misfiled = document.edited(listOf("envelopes")) { it.remove(key); it[id(1).toString()] = value }
        assertIs<ProjectionSidecarLoad.Unreadable>(load(misfiled.bytes()))
        for (length in good.indices step 97) assertIs<ProjectionSidecarLoad.Unreadable>(load(good.copyOf(length)), "cut at $length")

        val newer = document.edited(emptyList()) { it["schemaVersion"] = JsonValue.of(8) }
        assertEquals(ProjectionSidecarLoad.Unsupported(8), load(newer.bytes()))

        // A provider's base is the same format and not a sidecar.
        for (base in listOf(SyncBase(journalEstablished = true), SyncBase(cursor = SyncCursor("1")))) {
            assertIs<ProjectionSidecarLoad.Unreadable>(load(SyncBaseCodec.encode(base)))
        }
    }

    @Test fun aCrashOrFailureAroundTheWriteLeavesTheOldOrTheNewSidecar() = sandbox("sidecar-crash") { s ->
        val old = sidecar(mintedConflict().first)
        val new = old.recording(listOf(plainEnvelope(id(9), 1, DEVICE_A, "body")))
        for (after in listOf(false, true)) {
            s.file().write(old, 1_000)
            val io = FaultInjectingIo().apply { if (after) crashAfter = 1 else crashBefore = 1 }
            assertFailsWith<SimulatedCrash> { s.file(io).write(new, 1_000) }
            assertFalse(s.locations.guard.isHeld)
            assertEquals(if (after) new else old, loaded(s.file().load()))
            assertEquals(emptyList(), entriesOf(s.tmp))
        }
        s.file().write(old, 1_000)
        assertIs<SyncBaseWrite.Failed>(s.file(FaultInjectingIo().apply { fail = { _, _ -> true } }).write(new, 1_000))
        assertEquals(old, loaded(s.file().load()))
    }

    @Test fun aProjectionNeverWritesOverANewerHandoff() = sandbox("sidecar-race") { s ->
        val file = s.file()
        val first = sidecar(mintedConflict().first)
        val handoff = first.recording(listOf(SecureConflict().survivor))
        val missing = file.read()
        assertIs<SyncBaseWrite.Written>(file.replaceIfUnchanged(missing, first, 1_000))
        assertNull(file.replaceIfUnchanged(missing, ProjectionSidecar.EMPTY, 1_000), "the file appeared")
        val seen = file.read()
        file.write(handoff, 1_000)
        assertNull(file.replaceIfUnchanged(seen, first, 1_000))
        assertEquals(handoff, loaded(file.load()))
        val unreadable = FileRead.Unreadable(java.io.IOException("x"))
        assertNull(file.replaceIfUnchanged(unreadable, first, 1_000))

        val held = s.locations.guard.acquire(1_000)!!
        try {
            assertSame(SyncBaseWrite.Busy, file.replaceIfUnchanged(file.read(), first, 10))
            assertIs<SyncBaseWrite.Written>(file.writeWhileHolding(held, first))
        } finally {
            held.close()
        }
    }
}
