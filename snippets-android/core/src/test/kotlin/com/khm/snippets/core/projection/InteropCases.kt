package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeFixtures.hex
import com.khm.snippets.core.merge.MergeFixtures.id
import com.khm.snippets.core.merge.MergeFixtures.unhex
import com.khm.snippets.core.merge.MergeGenerator
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * Requests of the Swift tool in `tools/swift-interop/checks/projection-interop`, the
 * answers this implementation gives to them, and a generator of requests. An answer has
 * the tool's own shape, so agreement is equality of two JSON objects.
 *
 * Files travel as their bytes and envelopes as their canonical bytes, in hex.
 */
internal object InteropCases {

    // Encoding

    fun obj(vararg members: Pair<String, Any?>): JsonObject = JsonObject(members.associate { it.first to element(it.second) })

    private fun element(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is ByteArray -> JsonPrimitive(hex(value))
        is UUID -> JsonPrimitive(Uuids.lowercase(value))
        is SyncEnvelope -> JsonPrimitive(hex(value.canonicalBytes()))
        is Iterable<*> -> JsonArray(value.map(::element))
        else -> JsonPrimitive(value.toString())
    }

    fun library(snippets: List<Snippet>): ByteArray = SnippetLibraryCodec.encode(snippets)

    /** As the Swift tool lists envelopes: by the text of their ids. */
    fun sorted(envelopes: Collection<SyncEnvelope>): List<SyncEnvelope> =
        envelopes.sortedWith(compareBy(ConflictCopies.idOrder) { it.id })

    fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
    fun JsonObject.textOrNull(key: String): String? = get(key)?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
    fun JsonObject.bytes(key: String): ByteArray = unhex(text(key))
    fun JsonObject.snippets(key: String = "library"): List<Snippet> = SnippetLibraryCodec.decode(bytes(key))
    fun JsonObject.vault(key: String = "vault"): VaultDocument? = textOrNull(key)?.let { VaultFile.decode(unhex(it)) }
    fun JsonObject.envelopes(key: String): List<SyncEnvelope> =
        getValue(key).jsonArray.map { SyncEnvelope.parse(unhex(it.jsonPrimitive.content)) }

    private fun JsonObject.knowledge(key: String): Map<UUID, SyncEnvelope> = envelopes(key).associateBy { it.id }

    // This implementation's answers

    fun answer(request: JsonObject): JsonObject = try {
        when (request.text("op")) {
            "project" -> project(request)
            "sidecar" -> obj(
                "envelopes" to sorted(
                    ProjectionSidecar(request.knowledge("previous")).replacedBy(request.knowledge("current")).envelopes.values,
                ),
            )
            "vaultRecord" -> vaultRecord(request)
            "materialize" -> materialize(request)
            "applyBatch" -> applyBatch(request)
            else -> error("unknown operation")
        }
    } catch (failure: Exception) {
        obj("error" to swiftName(failure))
    }

    private fun project(request: JsonObject): JsonObject {
        val vault = request.vault()
        val projected = LibraryProjection.currentEnvelopes(
            request.snippets(), vault?.records.orEmpty(), request.text("deviceID"), request.knowledge("metadata"),
            request.knowledge("agreed"), vault?.kid,
        )
        return obj("envelopes" to sorted(projected.values))
    }

    private fun vaultRecord(request: JsonObject): JsonObject {
        val vault = request.vault()!!
        val envelope = SyncEnvelope.parse(request.bytes("envelope"))
        val existing = vault.record(envelope.id)
        val record = LibraryProjection.vaultRecord(envelope, existing)
        return obj(
            "vault" to VaultFile.encode(vault.copy(records = listOfNotNull(record))),
            "exact" to (existing != null && LibraryProjection.matchesExactSecurePrimary(envelope, existing, vault.kid)),
            "legacy" to (existing != null && LibraryProjection.matchesExactLegacyUnstampedSecurePrimary(envelope, existing, vault.kid)),
        )
    }

    private fun materialize(request: JsonObject): JsonObject {
        val vault = request.vault()!!
        val result = SecureConflictMaterializer.materialize(
            SyncEnvelope.parse(request.bytes("envelope")), SnippetCrypto.Keyring(request.bytes("key"), vault.vaultSaltBytes!!),
            vault.kid, request.snippets(), vault.records,
        )
        return obj("vault" to VaultFile.encode(vault.copy(records = result.records)), "materialized" to result.materializedIds)
    }

    /** What the bridge will do between a merge and its base: the calls of `Device.apply` and `Device.read` in the tool. */
    private fun applyBatch(request: JsonObject): JsonObject {
        val before = LibrarySnapshot(request.snippets(), request.vault())
        val agreed = request.knowledge("agreed")
        val device = request.text("deviceID")
        val key = key(request, before)
        var library = before
        // What the file holds; it is written only when it would change.
        var sidecar: ProjectionSidecar? = null
        fun after(answer: JsonObject) = JsonObject(
            answer + obj(
                "after" to obj(
                    "library" to library(library.snippets), "vault" to library.vault?.let(VaultFile::encode),
                    "sidecar" to sidecar?.let { sorted(it.envelopes.values) },
                ),
            ),
        )
        return try {
            val snapshot = ProjectedLibrary.project(before, before.vault != null, null, agreed, device)
            if (snapshot.sidecar != ProjectionSidecar(agreed)) sidecar = snapshot.sidecar
            val prepared = RemoteApplication.prepare(request.envelopes("envelopes"), before, key)
            val expected = prepared.applicable.flatMap { envelope ->
                listOf(envelope.id) + ConflictCopies.secureContentConflictVariants(envelope).map { it.copyId }
            }.associateWith(snapshot::primaryState)
            RemoteApplication.prepareEvidence(prepared.applicable, before, key)
            val applied = RemoteApplication.apply(
                prepared.applicable, before, key, expected, request.knowledge("held"), request.envelopes("evidence"),
            )
            library = applied.library
            val folded = snapshot.sidecar.afterApplying(applied.appliedEnvelopes)
            if (folded != snapshot.sidecar) sidecar = folded
            val projected = ProjectedLibrary.project(library.reread(), library.vault != null, folded, agreed, device)
            // The tool reads the files before it projects them again.
            val answer = after(
                obj(
                    "applicable" to prepared.applicable.map { it.id },
                    "changed" to applied.changedIds,
                    "deferred" to (prepared.deferredIds + applied.deferredIds).toSet().sortedWith(ConflictCopies.idOrder),
                    "incompatible" to
                        (prepared.incompatibleVaultIds + applied.incompatibleVaultIds).toSet().sortedWith(ConflictCopies.idOrder),
                    "retry" to applied.retryIds,
                    "evidence" to applied.conflictCopyEvidence,
                ),
            )
            JsonObject(answer + obj("projected" to sorted(projected.envelopes.values)))
        } catch (failure: Exception) {
            after(obj("error" to swiftName(failure)))
        }
    }

    private fun key(request: JsonObject, library: LibrarySnapshot): VaultKey {
        val vault = library.vault
        val key = request.textOrNull("key")
        if (vault == null || key == null || request["unlocked"]?.jsonPrimitive?.boolean != true) return VaultKey.Locked
        return VaultKey.Open(SnippetCrypto.Keyring(unhex(key), vault.vaultSaltBytes!!), vault.kid, vault.vaultSalt)
    }

    private fun swiftName(failure: Exception): String = when (failure) {
        is LibrarySyncFailure -> "SyncEngineFailure.${failure.problem.haltReason.rawValue}"
        is MergeFailure.MalformedContentConflict -> "SyncMerge.EnvelopeFailure.malformedContentConflict"
        is LibraryProjection.Failure.InvalidSecureBody -> "SyncLibraryProjection.Failure.invalidSecureBody"
        is LibraryProjection.Failure.IncompatibleConflictVault -> "SyncLibraryProjection.Failure.incompatibleSecureConflictVault"
        is SecureConflictMaterializer.Failure ->
            "SyncSecureConflictMaterializer.Failure.${failure.javaClass.simpleName.replaceFirstChar { it.lowercase() }}"
        is SnippetCrypto.Failure -> "SnippetCrypto.Failure.${failure.javaClass.simpleName.replaceFirstChar { it.lowercase() }}"
        is CanonicalJson.Failure -> "CanonicalJSON.Failure.${failure.javaClass.simpleName.replaceFirstChar { it.lowercase() }}"
        else -> throw failure
    }

    // Comparing

    /**
     * [answer] with everything taken out that two correct implementations may differ in:
     *
     * - the ciphertext of a copy sealed for this answer, replaced by what it opens to;
     * - `ownEvidence`, which only the tool reports: it is authenticated here instead;
     * - an empty receipts object, which Swift writes into the vault when it authenticated
     *   an unstamped record and Kotlin does not;
     * - the order of `snippets.json`, which means nothing and which `SnippetStore`
     *   changes when it reloads the file;
     * - what the sidecar remembers of a secure conflict copy that is gone, which Swift does
     *   not (`ProjectionSidecar.replacedBy`).
     */
    fun comparable(request: JsonObject, answer: JsonObject): JsonObject {
        val members = LinkedHashMap(answer)
        when (request.text("op")) {
            "materialize" -> if ("vault" in answer) {
                val vault = answer.vault()!!
                val fresh = answer.getValue("materialized").jsonArray.map { UUID.fromString(it.jsonPrimitive.content) }
                val keyring = SnippetCrypto.Keyring(request.bytes("key"), vault.vaultSaltBytes!!)
                members["vault"] = element(VaultFile.encode(vault.copy(records = vault.records.map { record ->
                    if (record.id !in fresh) return@map record
                    val body = SnippetCrypto.open(record.sealed, SnippetCrypto.RecordContext(vault.kid, record.id), keyring)
                    record.copy(sealed = "opens to ${hex(body)}")
                })))
            }
            "sidecar" -> members["envelopes"] = withoutSecureIdentities(
                answer.envelopes("envelopes"), request.knowledge("previous").values.filter { it.secure }.mapTo(HashSet()) { it.id },
            )
            "applyBatch" -> {
                members.remove("ownEvidence")?.let { checkOwnEvidence(request, answer.envelopes("ownEvidence")) }
                val after = answer.getValue("after") as JsonObject
                members["after"] = after(after, "library" to library(after.snippets().sortedWith(compareBy(ConflictCopies.idOrder) { it.id })))
                if (after["sidecar"] is JsonArray) {
                    val secure = request.knowledge("agreed").values.filter { it.secure }.map { it.id } + request.vault()?.records.orEmpty().map { it.id }
                    members["after"] =
                        after(members.getValue("after") as JsonObject, "sidecar" to withoutSecureIdentities(after.envelopes("sidecar"), secure.toSet()))
                }
                val vault = after.vault()
                val receipts = vault?.x?.get(VaultDocument.LOCAL_CONFLICT_INSTALL_RECEIPTS_KEY)
                if (vault != null && receipts?.objectOrNull?.isEmpty() == true) {
                    members["after"] =
                        after(members.getValue("after") as JsonObject, "vault" to VaultFile.encode(vault.removingLocalConflictInstallReceipts()))
                }
            }
        }
        return JsonObject(members)
    }

    private fun withoutSecureIdentities(sidecar: List<SyncEnvelope>, secure: Set<UUID>): JsonElement =
        element(sidecar.filterNot { it.deleted && it.id in secure })

    private fun after(after: JsonObject, change: Pair<String, Any?>) = JsonObject(after + obj(change))

    /** The copies Swift sealed for this batch are ones Kotlin accepts as evidence. */
    private fun checkOwnEvidence(request: JsonObject, own: List<SyncEnvelope>) {
        if (own.isEmpty()) return
        val vault = request.vault()!!
        val variants = request.envelopes("envelopes").flatMap(ConflictCopies::secureContentConflictVariants).associateBy { it.copyId }
        val keyring = SnippetCrypto.Keyring(request.bytes("key"), vault.vaultSaltBytes!!)
        for (copy in own) {
            SecureConflictMaterializer.validatePreparedEvidence(copy, variants.getValue(copy.id), keyring, vault.kid)
        }
    }

    // Generating

    class Generator(seed: Long) {
        private val merge = MergeGenerator(seed)
        private val random = merge.random
        private val shared = TestVault.SHARED
        private val rival = TestVault.RIVAL

        fun requests(count: Int): List<JsonObject> {
            val out = ArrayList<JsonObject>()
            repeat(count) {
                out.add(project())
                out.add(sidecar())
                out.add(vaultRecord())
                out.add(materialize())
                out.add(applyBatch())
            }
            return out
        }

        private fun rewritten(envelope: SyncEnvelope): SyncEnvelope? = when (random.int(8)) {
            0 -> null
            1 -> merge.tombstone(envelope)
            2, 3 -> merge.edit(envelope)
            // The same fields under another clock or with another bag.
            4 -> merge.edit(envelope).let { edited ->
                merge.buildEnvelope {
                    SyncEnvelope(envelope.id, edited.hlc, edited.origin, envelope.secure, false, envelope.fields, edited.x)
                }
            }
            else -> envelope
        }

        /** A stored record for [envelope], also for one no importer accepts, with some dirt in its bag. */
        private fun record(envelope: SyncEnvelope): VaultRecord {
            val imported = try {
                LibraryProjection.vaultRecord(envelope)
            } catch (_: Exception) {
                null
            }
            val fields = envelope.fields!!
            val record = imported ?: VaultRecord(
                envelope.id, fields.name, fields.keyword, fields.tags, fields.isEnabled, fields.isPinned,
                fields.createdAt, fields.updatedAt, envelope.hlc, "hash-a", String(fields.content),
            )
            val x = LinkedHashMap(record.x)
            if (random.oneIn(10)) x["futureRecord"] = JsonValue.of(random.int(9))
            if (random.oneIn(15)) x["contentConflictOpaque.v1.v1.${"0".repeat(64)}"] = JsonValue.of("not base64")
            if (random.oneIn(15)) x["contentConflictOpaque.v1.v2.${"cd".repeat(32)}"] = JsonValue.of("eyJhIjoxfQ==")
            if (random.oneIn(15)) x["contentConflict.v2.${"cd".repeat(32)}"] = JsonValue.obj("a" to JsonValue.of(1))
            if (random.oneIn(15)) x[ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY] = JsonValue.obj("version" to JsonValue.of(1))
            return record.copy(x = x, contentHash = if (random.oneIn(8)) "" else record.contentHash)
        }

        fun project(): JsonObject {
            val snippets = ArrayList<Snippet>()
            val records = ArrayList<VaultRecord>()
            val metadata = ArrayList<SyncEnvelope>()
            val agreed = ArrayList<SyncEnvelope>()
            for (index in 0..random.int(5)) {
                val origin = merge.live(id(index), secure = random.bool())
                val stored = if (random.oneIn(4)) merge.edit(origin) else origin
                // A demotion or promotion the knowledge has not seen, now and then.
                val asSecure = if (random.oneIn(8)) !stored.secure else stored.secure
                if (asSecure) {
                    records.add(record(stored))
                } else {
                    val fields = stored.fields!!
                    snippets.add(
                        Snippet(
                            stored.id, fields.name, fields.keyword, String(fields.content), fields.tags,
                            fields.isEnabled, fields.isPinned, fields.createdAt, fields.updatedAt,
                        ),
                    )
                }
                rewritten(origin)?.let(metadata::add)
                rewritten(origin)?.let(agreed::add)
            }
            val vault = if (records.isEmpty() && random.bool()) null else {
                shared.document(records).copy(kid = merge.pick(MergeGenerator.VAULT_KIDS))
            }
            return obj(
                "op" to "project", "library" to library(snippets), "vault" to vault?.let(VaultFile::encode),
                "deviceID" to merge.pick(MergeGenerator.DEVICES), "metadata" to metadata, "agreed" to agreed,
            )
        }

        fun sidecar(): JsonObject {
            val ids = (0..random.int(6)).map(::id)
            val previous = ids.map { index ->
                val copy = if (random.bool()) plainCopy() else null
                when {
                    copy == null -> merge.live(index)
                    random.oneIn(4) -> merge.tombstone(copy)
                    random.oneIn(3) -> ConflictCopies.retainedCopyIdentity(copy)!!
                    else -> copy
                }
            }.distinctBy { it.id }
            val current = previous.filter { !it.deleted && random.oneIn(3) } + merge.live(id(40))
            return obj("op" to "sidecar", "previous" to previous, "current" to current)
        }

        private fun plainCopy(): SyncEnvelope? {
            val source = merge.live(id(20 + random.int(9)), secure = false).copy(x = emptyMap())
            return merge.buildEnvelope { ConflictCopies.makePlainContentConflictCopy(source) }
        }

        fun vaultRecord(): JsonObject {
            val envelope = merge.live(id(1), secure = !random.oneIn(10)).let { if (random.oneIn(12)) merge.tombstone(it) else it }
            val existing = when (random.int(4)) {
                0 -> null
                1 -> record(merge.live(id(1), secure = true))
                else -> if (envelope.deleted) null else record(envelope)
            }
            val document = shared.document(listOfNotNull(existing)).copy(kid = merge.pick(MergeGenerator.VAULT_KIDS))
            return obj("op" to "vaultRecord", "envelope" to envelope, "vault" to VaultFile.encode(document))
        }

        // Real seals from here on

        private val names = listOf("Router", "", "Café", "  padded ", "👨‍👩‍👧 family", "with\nnewline")
        private val bodies = listOf("", "secret", "Пароль ☕", "line one\nline two", "x".repeat(300), "👨‍👩‍👧‍👦", "same")

        private fun body() = merge.pick(bodies) + if (random.bool()) " ${random.int(1000)}" else ""

        private fun updatedAt(): Double = when (random.int(6)) {
            0 -> merge.stamp()
            1 -> -63_114_076_800.0 + random.int(1_000_000) * 40_000.0   // before the Gregorian calendar
            2 -> 812_578_800.0 + random.int(1_000_000) / 1e6
            else -> 812_578_800.0 + random.int(1_000_000)
        }

        private fun secure(vault: TestVault, id: UUID, revision: Long, x: Map<String, JsonValue> = emptyMap()): SyncEnvelope {
            while (true) {
                return merge.buildEnvelope {
                    vault.envelope(
                        id, body(), revision, merge.pick(MergeGenerator.DEVICES), name = merge.pick(names),
                        tags = if (random.oneIn(3)) listOf("Conflict", "home") else listOf("home"), updatedAt = updatedAt(), x = x,
                    )
                } ?: continue
            }
        }

        private fun plain(id: UUID, revision: Long, x: Map<String, JsonValue> = emptyMap()): SyncEnvelope {
            while (true) {
                return merge.buildEnvelope {
                    MergeFixtures.plainEnvelope(
                        id, revision, merge.pick(MergeGenerator.DEVICES), body(), name = merge.pick(names),
                        // Distinct per record: `SnippetStore` disables a snippet that shares its keyword.
                        keyword = "kw-$id-$revision",
                        updatedAt = updatedAt(), x = x,
                    )
                } ?: continue
            }
        }

        fun materialize(): JsonObject {
            val source = id(1)
            var survivor = secure(shared, source, 100)
            val ancestor = survivor
            repeat(1 + random.int(3)) { round ->
                val rivals = if (random.oneIn(10)) rival else shared
                val loser = secure(rivals, source, 200L + round)
                val winner = if (random.oneIn(3)) plain(source, 300L + round) else secure(shared, source, 300L + round)
                survivor = EnvelopeMerge.merge(ancestor, EnvelopeMerge.merge(ancestor, loser, survivor).survivor!!, winner).survivor!!
            }
            val variants = ConflictCopies.secureContentConflictVariants(survivor)
            val records = ArrayList<VaultRecord>()
            val snippets = ArrayList<Snippet>()
            for (variant in variants) {
                val provenance = ConflictCopies.conflictCopyProvenance(variant.sourceId, variant.fingerprint)
                val body = body()
                when (random.int(14)) {
                    0, 1, 2 -> records.add(
                        shared.record(variant.copyId, body, x = mapOf(ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY to provenance)),
                    )
                    3 -> records.add(shared.record(variant.copyId, body))
                    4 -> snippets.add(plain(variant.copyId, 5).plainSnippet!!)
                    5 -> records.add(
                        shared.record(variant.copyId, body, x = mapOf(ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY to provenance))
                            .copy(contentHash = "0".repeat(32)),
                    )
                }
            }
            return obj(
                "op" to "materialize", "envelope" to survivor, "key" to shared.libraryKey, "library" to library(snippets),
                "vault" to VaultFile.encode(shared.document(records)),
            )
        }

        fun applyBatch(): JsonObject {
            val device = "0a0b0c0d"
            val hasVault = !random.oneIn(10)
            val agreed = LinkedHashMap<UUID, SyncEnvelope>()
            val snippets = ArrayList<Snippet>()
            val records = ArrayList<VaultRecord>()
            for (index in 1..1 + random.int(6)) {
                val known = if (hasVault && random.bool()) secure(shared, id(index), 100) else plain(id(index), 100)
                if (!random.oneIn(6)) agreed[known.id] = known
                // Half of them were edited here since, some moved to the other file.
                val stored = when (random.int(6)) {
                    0, 1 -> if (known.secure) secure(shared, known.id, 450) else plain(known.id, 450)
                    2 -> if (hasVault && !known.secure) secure(shared, known.id, 450) else plain(known.id, 450)
                    else -> known
                }
                if (stored.secure) records.add(LibraryProjection.vaultRecord(stored)!!) else snippets.add(stored.plainSnippet!!)
            }
            val library = LibrarySnapshot(snippets, if (hasVault) shared.document(records) else null).reread()
            val unlocked = hasVault && !random.oneIn(5)
            val current = LibraryProjection.currentEnvelopes(
                library.snippets, library.vault?.records.orEmpty(), device, agreed, agreed, library.vault?.kid,
            )
            val batch = LinkedHashMap<UUID, SyncEnvelope>()
            for ((id, local) in current) incoming(id, local, agreed[id]).forEach { batch[it.id] = it }
            for (index in 11..11 + random.int(2)) incoming(id(index), null, null).forEach { batch[it.id] = it }

            // Now and then a copy travels with the record it came from, in some later form.
            val held = ArrayList<SyncEnvelope>()
            for (survivor in batch.values.toList()) {
                val variants = try {
                    ConflictCopies.secureContentConflictVariants(survivor)
                } catch (_: MergeFailure) {
                    continue
                }
                for (variant in variants) laterCopy(variant)?.let { later ->
                    if (random.oneIn(3)) held.add(later) else batch[later.id] = later
                }
            }
            val envelopes = batch.values.shuffled(java.util.Random(random.next()))
            val key = if (unlocked) shared.open else VaultKey.Locked
            val evidence = try {
                RemoteApplication.prepareEvidence(RemoteApplication.prepare(envelopes, library, key).applicable, library, key)
            } catch (_: LibrarySyncFailure) {
                emptyList()
            }
            return obj(
                "op" to "applyBatch", "deviceID" to device, "library" to library(library.snippets),
                "vault" to library.vault?.let(VaultFile::encode), "key" to if (hasVault) shared.libraryKey else null,
                "unlocked" to unlocked, "agreed" to agreed.values, "envelopes" to envelopes, "evidence" to evidence, "held" to held,
            )
        }

        /** What an engine might apply for one record after merging what another device did to it. */
        private fun incoming(id: UUID, local: SyncEnvelope?, agreed: SyncEnvelope?): List<SyncEnvelope> {
            val future = if (random.oneIn(5)) mapOf("future" to JsonValue.of(random.int(9))) else emptyMap()
            val remote = when (random.int(16)) {
                0, 1 -> return emptyList()
                2, 3, 4 -> secure(shared, id, 500, future)
                5, 6 -> plain(id, 500, future)
                7, 8 -> (local ?: secure(shared, id, 400)).tombstoned(MergeFixtures.hlc(600), DEVICE_B)
                9 -> SyncEnvelope.tombstone(id, true, MergeFixtures.hlc(600), DEVICE_B)
                10 -> secure(rival, id, 500)
                11 -> secure(shared, id, 500).withExtension(SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY, null)
                12 -> local?.withExtension(SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY, null) ?: return emptyList()
                13 -> secure(shared, id, 500).withExtension("contentConflict.v2.${"cd".repeat(32)}", JsonValue.of(1))
                14 -> if (random.oneIn(3)) secure(shared, id, 500).withExtension("contentConflict.bad", JsonValue.Null) else return emptyList()
                else -> local ?: return emptyList()
            }
            return try {
                val outcome = EnvelopeMerge.merge(agreed, local, remote)
                listOfNotNull(outcome.survivor) + outcome.conflictCopies
            } catch (_: MergeFailure) {
                // The engine stops here; the malformed record is still worth one direct attempt.
                if ("contentConflict.bad" in remote.x) listOf(remote) else emptyList()
            }
        }

        private fun laterCopy(variant: ConflictCopies.SecureContentConflictVariant): SyncEnvelope? {
            val x = mapOf(
                ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY to
                    ConflictCopies.conflictCopyProvenance(variant.sourceId, variant.fingerprint),
            )
            return when (random.int(12)) {
                0 -> secure(shared, variant.copyId, 900, x)
                1 -> plain(variant.copyId, 900, x)
                2 -> secure(shared, variant.copyId, 900, x).tombstoned(MergeFixtures.hlc(950), DEVICE_B)
                3 -> if (random.oneIn(3)) secure(rival, variant.copyId, 900, x) else null
                4 -> if (random.oneIn(3)) plain(variant.copyId, 900) else null
                5 -> if (random.oneIn(3)) {
                    secure(shared, variant.copyId, 900, x).withExtension(SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY, null)
                } else {
                    null
                }
                else -> null
            }
        }
    }
}
