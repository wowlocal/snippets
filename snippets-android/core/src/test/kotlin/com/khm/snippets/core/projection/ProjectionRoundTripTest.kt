package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures.canonical
import com.khm.snippets.core.merge.MergeFixtures.id
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Generated libraries through the wire and back, on devices with and without the vault key. */
class ProjectionRoundTripTest {

    private val shared = TestVault.SHARED
    private val sealer = SyncKeyMaterial.sealer(ByteArray(SyncKeyMaterial.MATERIAL_BYTE_COUNT) { 0x5A })

    private val texts = listOf(
        "", "plain", "Пароль ☕", "👨‍👩‍👧‍👦 family", "é", "é", "line\nbreak\t\"quoted\" \\ /", "\u0000\u001f", "日本語 " + "x".repeat(700), " padded ",
    )
    private val tagPool = listOf("work", "Café", "ΣΊΣΥΦΟΣ", "two words", "👍", "x")

    /** A library as its files hold it, and the envelopes another device would have left in the sidecar. */
    private fun library(random: MergeRandom): Pair<LibrarySnapshot, Map<UUID, SyncEnvelope>> {
        fun time() = 807_004_800.0 + random.int(90_000_000) + random.int(1000) / 1000.0
        val snippets = ArrayList<Snippet>()
        val records = ArrayList<VaultRecord>()
        for (index in 0 until random.int(9)) {
            val id = UUID(random.next(), random.next())
            val tags = tagPool.filter { random.oneIn(3) }
            val created = time()
            if (random.bool()) {
                snippets.add(
                    Snippet(id, random.pick(texts), "kw$index", random.pick(texts), tags, random.bool(), random.oneIn(4), created, time() + 1 / 3.0),
                )
            } else {
                records.add(
                    shared.record(
                        id, random.pick(texts), random.pick(texts), if (random.bool()) "kw$index" else "", tags, random.bool(), random.oneIn(4),
                        updatedAt = time(), hlc = Hlc.of(1_785_312_000_000 + random.int(1_000_000), random.int(3), DEVICE_A),
                    ).copy(createdAt = created),
                )
            }
        }
        val library = LibrarySnapshot(snippets, shared.document(records)).reread()
        val stamped = LibraryProjection.currentEnvelopes(library.snippets, library.vault!!.records, DEVICE_A, emptyMap(), vaultKid = shared.kid)
        val known = stamped.values.filter { random.bool() }.associate {
            it.id to it.withExtension("future", JsonValue.obj("n" to JsonValue.of(random.int(9)), "real" to JsonValue.of(1.0), "null" to JsonValue.Null))
        }
        return library to known
    }

    private fun overTheWire(envelopes: Collection<SyncEnvelope>): List<SyncEnvelope> =
        envelopes.map { WireCodec.open(WireCodec.seal(it, sealer), sealer) }

    private fun apply(library: LibrarySnapshot, envelopes: List<SyncEnvelope>, key: VaultKey) =
        RemoteApplication.apply(
            RemoteApplication.prepare(envelopes, library, key).applicable, library, key,
            library.primaryStates().let { states -> envelopes.associate { it.id to (states[it.id] ?: PrimaryState.Absent) } },
        )

    @Test fun aLibraryArrivesIdenticalOnAnEmptyDeviceWithAndWithoutItsKey() {
        val random = MergeRandom(0x7077)
        repeat(300) { iteration ->
            val (library, known) = library(random)
            val sent = ProjectedLibrary.project(library, true, ProjectionSidecar(known), emptyMap(), DEVICE_A)
            val received = overTheWire(sent.envelopes.values)
            for (key in listOf(shared.open, VaultKey.Locked)) {
                val applied = apply(LibrarySnapshot(emptyList(), shared.document()), received, key)
                assertEquals(emptyList(), applied.deferredIds)
                val arrived = applied.library.reread()
                assertEquals(library.snippets.associateBy { it.id }, arrived.snippets.associateBy { it.id }, "iteration $iteration")
                val records = arrived.vault!!.records.associateBy { it.id }
                assertEquals(library.vault!!.records.associateBy { it.id }, records, "iteration $iteration")
                // The key arrives later: the same bytes open.
                for (original in library.vault.records) assertEquals(shared.reveal(original), shared.reveal(records.getValue(original.id)))

                // And it is offered again byte for byte, unknown members included, under any device id.
                val sidecar = ProjectionSidecar.EMPTY.afterApplying(applied.appliedEnvelopes)
                val again = ProjectedLibrary.project(arrived, true, sidecar, emptyMap(), DEVICE_B)
                assertEquals(sent.envelopes.mapValues { canonical(it.value) }, again.envelopes.mapValues { canonical(it.value) })
                assertEquals(sidecar, again.sidecar)
            }
        }
    }

    /** Prints its numbers; the bound only catches work that grows with the square of the library. */
    @Test fun aLibraryOfTwentyThousandRecordsIsProjectedAndFiledQuickly() {
        val count = 10_000
        val sealed = shared.seal(id(1), "body")
        val library = LibrarySnapshot(
            (0 until count).map { Snippet(id(it), "Snippet $it", "kw$it", "body $it", listOf("work"), createdAt = 8e8, updatedAt = 8e8 + it) },
            shared.document(
                (count until 2 * count).map {
                    VaultRecord(id(it), "Secure $it", "kw$it", createdAt = 8e8, updatedAt = 8e8 + it, hlc = Hlc.of(1_785_312_000_000, 0, DEVICE_A), contentHash = "h", sealed = sealed)
                },
            ),
        )
        val start = System.nanoTime()
        val first = ProjectedLibrary.project(library, true, null, emptyMap(), DEVICE_A)
        val second = ProjectedLibrary.project(library, true, first.sidecar, first.envelopes, DEVICE_A)
        val projected = System.nanoTime()
        for ((id, envelope) in first.envelopes) assertSame(envelope, second.envelopes[id], "an unchanged record is not built again")
        val envelopes = first.envelopes.values.toList()
        val empty = LibrarySnapshot(emptyList(), shared.document())
        val filed = apply(empty, envelopes, VaultKey.Locked).library
        assertEquals(2 * count, apply(filed, envelopes, VaultKey.Locked).library.liveIds.size)
        val applied = System.nanoTime()
        println("Projection of ${2 * count} records twice: ${(projected - start) / 1_000_000} ms, filed twice: ${(applied - projected) / 1_000_000} ms")
        assertTrue(applied - start < 30_000_000_000L, "pathologically slow")
    }

    @Test fun aDeviceWithoutAVaultKeepsNothingSecretAndCatchesUpOnceItJoins() {
        val random = MergeRandom(0x1077)
        repeat(100) {
            val (library, known) = library(random)
            val sent = overTheWire(ProjectedLibrary.project(library, true, ProjectionSidecar(known), emptyMap(), DEVICE_A).envelopes.values)
            val empty = LibrarySnapshot(emptyList(), null)
            val first = RemoteApplication.prepare(sent, empty, VaultKey.Locked)
            assertEquals(library.vault!!.records.map { it.id }.toSet(), first.deferredIds.toSet())
            val plainOnly = apply(empty, sent, VaultKey.Locked).library
            assertNull(plainOnly.vault)
            val joined = apply(plainOnly.copy(vault = shared.document()), sent, VaultKey.Locked).library
            assertEquals(library.liveIds, joined.liveIds)
            assertEquals(library.vault.records.toSet(), joined.vault!!.records.toSet())
        }
    }

    @Test fun losingVersionsAreCarriedByADeviceWithoutTheKeyAndFiledWhenItComes() {
        val conflict = SecureConflict()
        val holding = LibrarySnapshot(emptyList(), shared.document(listOf(conflict.sourceRecord))).reread()
        // Two locked devices pass the record on; the losing body is intact at the end.
        var envelope = ProjectedLibrary.project(holding, true, null, emptyMap(), DEVICE_A).envelopes.getValue(SecureConflict.SOURCE_ID)
        repeat(2) {
            val record = LibraryProjection.vaultRecord(overTheWire(listOf(envelope)).single())!!
            val next = LibrarySnapshot(emptyList(), shared.document(listOf(record))).reread()
            envelope = ProjectedLibrary.project(next, true, null, emptyMap(), DEVICE_B).envelopes.getValue(SecureConflict.SOURCE_ID)
        }
        assertEquals(listOf(conflict.variant), ConflictCopies.secureContentConflictVariants(envelope))
        val copy = SecureConflictMaterializer.prepareEvidenceRecords(listOf(envelope), shared.keyring, shared.kid).single()
        assertEquals("losing secret from device A", shared.reveal(copy))
    }

    // Two devices of this implementation

    private class MemoryBackend : TestBackend {
        private val records = LinkedHashMap<UUID, WireRecord>()
        private var generation = 0
        override fun fetch(): List<WireRecord> = records.values.toList()
        override fun push(records: List<WireRecord>): Set<UUID> = records.filter { record ->
            (this.records[record.id]?.recordVersion == record.recordVersion).also { accepted ->
                if (accepted) this.records[record.id] = record.copy(recordVersion = SyncRecordVersion("g${++generation}".toByteArray()))
            }
        }.mapTo(HashSet()) { it.id }
    }

    @Test fun twoDevicesConvergeWithoutLosingABody() {
        val empty = LibrarySnapshot(emptyList(), shared.document())
        fun settle(backend: TestBackend, vararg devices: KotlinDevice) {
            repeat(10) { if (devices.sumOf { it.sync(backend) } == 0) return }
            error("the devices never settle")
        }
        for (secureA in listOf(true, false)) for (secureB in listOf(true, false)) for (lockedB in listOf(false, true)) {
            val backend = MemoryBackend()
            val a = KotlinDevice(DEVICE_A, empty, shared, sealer)
            val b = KotlinDevice(DEVICE_B, empty, shared, sealer)
            a.addSecure(id(1), "name", "kw", "ancestor")
            settle(backend, a, b)
            if (!secureA) a.demote(id(1))
            if (!secureB) b.demote(id(1))
            a.setBody(id(1), "written on A")
            b.setBody(id(1), "written on B")
            b.unlocked = !lockedB
            settle(backend, a, b)
            b.unlocked = true
            settle(backend, a, b)
            fun bodies(device: KotlinDevice) = device.library.liveIds.map(device::body).toSet()
            assertEquals(setOf("written on A", "written on B"), bodies(a), "$secureA $secureB $lockedB")
            assertEquals(bodies(a), bodies(b))
            assertEquals(a.project().envelopes.mapValues { canonical(it.value) }, b.project().envelopes.mapValues { canonical(it.value) })
            assertTrue(a.project().envelopes.values.none(ConflictCopies::hasUnresolvedContentConflict))
        }
    }
}
