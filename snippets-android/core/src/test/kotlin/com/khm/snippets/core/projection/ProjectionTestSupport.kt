package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.PassphraseKdf
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeFixtures.text
import com.khm.snippets.core.merge.MergeFixtures.unix
import com.khm.snippets.core.merge.MergeFixtures.utf8
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.vault.VaultKdfParameters
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

// Shared by the projection tests. Every key, body and id here is fictional public test data.

internal const val DEVICE_A = "aaaaaaa1"
internal const val DEVICE_B = "bbbbbbb2"

/** A vault and its key. */
internal class TestVault(val kid: String, keyByte: Int) {
    val libraryKey = ByteArray(32) { keyByte.toByte() }
    val salt = ByteArray(32) { (keyByte + 1).toByte() }
    val keyring = SnippetCrypto.Keyring(libraryKey, salt)
    val saltText: String = Base64Url.encode(salt)
    val open: VaultKey = VaultKey.Open(keyring, kid, saltText)

    fun document(records: List<VaultRecord> = emptyList()): VaultDocument = VaultDocument(
        kid = kid, vaultSalt = saltText, records = records,
        kdf = VaultKdfParameters(PassphraseKdf.ALGORITHM, PassphraseKdf.ITERATIONS.toLong(), Base64Url.encode(ByteArray(16) { 0x51 })),
    )

    fun seal(id: UUID, body: String): String =
        SnippetCrypto.seal(utf8(body), SnippetCrypto.RecordContext(kid, id), keyring)

    fun hash(body: String): String = SnippetCrypto.contentHash(utf8(body), keyring)

    fun reveal(record: VaultRecord): String =
        String(SnippetCrypto.open(record.sealed, SnippetCrypto.RecordContext(kid, record.id), keyring), Charsets.UTF_8)

    fun record(
        id: UUID,
        body: String,
        name: String = "Secure $id",
        keyword: String = "",
        tags: List<String> = emptyList(),
        isEnabled: Boolean = true,
        isPinned: Boolean = false,
        updatedAt: Double = 807_004_900.0,
        hlc: Hlc = Hlc.of(1_785_312_100_000, 0, DEVICE_A),
        x: Map<String, JsonValue> = emptyMap(),
    ): VaultRecord = VaultRecord(
        id, name, keyword, tags, isEnabled, isPinned, 807_004_800.0, updatedAt, hlc, hash(body), seal(id, body), x,
    )

    /** A live secure envelope of this vault, stamped unless [stamp] says otherwise. */
    fun envelope(
        id: UUID,
        body: String,
        revision: Long,
        device: String,
        name: String = "Shared secure snippet",
        tags: List<String> = listOf("vault", "shared"),
        stamp: String? = kid,
        updatedAt: Double = unix(revision / 1000.0),
        x: Map<String, JsonValue> = emptyMap(),
    ): SyncEnvelope = MergeFixtures.secureEnvelope(
        id, revision, device, seal(id, body), hash(body), stamp, name = name, keyword = "shared-secure", tags = tags,
        isPinned = true, updatedAt = updatedAt, x = x,
    )

    companion object {
        val SHARED = TestVault("secure-conflict-durability-vault", 0x11)
        val RIVAL = TestVault("secure-conflict-rival-vault", 0x33)
    }
}

/**
 * `SecureConflictVariantFixture`: two edits of one secure body, both sealed for real. The
 * later one wins and carries the earlier one as its only variant.
 */
internal class SecureConflict(
    losingBody: String = "losing secret from device A",
    losingName: String = "Shared secure snippet",
    losingUpdatedAt: Double = unix(0.2),
    val vault: TestVault = TestVault.SHARED,
) {
    private val future = mapOf(
        "futureNested" to JsonValue.obj(
            "bytes" to text("opaque-extension-value"),
            "array" to JsonValue.array(JsonValue.of(7), JsonValue.of(2.5), JsonValue.of(true), JsonValue.Null),
        ),
    )
    val ancestor = vault.envelope(SOURCE_ID, "ancestor secret", 100, DEVICE_A, x = future)
    val losing = vault.envelope(SOURCE_ID, losingBody, 200, DEVICE_A, name = losingName, updatedAt = losingUpdatedAt, x = future)
    val winning = vault.envelope(SOURCE_ID, "winning secret from device B", 300, DEVICE_B, x = future)
    val survivor: SyncEnvelope = EnvelopeMerge.merge(ancestor, losing, winning).survivor!!
    val variant: ConflictCopies.SecureContentConflictVariant = ConflictCopies.secureContentConflictVariants(survivor).single()
    val carrierKey: String = ConflictCopies.opaqueCarrierKey(variant.extensionKey)
    val variantValue: JsonValue = survivor.x.getValue(variant.extensionKey)
    val sourceRecord: VaultRecord = LibraryProjection.vaultRecord(survivor)!!

    companion object {
        val SOURCE_ID: UUID = UUID.fromString("10000000-0000-4000-8000-000000000006")
    }
}

internal fun known(vararg envelopes: SyncEnvelope): Map<UUID, SyncEnvelope> = envelopes.associateBy { it.id }

/** The snapshot as the next transaction would read it: through the bytes of both files. */
internal fun LibrarySnapshot.reread(): LibrarySnapshot = LibrarySnapshot(
    SnippetLibraryCodec.decode(SnippetLibraryCodec.encode(snippets)),
    vault?.let { VaultFile.decode(VaultFile.encode(it)) },
)
