package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.clock.HlcGenerator
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.LibrarySnapshot
import com.khm.snippets.core.projection.ProjectedLibrary
import com.khm.snippets.core.projection.ProjectionSidecar
import com.khm.snippets.core.projection.RemoteApplication
import com.khm.snippets.core.projection.SecureMoves
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.projection.VaultKey
import com.khm.snippets.core.projection.reread
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * A device's library as the app will have it: `snippets.json` and `vault.json`, the
 * projection sidecar beside them, a vault session that may be locked, and the user's edits.
 * It does what the bridge has to do around `core.projection`, over values that went through
 * the bytes of their files.
 *
 * Every write is a step of the [disk]. The two files change in one transaction; the sidecar
 * is a write of its own after it, as in the app, so a process can die between the two.
 */
internal class FileLibrary(
    private val disk: TestDisk,
    val deviceId: String,
    vault: TestVault?,
    private val now: () -> Double = AppleTime::now,
    /** What base and journal say, for a move into or out of the vault. */
    private val agreed: () -> Map<UUID, SyncEnvelope> = { emptyMap() },
) : UserLibrary {

    override var vault: TestVault? = vault
        private set

    override suspend fun join(vault: TestVault) {
        check(files.vault == null)
        this.vault = vault
        files = files.copy(vault = vault.document()).reread()
    }

    override var files: LibrarySnapshot = LibrarySnapshot(emptyList(), vault?.document()).reread()
        private set
    override var sidecar: ProjectionSidecar? = null
        private set

    /** What another build of the app left. */
    fun open(files: LibrarySnapshot, sidecar: ProjectionSidecar) {
        this.files = files
        this.sidecar = sidecar
    }

    override var isUnlocked = true
    private val key: VaultKey get() = vault?.open?.takeIf { isUnlocked } ?: VaultKey.Locked
    private val clock = HlcGenerator(deviceId) { AppleTime.hlcMillis(now()) }

    override var beforeApply: suspend () -> Unit = {}

    override var onApplied: (List<SyncEnvelope>) -> Unit = {}

    override val supportsSecureConflictMaterialization: Boolean get() = vault != null

    override suspend fun snapshot(agreedBase: SyncBase): SyncLibrarySnapshot {
        val projected = project(agreedBase.envelopes)
        // Best effort in the app as well: losing it costs a clock.
        if (projected.sidecar != sidecar) disk.step("library:sidecar") { sidecar = projected.sidecar }
        return SyncLibrarySnapshot(
            projected.envelopes, projected.installedConflictPrerequisiteHashes,
            projected.sidecar.envelopes.filterValues { it.deleted }.keys, projected.lastSeen, vaultKeyId = files.vault?.kid,
            primaryStates = projected::primaryState,
        )
    }

    fun project(agreed: Map<UUID, SyncEnvelope>): ProjectedLibrary =
        ProjectedLibrary.project(files, files.vault != null, sidecar, agreed, deviceId)

    override suspend fun prepareRemote(envelopes: List<SyncEnvelope>): RemoteClassification =
        RemoteApplication.prepare(envelopes, files, key).let { RemoteClassification(it.applicable, it.deferredIds, it.incompatibleVaultIds) }

    override suspend fun prepareConflictCopyEvidence(envelopes: List<SyncEnvelope>): List<SyncEnvelope> =
        RemoteApplication.prepareEvidence(envelopes, files, key)

    override suspend fun applyRemote(batch: RemoteBatch): ApplyOutcome {
        beforeApply()
        return write(
            RemoteApplication.apply(
                batch.envelopes, files, key, batch.expectedPrimary, batch.heldConflictCopyIntents, batch.preparedConflictCopyEvidence,
            ),
        )
    }

    override suspend fun materializeConflictPrerequisites(recovery: SyncJournal.ConflictPrerequisiteRecovery): ApplyOutcome {
        val reading = files
        return write(
            RemoteApplication.materializePrerequisites(
                recovery.sources, reading, key,
                recovery.expectedAbsentIds.associateWith { com.khm.snippets.core.projection.PrimaryState.Absent },
                recovery.heldIntents, recovery.evidence,
            ),
        )
    }

    private fun write(applied: RemoteApplication.Applied): ApplyOutcome {
        if (applied.library !== files) {
            disk.step("library:apply") {
                files = applied.library.reread()
                onApplied(applied.appliedEnvelopes + applied.conflictCopyEvidence)
            }
        }
        if (applied.appliedEnvelopes.isNotEmpty()) {
            val next = (sidecar ?: ProjectionSidecar.EMPTY).afterApplying(applied.appliedEnvelopes)
            disk.step("library:sidecar") { sidecar = next }
        }
        return ApplyOutcome(applied.changedIds.union(applied.installedIds).toList(), applied.deferredIds, applied.incompatibleVaultIds, applied.retryIds)
    }

    override suspend fun resolveConflictCarriers(resolutions: List<SyncJournal.ConflictCarrierResolution>): ApplyOutcome {
        val resolved = RemoteApplication.resolveCarriers(
            resolutions.map { RemoteApplication.CarrierResolution(it.sourceId, it.expected) }, files, sidecar ?: ProjectionSidecar.EMPTY,
            deviceId,
        )
        if (resolved.library !== files) disk.step("library:resolve") { files = resolved.library.reread() }
        disk.step("library:sidecar") { sidecar = resolved.sidecar }
        return ApplyOutcome(changedIds = resolved.resolved.map { it.id })
    }

    override suspend fun retainConflictPrerequisiteInstallReceipts(ids: Set<UUID>) {
        val current = files.vault ?: return
        val pruned = current.retainingLocalConflictInstallReceipts(ids)
        if (pruned != current) disk.step("library:receipts") { files = files.copy(vault = pruned).reread() }
    }

    // What the user does. Not steps: the user does nothing while the process is dead.

    override val ordinary: List<Snippet> get() = files.snippets
    override val liveIds: Set<UUID> get() = files.liveIds

    override fun isSecure(id: UUID): Boolean = files.vault?.record(id) != null

    override fun body(id: UUID): String = files.vault?.record(id)?.let(vault!!::reveal) ?: files.snippets.single { it.id == id }.content

    override fun snippet(id: UUID): Snippet = files.vault?.record(id)?.shell ?: files.snippets.single { it.id == id }

    override fun projected(agreed: Map<UUID, SyncEnvelope>): Map<UUID, SyncEnvelope> = project(agreed).envelopes

    override suspend fun add(id: UUID, body: String, name: String, keyword: String, tags: List<String>, secure: Boolean) {
        val time = now()
        if (secure) {
            val record = VaultRecord(
                id, name, keyword, tags, isEnabled = true, isPinned = false, createdAt = time, updatedAt = time, hlc = clock.send(),
                contentHash = vault!!.hash(body), sealed = vault!!.seal(id, body),
            )
            change(records = files.vault!!.records + record)
        } else {
            change(snippets = listOf(Snippet(id, name, keyword, body, tags = tags, createdAt = time, updatedAt = time)) + files.snippets)
        }
    }

    override suspend fun edit(id: UUID, body: String?, name: String?, tags: List<String>?, isPinned: Boolean?) {
        val time = now()
        val record = files.vault?.record(id)
        if (record == null) {
            change(
                snippets = files.snippets.map {
                    if (it.id != id) return@map it
                    it.copy(
                        name = name ?: it.name, content = body ?: it.content, tags = tags ?: it.tags, isPinned = isPinned ?: it.isPinned,
                        updatedAt = time,
                    )
                },
            )
        } else {
            val sealed = if (body == null) record else record.copy(sealed = vault!!.seal(id, body), contentHash = vault!!.hash(body))
            val edited = sealed.copy(
                name = name ?: record.name, tags = tags ?: record.tags, isPinned = isPinned ?: record.isPinned, updatedAt = time,
                hlc = clock.stamp(time, record.hlc),
            )
            change(records = files.vault!!.records.map { if (it.id == id) edited else it })
        }
    }

    /** What an Undo needs to put the record back. */
    class Deleted(val snippet: Snippet?, val record: VaultRecord?)

    override suspend fun delete(id: UUID): Deleted {
        val deleted = Deleted(files.snippets.firstOrNull { it.id == id }, files.vault?.record(id))
        change(files.snippets.filter { it.id != id }, files.vault?.records.orEmpty().filter { it.id != id })
        return deleted
    }

    override suspend fun restore(deleted: Any): Boolean {
        deleted as Deleted
        change(files.snippets + listOfNotNull(deleted.snippet), files.vault?.records.orEmpty() + listOfNotNull(deleted.record))
        return true
    }

    private fun move(id: UUID): SyncEnvelope = SecureMoves.source(
        id, files.snippets, files.vault!!.records, vault!!.kid, deviceId, sidecar?.envelopes.orEmpty(), agreed(),
    )

    override suspend fun promote(id: UUID) {
        val snippet = files.snippets.single { it.id == id }
        val time = now()
        val source = move(id)
        val promotion = SecureMoves.promotion(
            source,
            VaultRecord(
                id, snippet.name, snippet.normalizedKeyword, snippet.tags, snippet.isEnabled, snippet.isPinned, snippet.createdAt, time,
                clock.stamp(time, source.hlc), vault!!.hash(snippet.content), vault!!.seal(id, snippet.content),
            ),
            vault!!.kid, deviceId,
        )
        sidecar = (sidecar ?: ProjectionSidecar.EMPTY).recording(listOf(promotion.envelope))
        change(files.snippets.filter { it.id != id }, files.vault!!.records + promotion.record)
    }

    override suspend fun demote(id: UUID) {
        val record = files.vault!!.record(id)!!
        sidecar = (sidecar ?: ProjectionSidecar.EMPTY).recording(listOf(move(id)))
        change(
            listOf(record.shell.copy(content = vault!!.reveal(record), updatedAt = now())) + files.snippets,
            files.vault!!.records.filter { it.id != id },
        )
    }

    override suspend fun replaceSnippets(snippets: List<Snippet>) = change(snippets = snippets)

    private fun change(snippets: List<Snippet> = files.snippets, records: List<VaultRecord> = files.vault?.records.orEmpty()) {
        files = LibrarySnapshot(snippets, files.vault?.copy(records = records)).reread()
    }
}
