package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.NonceSource
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.LibrarySyncFailure.Problem
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * Merged remote state into the two library files (the decisions of
 * `SnippetLibraryBridge.prepareRemote`, `applyRemote`, `prepareConflictCopyEvidence`,
 * `resolveConflictCarriers` and `materializeConflictPrerequisites`).
 *
 * Every function is pure. The caller reads a [LibrarySnapshot] and writes the returned
 * one inside a single library transaction, so a record that moves between the files, and
 * a losing version and its survivor, change together or not at all.
 *
 * ## A record that cannot be filed waits; it does not stop the others
 *
 * - **deferred**: a secure record and no vault here, or a body that has to be
 *   authenticated and the vault is locked, or a conflict format this build does not know.
 *   It can still be applied later, so the engine keeps its cursor.
 * - **incompatible**: sealed by a vault with another `kid`. Waiting cannot heal that; the
 *   engine applies the rest and then halts.
 *
 * A secure record of this vault needs no key at all: its ciphertext is stored as it came
 * and opens once the key is here.
 */
object RemoteApplication {

    private const val VAULT_KEY_ID = SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY
    private const val PROVENANCE = ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY

    /** A partition of a batch by what this device can file (`RemoteClassification`). */
    class Classification(
        /** In the order they came. */
        val applicable: List<SyncEnvelope>,
        /** In the order of [ConflictCopies.idOrder], as is [incompatibleVaultIds]. */
        val deferredIds: List<UUID>,
        val incompatibleVaultIds: List<UUID>,
    )

    /** What [apply] and [materializePrerequisites] decided (`ApplyOutcome`, and what the bridge writes). */
    class Applied internal constructor(
        /** The files to write. The snapshot that went in when nothing changes. */
        val library: LibrarySnapshot,
        /**
         * An ordinary record that has to reach `snippets.json` before `vault.json` changes:
         * pass it as the transaction's `Demoting` marker. Its secure form was never in the
         * vault, so the transaction cannot see the move, and a crash between the files
         * would leave a receipt without the record, which reads as a deletion.
         */
        val writeLibraryFirstFor: UUID? = null,
        /** Records that changed on this device. */
        val changedIds: List<UUID> = emptyList(),
        /** Conflict copies that [apply] put into the vault. This device made them, so they still have to be sent. (Swift does not tell.) */
        val installedIds: List<UUID> = emptyList(),
        deferredIds: Collection<UUID> = emptyList(),
        incompatibleVaultIds: Collection<UUID> = emptyList(),
        /**
         * Not empty when the library no longer holds what the merge was made from. Nothing
         * was applied; the engine merges again.
         */
        val retryIds: List<UUID> = emptyList(),
        /** The prepared conflict copies that are now durable with [library]. Evidence for the journal, not confirmation. */
        val conflictCopyEvidence: List<SyncEnvelope> = emptyList(),
        /** For [ProjectionSidecar.afterApplying], after [library] is written. */
        val appliedEnvelopes: List<SyncEnvelope> = emptyList(),
    ) {
        val deferredIds: List<UUID> = sorted(deferredIds)
        val incompatibleVaultIds: List<UUID> = sorted(incompatibleVaultIds)

        override fun toString(): String =
            "Applied(changed=${changedIds.size}, deferred=${deferredIds.size}, incompatible=${incompatibleVaultIds.size}, retry=${retryIds.size})"
    }

    // Before the merge result is applied

    /**
     * Partitions [envelopes] by vault alone (`classifyRemote`). [prepare] is the complete
     * check; this is the part that needs neither a key nor a well-formed batch.
     *
     * | envelope | result |
     * |---|---|
     * | carries a losing version of another vault | incompatible; deferred without a vault here |
     * | ordinary, live or deleted | applicable |
     * | live secure, same `kid` or unstamped | applicable; deferred without a vault here |
     * | live secure, another `kid` | incompatible |
     * | secure tombstone, id unknown here | applicable, unless of another `kid` |
     * | secure tombstone, id in the library | applicable only for the same `kid`; unstamped is incompatible |
     */
    fun classify(envelopes: List<SyncEnvelope>, library: LibrarySnapshot): Classification {
        val localKid = library.vault?.kid
        val liveIds = library.liveIds
        val applicable = ArrayList<SyncEnvelope>()
        val deferred = ArrayList<UUID>()
        val incompatible = ArrayList<UUID>()
        for (envelope in envelopes) {
            val variantKids = try {
                ConflictCopies.secureContentConflictVariants(envelope).map { it.vaultKeyId }
            } catch (_: MergeFailure) {
                emptyList()
            } catch (_: CanonicalJson.Failure) {
                emptyList()
            }
            if (variantKids.isNotEmpty()) {
                if (localKid == null) {
                    deferred.add(envelope.id)
                    continue
                }
                if (variantKids.any { !LibraryProjection.sameText(it, localKid) }) {
                    incompatible.add(envelope.id)
                    continue
                }
            }
            when (scope(envelope, occupied = envelope.id in liveIds, localKid)) {
                Scope.APPLICABLE -> applicable.add(envelope)
                Scope.DEFERRED -> deferred.add(envelope.id)
                Scope.INCOMPATIBLE -> incompatible.add(envelope.id)
            }
        }
        return Classification(applicable, sorted(deferred), sorted(incompatible))
    }

    private enum class Scope { APPLICABLE, DEFERRED, INCOMPATIBLE }

    /** A deletion may touch an occupied id only when both sides name the same vault. */
    private fun scope(envelope: SyncEnvelope, occupied: Boolean, localKid: String?): Scope {
        if (!envelope.secure) return Scope.APPLICABLE
        val arrivingKid = LibraryProjection.textMember(envelope, VAULT_KEY_ID)
        return when {
            envelope.deleted && occupied && arrivingKid == null -> Scope.INCOMPATIBLE
            localKid == null -> if (envelope.deleted && !occupied) Scope.APPLICABLE else Scope.DEFERRED
            arrivingKid != null && !LibraryProjection.sameText(arrivingKid, localKid) -> Scope.INCOMPATIBLE
            else -> Scope.APPLICABLE
        }
    }

    /**
     * Validates and partitions a merged batch before the deletion guard counts it
     * (`prepareRemote`). Beyond [classify], these need the open vault and wait without it:
     *
     * - a record that carries losing versions, and any copy of one that came with it, in
     *   whatever form: they are one unit;
     * - a secure conflict copy or an unstamped secure record, unless it says exactly what
     *   the vault already holds.
     *
     * A record with conflict data of a newer format always waits.
     *
     * @throws LibrarySyncFailure when conflict data is malformed, an id repeats, or
     *   something unrelated arrived on the reserved id of a copy. That is checked for the
     *   whole batch first, whatever this device could file of it.
     */
    @Throws(LibrarySyncFailure::class)
    fun prepare(envelopes: List<SyncEnvelope>, library: LibrarySnapshot, key: VaultKey): Classification {
        val incoming = HashMap<UUID, SyncEnvelope>()
        val variantsBySource = LinkedHashMap<UUID, List<ConflictCopies.SecureContentConflictVariant>>()
        val secureCopyIds = HashSet<UUID>()
        val unknownFormatIds = HashSet<UUID>()
        refusing(Problem.REMOTE_CONFLICT_MALFORMED) {
            for (envelope in envelopes) {
                if (incoming.put(envelope.id, envelope) != null) throw MergeFailure.MalformedContentConflict()
                // A merge can make a record that stays on this device for its size. What arrives
                // too large never gets here (`RemoteMerge`).
                ConflictCopies.validateContentConflictExtensions(envelope, ofAnySize = true)
                if (isSecureConflictCopy(envelope)) secureCopyIds.add(envelope.id)
                if (ConflictCopies.hasUnknownContentConflictVersion(envelope)) {
                    unknownFormatIds.add(envelope.id)
                    continue
                }
                val variants = ConflictCopies.secureContentConflictVariants(envelope)
                if (variants.isNotEmpty()) variantsBySource[envelope.id] = variants
            }
        }

        val copiesBySource = HashMap<UUID, Set<UUID>>()
        for ((sourceId, variants) in variantsBySource) {
            val copies = HashSet<UUID>()
            for (variant in variants) {
                val occupant = incoming[variant.copyId] ?: continue
                copies.add(variant.copyId)
                // A tombstone has no provenance: it is a later deletion of the copy.
                if (occupant.deleted) continue
                val sameVault = !occupant.secure ||
                    LibraryProjection.sameText(LibraryProjection.textMember(occupant, VAULT_KEY_ID), variant.vaultKeyId)
                if (!matchesProvenance(occupant, variant) || !sameVault) {
                    throw LibrarySyncFailure(Problem.CONFLICT_COPY_COLLISION)
                }
            }
            copiesBySource[sourceId] = copies
        }

        val initial = classify(envelopes, library)
        val deferred = HashSet(initial.deferredIds)
        deferred.addAll(unknownFormatIds)
        val applicable = LinkedHashMap<UUID, SyncEnvelope>()
        for (envelope in initial.applicable) if (envelope.id !in unknownFormatIds) applicable[envelope.id] = envelope

        // A copy goes with its source. An ordinary copy has no vault stamp of its own and
        // would otherwise be filed while its source waits or belongs to another vault.
        val activeSources = variantsBySource.keys.filter { it in applicable }
        val activeCopies = activeSources.flatMapTo(HashSet()) { copiesBySource.getValue(it) }
        val waitingCopies = copiesBySource.values.flatMapTo(HashSet()) { it } - activeCopies
        deferred.addAll(waitingCopies)
        applicable.keys.removeAll(waitingCopies)

        val needKey = HashSet<UUID>(activeSources)
        needKey.addAll(activeCopies)
        val vault = library.vault
        val records = recordsById(vault)
        for (envelope in applicable.values) {
            if (needsAuthentication(envelope, envelope.id in secureCopyIds, vault, records)) needKey.add(envelope.id)
        }
        if (needKey.isNotEmpty() && keyringFor(vault, key) == null) {
            deferred.addAll(needKey)
            applicable.keys.removeAll(needKey)
        }
        return Classification(applicable.values.toList(), sorted(deferred), initial.incompatibleVaultIds)
    }

    /**
     * The conflict copies of every losing version [envelopes] carry, freshly sealed
     * (`prepareConflictCopyEvidence`). The engine makes them durable in the journal and
     * then passes the frozen bytes to [apply]; a crash in between installs the same bytes.
     *
     * @param envelopes the applicable part of [prepare]'s result.
     * @return empty without a losing version, and while the vault is locked.
     */
    @Throws(LibrarySyncFailure::class)
    fun prepareEvidence(
        envelopes: List<SyncEnvelope>,
        library: LibrarySnapshot,
        key: VaultKey,
        nonces: NonceSource = NonceSource.System,
    ): List<SyncEnvelope> {
        val sources = ArrayList<SyncEnvelope>()
        val variants = HashMap<UUID, ConflictCopies.SecureContentConflictVariant>()
        refusing(Problem.REMOTE_CONFLICT_MALFORMED) {
            for (envelope in envelopes) {
                val carried = ConflictCopies.secureContentConflictVariants(envelope)
                if (carried.isNotEmpty()) sources.add(envelope)
                for (variant in carried) variants[variant.copyId] = variant
            }
        }
        if (sources.isEmpty()) return emptyList()
        val vault = library.vault ?: return emptyList()
        val keyring = keyringFor(vault, key) ?: return emptyList()
        return refusing(Problem.SECURE_BODY_REFUSED) {
            SecureConflictMaterializer.prepareEvidenceRecords(sources, keyring, vault.kid, nonces).map { record ->
                val variant = variants.getValue(record.id)
                SyncEnvelope(
                    id = record.id, hlc = variant.sourceHlc, origin = variant.sourceOrigin, secure = true, deleted = false,
                    fields = LibraryProjection.secureFields(record),
                    x = mapOf(
                        SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY to JsonValue.Text(record.contentHash),
                        VAULT_KEY_ID to JsonValue.Text(vault.kid),
                        PROVENANCE to ConflictCopies.conflictCopyProvenance(variant.sourceId, variant.fingerprint),
                    ),
                )
            }
        }
    }

    // Applying

    /**
     * Files the merged [envelopes] (`applyRemote`).
     *
     * A tombstone removes the id from both files. A secure record goes into the vault and
     * its plain twin out of the library; an ordinary record the other way round, replacing
     * in place or arriving at the top. That is how a promotion or demotion made on another
     * device is followed. Losing secure versions become conflict copies in the same step.
     *
     * The batch is prepared again here, on the snapshot the transaction holds: this is
     * the point where data changes. If the vault was locked since the evidence was made,
     * the whole batch is deferred.
     *
     * @param library both files as the transaction read them.
     * @param key must belong to [library]'s vault; one of a vault that was replaced
     *   meanwhile counts as [VaultKey.Locked].
     * @param expectedPrimary for every applicable id, and for the copy id of every losing
     *   version, what the library held when the merge input was read.
     * @param heldCopyIntents what the user has since done to a conflict copy whose first
     *   version still has to reach the backend: a later edit, a demotion or a deletion.
     *   Applied right after that first version is installed, so it never shows up again.
     * @param preparedEvidence the frozen result of [prepareEvidence] for exactly the
     *   losing versions of this batch.
     * @throws LibrarySyncFailure and nothing may be written.
     */
    @Throws(LibrarySyncFailure::class)
    fun apply(
        envelopes: List<SyncEnvelope>,
        library: LibrarySnapshot,
        key: VaultKey,
        expectedPrimary: Map<UUID, PrimaryState>,
        heldCopyIntents: Map<UUID, SyncEnvelope> = emptyMap(),
        preparedEvidence: List<SyncEnvelope> = emptyList(),
    ): Applied {
        val prepared = prepare(envelopes, library, key)
        val carriesVariants = refusing(Problem.REMOTE_CONFLICT_MALFORMED) {
            envelopes.filter { ConflictCopies.secureContentConflictVariants(it).isNotEmpty() }.mapTo(HashSet()) { it.id }
        }
        fun allDeferred() = Applied(
            library,
            deferredIds = envelopes.mapTo(HashSet()) { it.id } - prepared.incompatibleVaultIds.toSet(),
            incompatibleVaultIds = prepared.incompatibleVaultIds,
        )
        if (prepared.deferredIds.any { it in carriesVariants }) return allDeferred()
        val applicable = prepared.applicable
        if (applicable.isEmpty()) {
            return Applied(library, deferredIds = prepared.deferredIds, incompatibleVaultIds = prepared.incompatibleVaultIds)
        }

        val vault = library.vault
        val records = recordsById(vault)
        val variants = variantsOf(applicable)
        val applicableById = applicable.associateBy { it.id }
        for (variant in variants.values) {
            // Provenance is public metadata. An ordinary or deleted record on a copy id is
            // accepted only from a caller that compares both records before it writes.
            val occupant = applicableById[variant.copyId] ?: continue
            if (occupant.secure && !occupant.deleted) continue
            if (variant.sourceId !in expectedPrimary || variant.copyId !in expectedPrimary) {
                throw LibrarySyncFailure(Problem.REMOTE_CONFLICT_MALFORMED)
            }
        }
        val unauthenticated = refusing(Problem.REMOTE_CONFLICT_MALFORMED) {
            applicable.filter { needsAuthentication(it, isSecureConflictCopy(it), vault, records) }
        }
        val keyring = if (variants.isEmpty() && unauthenticated.isEmpty()) null else keyringFor(vault, key) ?: return allDeferred()
        checkEvidence(preparedEvidence, variants, heldCopyIntents, keyring, vault, everyIntentNeedsVault = true)

        if (!library.matches(expectedPrimary)) {
            return Applied(
                library, deferredIds = prepared.deferredIds, incompatibleVaultIds = prepared.incompatibleVaultIds,
                retryIds = sorted(applicable.map { it.id }),
            )
        }

        val work = Work(library)
        val deferred = HashSet(prepared.deferredIds)
        val incompatible = HashSet(prepared.incompatibleVaultIds)
        var installed = emptyList<UUID>()
        if (keyring != null && vault != null) {
            refusing(Problem.SECURE_BODY_REFUSED) {
                for (envelope in unauthenticated) {
                    SecureConflictMaterializer.validateIncomingSecureCopy(
                        // Every build that makes conflict copies stamps them.
                        envelope, keyring, vault.kid, requireVaultStamp = isSecureConflictCopy(envelope),
                    )
                }
            }
            val plainIntents = (heldCopyIntents.values + applicable.filter { it.id in variants })
                .filter { intent -> intent.plainSnippet?.let { expectedPrimary[intent.id] == PrimaryState.Plain(it) } == true }
                .mapTo(HashSet()) { it.id }
            val sources = applicable.filter { it.id in carriesVariants }
            installed = work.installEvidence(sources, preparedEvidence, plainIntents, keyring, vault.kid)
        }
        for (intent in heldCopyIntents.values.sortedWith(compareBy(ConflictCopies.idOrder) { it.id })) work.file(intent)

        for (envelope in applicable) {
            // Again, on what is there now: a copy installed above occupies its id.
            when (scope(envelope, occupied = work.holds(envelope.id), vault?.kid)) {
                Scope.DEFERRED -> deferred.add(envelope.id)
                Scope.INCOMPATIBLE -> incompatible.add(envelope.id)
                Scope.APPLICABLE -> when {
                    !isUnstampedLive(envelope) || vault == null -> work.file(envelope)
                    // Only the sidecar learns the stamp; the vault record is already exact.
                    isUnstampedEcho(envelope, vault, records) -> work.applied.add(LibraryProjection.stamped(envelope, vault.kid))
                    else -> work.file(LibraryProjection.stamped(envelope, vault.kid))
                }
            }
        }
        return Applied(
            work.result(), work.writeLibraryFirstFor(preparedEvidence), work.changed, sorted(installed), deferred, incompatible,
            conflictCopyEvidence = sortedEnvelopes(preparedEvidence), appliedEnvelopes = work.applied,
        )
    }

    /**
     * Installs the conflict copies of [sources] without filing the sources themselves
     * (`materializeConflictPrerequisites`): before an account or checkpoint reset, when
     * the journal still owns the losing versions and the backend may no longer send them.
     *
     * Unlike [apply] it defers everything unless the vault is open.
     */
    @Throws(LibrarySyncFailure::class)
    fun materializePrerequisites(
        sources: List<SyncEnvelope>,
        library: LibrarySnapshot,
        key: VaultKey,
        expectedPrimary: Map<UUID, PrimaryState>,
        heldCopyIntents: Map<UUID, SyncEnvelope>,
        preparedEvidence: List<SyncEnvelope>,
    ): Applied {
        if (sources.isEmpty()) return Applied(library)
        val vault = library.vault
        val keyring = keyringFor(vault, key)
        if (vault == null || keyring == null) return Applied(library, deferredIds = sources.map { it.id })
        val variants = variantsOf(sources)
        checkEvidence(preparedEvidence, variants, heldCopyIntents, keyring, vault, everyIntentNeedsVault = false)
        if (!library.matches(expectedPrimary)) {
            return Applied(library, retryIds = sorted(sources.map { it.id }))
        }
        val work = Work(library)
        val plainIntents = heldCopyIntents.values
            .filter { intent -> intent.plainSnippet?.let { expectedPrimary[intent.id] == PrimaryState.Plain(it) } == true }
            .mapTo(HashSet()) { it.id }
        val installed = work.installEvidence(sources, preparedEvidence, plainIntents, keyring, vault.kid)
        for (intent in heldCopyIntents.values.sortedWith(compareBy(ConflictCopies.idOrder) { it.id })) work.file(intent)
        return Applied(
            work.result(), work.writeLibraryFirstFor(preparedEvidence), sorted(installed),
            conflictCopyEvidence = sortedEnvelopes(preparedEvidence),
        )
    }

    // After the copies are confirmed

    /** Losing versions of one record that have a durable copy, by member key and exact value. */
    class CarrierResolution(val sourceId: UUID, val expected: Map<String, JsonValue>)

    class ResolvedCarriers internal constructor(
        val library: LibrarySnapshot,
        /** The sources without the resolved members. */
        val resolved: List<SyncEnvelope>,
        /**
         * Must be durable before the resolution is reported. An ordinary source keeps its
         * losing versions only here, and a stale sidecar would bring them back.
         */
        val sidecar: ProjectionSidecar,
    )

    /**
     * Removes preserved losing versions from the latest state of their records
     * (`resolveConflictCarriers`). Everything else of the record, including an edit made
     * since the copy was installed, stays. A resolution whose record is gone, or no longer
     * carries exactly the expected members, does nothing.
     */
    @Throws(LibrarySyncFailure::class)
    fun resolveCarriers(
        resolutions: List<CarrierResolution>,
        library: LibrarySnapshot,
        sidecar: ProjectionSidecar,
        deviceId: String,
    ): ResolvedCarriers = refusing(Problem.LOCAL_CONFLICT_MALFORMED) {
        val vault = library.vault
        val current = HashMap(
            LibraryProjection.currentEnvelopes(
                library.snippets, vault?.records.orEmpty(), deviceId, sidecar.envelopes, sidecar.envelopes, vault?.kid,
            ),
        )
        val work = Work(library)
        val resolved = LinkedHashMap<UUID, SyncEnvelope>()
        for (resolution in resolutions) {
            val latest = current[resolution.sourceId] ?: continue
            val without = ConflictCopies.resolvingContentConflicts(latest, resolution.expected) ?: continue
            if (without.secure) work.fileRecord(without)
            current[resolution.sourceId] = without
            resolved[resolution.sourceId] = without
        }
        ResolvedCarriers(work.result(), resolved.values.toList(), sidecar.recording(resolved.values))
    }

    // Parts

    /** The two files while a batch is filed. */
    private class Work(private val library: LibrarySnapshot) {
        private val snippets = RecordList(library.snippets, Snippet::id)
        private val records = RecordList(library.vault?.records.orEmpty(), VaultRecord::id)
        private var receipts: Map<UUID, String> = emptyMap()
        val changed = ArrayList<UUID>()
        val applied = ArrayList<SyncEnvelope>()

        fun holds(id: UUID): Boolean = id in snippets || id in records

        /** Puts one envelope where it belongs and takes the id out of the other file. */
        fun file(envelope: SyncEnvelope) {
            val held = holds(envelope.id)
            if (envelope.deleted) {
                snippets.removeAll(envelope.id)
                records.removeAll(envelope.id)
                if (held) changed.add(envelope.id)
                // Also for an id that was not here: a live envelope left in the sidecar
                // would let the next edit under this id start from a deleted record.
                applied.add(envelope)
                return
            }
            if (envelope.secure) {
                fileRecord(envelope)
                // Or the body would stay readable, and exportable, in the plain file.
                snippets.removeAll(envelope.id)
            } else {
                val snippet = envelope.plainSnippet ?: throw LibrarySyncFailure(Problem.REMOTE_CONFLICT_MALFORMED)
                snippets.replaceOrInsertFirst(snippet)
                records.removeAll(envelope.id)
            }
            changed.add(envelope.id)
            applied.add(envelope)
        }

        /** The vault half of [file]. */
        fun fileRecord(envelope: SyncEnvelope) {
            check(library.vault != null) { "a secure record without a vault is deferred, not filed" }
            val record = refusing(Problem.SECURE_BODY_REFUSED) {
                LibraryProjection.vaultRecord(envelope, preserving = records.first(envelope.id))
            }
            records.replaceOrAppend(record ?: throw LibrarySyncFailure(Problem.REMOTE_CONFLICT_MALFORMED))
        }

        /**
         * Puts the prepared copy of every losing version of [sources] into the vault,
         * unless a later version of that copy is there already.
         *
         * @param plainIntents copy ids where an ordinary record is that later version.
         * @return the ids that were added.
         */
        fun installEvidence(
            sources: List<SyncEnvelope>,
            evidence: List<SyncEnvelope>,
            plainIntents: Set<UUID>,
            keyring: SnippetCrypto.Keyring,
            vaultKid: String,
        ): List<UUID> {
            val evidenceById = evidence.associateBy { it.id }
            val installed = ArrayList<UUID>()
            for (source in sources) {
                refusing(Problem.SECURE_BODY_REFUSED) {
                    // Authenticates the losing bodies and whatever occupies the copy ids.
                    // Its own seals are not used: the journal already owns the evidence.
                    val result = SecureConflictMaterializer.materialize(
                        source, keyring, vaultKid,
                        existingSnippets = snippets.toList().filter { it.id !in plainIntents },
                        existingRecords = records.toList(),
                    )
                    for (variant in ConflictCopies.secureContentConflictVariants(source)) {
                        val copy = evidenceById[variant.copyId] ?: throw SecureConflictMaterializer.Failure.MalformedVariant()
                        if (variant.copyId !in result.materializedIds) continue
                        // The longer name, the tag and the provenance may have pushed it over the wire budget.
                        ConflictCopies.validateContentConflictExtensions(copy)
                        records.replaceOrAppend(
                            LibraryProjection.vaultRecord(copy) ?: throw SecureConflictMaterializer.Failure.MalformedVariant(),
                        )
                        installed.add(variant.copyId)
                    }
                }
            }
            receipts = refusing(Problem.CONFLICT_EVIDENCE_REFUSED) { evidence.associate { it.id to it.envelopeHash() } }
            return installed
        }

        fun writeLibraryFirstFor(evidence: List<SyncEnvelope>): UUID? =
            evidence.firstOrNull { it.id in snippets && it.id !in records }?.id

        fun result(): LibrarySnapshot {
            var vault: VaultDocument? = library.vault
            if (vault != null && records.isChanged) vault = vault.copy(records = records.toList())
            if (vault != null && receipts.isNotEmpty()) {
                vault = try {
                    vault.recordingLocalConflictInstallReceiptHashes(receipts)
                } catch (failure: VaultDocument.MalformedConflictReceipts) {
                    throw LibrarySyncFailure(Problem.CONFLICT_RECEIPTS_MALFORMED, failure)
                }
            }
            return if (vault === library.vault && !snippets.isChanged) library else LibrarySnapshot(snippets.toList(), vault)
        }
    }

    private fun variantsOf(sources: List<SyncEnvelope>): Map<UUID, ConflictCopies.SecureContentConflictVariant> =
        refusing(Problem.REMOTE_CONFLICT_MALFORMED) {
            val variants = LinkedHashMap<UUID, ConflictCopies.SecureContentConflictVariant>()
            for (source in sources) {
                for (variant in ConflictCopies.secureContentConflictVariants(source)) {
                    if (variants.put(variant.copyId, variant) != null) throw MergeFailure.MalformedContentConflict()
                }
            }
            variants
        }

    /**
     * Exactly one authentic first version per losing version, and only later versions of
     * those same copies as held intents.
     *
     * @param everyIntentNeedsVault whether a held secure tombstone must name the vault too.
     */
    private fun checkEvidence(
        evidence: List<SyncEnvelope>,
        variants: Map<UUID, ConflictCopies.SecureContentConflictVariant>,
        heldIntents: Map<UUID, SyncEnvelope>,
        keyring: SnippetCrypto.Keyring?,
        vault: VaultDocument?,
        everyIntentNeedsVault: Boolean,
    ) = refusing(Problem.CONFLICT_EVIDENCE_REFUSED) {
        val seen = HashSet<UUID>()
        for (copy in evidence) {
            val variant = variants[copy.id]
            if (variant == null || keyring == null || vault == null || !seen.add(copy.id) ||
                !ConflictCopies.hasValidConflictCopyIdentity(copy) || !matchesProvenance(copy, variant)
            ) {
                throw MergeFailure.MalformedContentConflict()
            }
            SecureConflictMaterializer.validatePreparedEvidence(copy, variant, keyring, vault.kid)
        }
        if (seen != variants.keys) throw MergeFailure.MalformedContentConflict()
        for ((id, intent) in heldIntents) {
            val variant = variants[id]
            val valid = variant != null && id == intent.id &&
                (intent.deleted || matchesProvenance(intent, variant)) &&
                (!intent.secure || intent.deleted && !everyIntentNeedsVault ||
                    LibraryProjection.sameText(LibraryProjection.textMember(intent, VAULT_KEY_ID), variant.vaultKeyId))
            if (!valid || keyring == null || vault == null) throw MergeFailure.MalformedContentConflict()
            if (intent.secure && !intent.deleted) SecureConflictMaterializer.validateIncomingSecureCopy(intent, keyring, vault.kid)
        }
    }

    private fun matchesProvenance(envelope: SyncEnvelope, variant: ConflictCopies.SecureContentConflictVariant): Boolean =
        ConflictCopies.matchesConflictCopyProvenance(envelope, variant.sourceId, variant.fingerprint)

    /** Whether [envelope] is a live secure conflict copy; throws for provenance its id does not derive from. */
    private fun isSecureConflictCopy(envelope: SyncEnvelope): Boolean {
        if (SwiftSemantics.get(envelope.x, PROVENANCE) == null) return false
        if (!ConflictCopies.hasValidConflictCopyIdentity(envelope)) throw MergeFailure.MalformedContentConflict()
        return envelope.secure && !envelope.deleted
    }

    private fun isUnstampedLive(envelope: SyncEnvelope): Boolean =
        envelope.secure && !envelope.deleted && SwiftSemantics.get(envelope.x, VAULT_KEY_ID) == null

    /** The first record of each id, as [VaultDocument.record] finds it. */
    private fun recordsById(vault: VaultDocument?): Map<UUID, VaultRecord> {
        val records = HashMap<UUID, VaultRecord>()
        for (record in vault?.records.orEmpty()) records.putIfAbsent(record.id, record)
        return records
    }

    private fun isUnstampedEcho(envelope: SyncEnvelope, vault: VaultDocument, records: Map<UUID, VaultRecord>): Boolean =
        records[envelope.id]?.let {
            LibraryProjection.matchesExactLegacyUnstampedSecurePrimary(envelope, it, vault.kid)
        } == true

    /**
     * Whether the body of [envelope] has to be opened before it is filed. Not for an exact
     * echo of what the vault holds: that was authenticated when it was installed.
     */
    private fun needsAuthentication(
        envelope: SyncEnvelope,
        isCopy: Boolean,
        vault: VaultDocument?,
        records: Map<UUID, VaultRecord>,
    ): Boolean {
        if (!isCopy && !isUnstampedLive(envelope)) return false
        val record = records[envelope.id]
        if (isCopy && (vault == null || record == null || !LibraryProjection.matchesExactSecurePrimary(envelope, record, vault.kid))) return true
        return isUnstampedLive(envelope) && (vault == null || !isUnstampedEcho(envelope, vault, records))
    }

    private fun keyringFor(vault: VaultDocument?, key: VaultKey): SnippetCrypto.Keyring? = when {
        vault == null -> null
        key is VaultKey.Unusable -> throw LibrarySyncFailure(Problem.VAULT_KEY_UNUSABLE)
        key is VaultKey.Open && key.belongsTo(vault) -> key.keyring
        else -> null
    }

    private fun sorted(ids: Collection<UUID>): List<UUID> = ids.toSet().sortedWith(ConflictCopies.idOrder)

    private fun sortedEnvelopes(envelopes: List<SyncEnvelope>): List<SyncEnvelope> =
        envelopes.sortedWith(compareBy(ConflictCopies.idOrder) { it.id })

    /** Runs [block] and reports what it refuses as [problem]; a copy-id collision keeps its own name. */
    private inline fun <T> refusing(problem: Problem, block: () -> T): T = try {
        block()
    } catch (failure: Exception) {
        throw when (failure) {
            is SecureConflictMaterializer.Failure.IdentifierCollision ->
                LibrarySyncFailure(Problem.CONFLICT_COPY_COLLISION, failure)
            // The platform's cryptography failed; the record may be fine.
            is SnippetCrypto.Failure.CryptoUnavailable -> failure
            is MergeFailure, is CanonicalJson.Failure, is SnippetCrypto.Failure,
            is SecureConflictMaterializer.Failure, is LibraryProjection.Failure,
            -> LibrarySyncFailure(problem, failure)
            else -> failure
        }
    }
}
