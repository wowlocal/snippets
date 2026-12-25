package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.clock.HlcGenerator
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import java.util.UUID
import kotlin.test.assertEquals

/** Where devices meet: records with a generation each, replaced only by whoever knows it. */
internal interface TestBackend {
    fun fetch(): List<WireRecord>

    /** The ids that were accepted. */
    fun push(records: List<WireRecord>): Set<UUID>
}

/**
 * One Android device over values: the files as they would be read back, and a round that
 * calls this package the way the engine and the bridge will. It stands in for the journal
 * only as far as these tests need: a losing version leaves its source once the copy is
 * confirmed, and a deletion says that the user meant it.
 */
internal class KotlinDevice(
    val deviceId: String,
    library: LibrarySnapshot,
    private val vault: TestVault,
    private val sealer: BlobSealer,
) {
    var library: LibrarySnapshot = library.reread()
        private set
    var sidecar: ProjectionSidecar? = null
        private set
    private val agreed = HashMap<UUID, SyncEnvelope>()
    private val versions = HashMap<UUID, SyncRecordVersion?>()
    private val clock = HlcGenerator(deviceId)

    var unlocked = true
    private val key: VaultKey get() = if (unlocked) vault.open else VaultKey.Locked

    /** Ids of the last round that wait for the key or the vault. */
    var waiting: Set<UUID> = emptySet()
        private set

    /** What the last round pushed: for the message of a test in which two devices never settle. */
    var lastPushed: List<SyncEnvelope> = emptyList()
        private set

    private fun write(next: LibrarySnapshot) {
        library = next.reread()
    }

    fun project(): ProjectedLibrary {
        val projected = ProjectedLibrary.project(library, library.vault != null, sidecar, agreed, deviceId)
        sidecar = projected.sidecar
        return projected
    }

    fun isSecure(id: UUID): Boolean = library.vault?.record(id) != null

    fun body(id: UUID): String =
        library.vault?.record(id)?.let(vault::reveal) ?: library.snippets.single { it.id == id }.content

    // What a user does

    fun add(id: UUID, name: String, keyword: String, body: String) {
        val now = AppleTime.now()
        write(library.copy(snippets = listOf(Snippet(id, name, keyword, body, createdAt = now, updatedAt = now)) + library.snippets))
    }

    fun addSecure(id: UUID, name: String, keyword: String, body: String) {
        val now = AppleTime.now()
        val record = vault.record(id, body, name, keyword, updatedAt = now, hlc = clock.send()).copy(createdAt = now)
        writeRecords(library.vault!!.records + record)
    }

    private fun writeRecords(records: List<VaultRecord>, snippets: List<Snippet> = library.snippets) =
        write(LibrarySnapshot(snippets, library.vault!!.copy(records = records)))

    private fun edit(id: UUID, plain: Snippet.() -> Snippet, secure: VaultRecord.() -> VaultRecord) {
        val now = AppleTime.now()
        if (isSecure(id)) {
            writeRecords(library.vault!!.records.map { if (it.id == id) it.secure().copy(updatedAt = now, hlc = clock.send()) else it })
        } else {
            write(library.copy(snippets = library.snippets.map { if (it.id == id) it.plain().copy(updatedAt = now) else it }))
        }
    }

    fun setBody(id: UUID, body: String) =
        edit(id, { copy(content = body) }, { copy(sealed = vault.seal(id, body), contentHash = vault.hash(body)) })

    fun setName(id: UUID, name: String) = edit(id, { copy(name = name) }, { copy(name = name) })

    fun toggle(id: UUID) =
        edit(id, { copy(isEnabled = !isEnabled, isPinned = !isPinned) }, { copy(isEnabled = !isEnabled, isPinned = !isPinned) })

    fun delete(id: UUID) = write(
        LibrarySnapshot(
            library.snippets.filter { it.id != id },
            library.vault?.let { vault -> vault.copy(records = vault.records.filter { it.id != id }) },
        ),
    )

    private fun move(id: UUID): SyncEnvelope = SecureMoves.source(
        id, library.snippets, library.vault!!.records, vault.kid, deviceId, sidecar?.envelopes.orEmpty(), agreed,
    )

    fun promote(id: UUID) {
        val snippet = library.snippets.single { it.id == id }
        val now = AppleTime.now()
        val source = move(id)
        val promotion = SecureMoves.promotion(
            source,
            VaultRecord(
                id, snippet.name, snippet.normalizedKeyword, snippet.tags, snippet.isEnabled, snippet.isPinned,
                snippet.createdAt, now, clock.stamp(now, source.hlc), vault.hash(snippet.content), vault.seal(id, snippet.content),
            ),
            vault.kid, deviceId,
        )
        sidecar = (sidecar ?: ProjectionSidecar.EMPTY).recording(listOf(promotion.envelope))
        writeRecords(library.vault!!.records + promotion.record, library.snippets.filter { it.id != id })
    }

    fun demote(id: UUID) {
        val record = library.vault!!.record(id)!!
        sidecar = (sidecar ?: ProjectionSidecar.EMPTY).recording(listOf(move(id)))
        val snippet = record.shell.copy(content = vault.reveal(record), updatedAt = AppleTime.now())
        writeRecords(library.vault!!.records.filter { it.id != id }, listOf(snippet) + library.snippets)
    }

    // One round

    /** Fetches, merges, applies and pushes. Returns how many records it pushed. */
    fun sync(backend: TestBackend): Int {
        val before = project()
        val fetched = backend.fetch().associateBy { it.id }
        val changed = fetched.values.map { WireCodec.open(it, sealer) }.filter { it.envelopeHash() != agreed[it.id]?.envelopeHash() }
        val merged = LinkedHashMap<UUID, SyncEnvelope>()
        val copies = ArrayList<SyncEnvelope>()
        for (remote in changed) {
            val base = agreed[remote.id]
            val local = before.envelopes[remote.id] ?: base?.takeIf { !it.deleted }?.let(::deletion)
            val outcome = EnvelopeMerge.merge(base, local, remote)
            outcome.survivor?.let { merged[it.id] = it }
            copies.addAll(outcome.conflictCopies)
        }
        for (copy in copies) if (copy.id !in merged && copy.id !in before.envelopes) merged[copy.id] = copy

        val prepared = RemoteApplication.prepare(merged.values.toList(), library, key)
        assertEquals(emptyList(), prepared.incompatibleVaultIds)
        val expected = prepared.applicable.flatMap { envelope ->
            listOf(envelope.id) + ConflictCopies.secureContentConflictVariants(envelope).map { it.copyId }
        }.associateWith(before::primaryState)
        val evidence = RemoteApplication.prepareEvidence(prepared.applicable, library, key)
        val applied = RemoteApplication.apply(prepared.applicable, library, key, expected, preparedEvidence = evidence)
        assertEquals(emptyList(), applied.retryIds)
        write(applied.library)
        sidecar = before.sidecar.afterApplying(applied.appliedEnvelopes)
        waiting = (prepared.deferredIds + applied.deferredIds).toSet()
        for (remote in changed) if (remote.id !in waiting) agreed[remote.id] = remote
        // Also for a record that came back unchanged: the Swift engine submits a source again
        // to release it after its copy, and only the generation is new.
        for (record in fetched.values) if (record.id !in waiting) versions[record.id] = record.recordVersion
        return push(backend)
    }

    private fun deletion(live: SyncEnvelope): SyncEnvelope {
        val marker = JsonValue.array(JsonValue.of(live.envelopeHash()))
        return live.tombstoned(clock.stamp(AppleTime.now(), live.hlc), deviceId)
            .withExtension(SyncEnvelope.USER_INITIATED_DELETION_EXTENSION_KEY, marker)
    }

    private fun push(backend: TestBackend): Int {
        val current = project().envelopes
        val resolutions = current.values.mapNotNull { envelope ->
            val confirmed = ConflictCopies.secureContentConflictVariants(envelope).filter { it.copyId in agreed }
            if (confirmed.isEmpty()) return@mapNotNull null
            RemoteApplication.CarrierResolution(envelope.id, confirmed.associate { it.extensionKey to envelope.x.getValue(it.extensionKey) })
        }
        if (resolutions.isNotEmpty()) {
            val resolved = RemoteApplication.resolveCarriers(resolutions, library, sidecar!!, deviceId)
            write(resolved.library)
            sidecar = resolved.sidecar
        }
        val pending = project().envelopes.values.filter { envelope ->
            envelope.id !in waiting && envelope.envelopeHash() != agreed[envelope.id]?.envelopeHash() &&
                // The copy goes first.
                !ConflictCopies.hasUnresolvedContentConflict(envelope)
        } + agreed.values.filter {
            !it.deleted && it.id !in waiting && it.id !in current && !ConflictCopies.hasUnresolvedContentConflict(it)
        }.map(::deletion)
        lastPushed = pending
        if (pending.isEmpty()) return 0
        val accepted = backend.push(pending.map { WireCodec.seal(it, sealer).copy(recordVersion = versions[it.id]) })
        val stored = backend.fetch().associateBy { it.id }
        for (envelope in pending) {
            if (envelope.id !in accepted) continue
            agreed[envelope.id] = envelope
            versions[envelope.id] = stored.getValue(envelope.id).recordVersion
        }
        return pending.size
    }
}
