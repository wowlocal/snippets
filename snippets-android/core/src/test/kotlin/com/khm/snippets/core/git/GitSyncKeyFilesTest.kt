package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.NonceSource
import com.khm.snippets.core.crypto.PassphraseKdf
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.vault.LibraryVaultIdentity
import com.khm.snippets.core.vault.VaultKdfParameters
import com.khm.snippets.core.wire.WireFixtures
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `GitSyncVaultTests.swift` and `recoveryEnvelopeOpensOnlyWithItsCodeAndLibrary` in `GitSyncTransportTests.swift`. */
class GitSyncKeyFilesTest {
    private val material = ByteArray(64) { it.toByte() }
    private val dataset = UUID.fromString("617a0001-0000-4000-8000-0000000000aa")

    private fun vaultFailure(expected: GitSyncVault.Failure, message: String? = null, block: () -> Unit) =
        assertEquals(expected, assertFailsWith<GitSyncVault.Failure>(message) { block() }, message)

    private fun recoveryFailure(expected: GitSyncRecovery.Failure, block: () -> Unit) =
        assertEquals(expected, assertFailsWith<GitSyncRecovery.Failure> { block() })

    /** One vault, as a device that owns it would publish it under `secret`. */
    private fun identity(
        key: ByteArray,
        salt: ByteArray,
        secret: ByteArray,
        kid: String = "k-0f1e2d3c-4b5",
        nonces: NonceSource = NonceSource.System,
    ) = LibraryVaultIdentity(
        kid = kid,
        vaultSalt = Base64Url.encode(salt),
        kdf = VaultKdfParameters(PassphraseKdf.ALGORITHM, 600_000, "AAECAwQFBgcICQoLDA0ODw"),
        wrapRecovery = KeyWrap.wrap(key, secret, KeyWrap.Purpose.RECOVERY, kid, salt, nonces),
    )

    private fun anyIdentity(): LibraryVaultIdentity =
        identity(Bytes.random(32), Bytes.random(32), secret = RecoveryKey.generate())

    // Recovery

    @Test fun recoveryEnvelopeOpensOnlyWithItsCodeAndLibrary() {
        val kit = GitSyncRecovery.Kit.generate(dataset)
        val file = GitSyncRecovery.seal(material, kit)
        assertFalse(kit.code in file.decodeToString())

        // What a person types: lowercase, spaces, misread O and I.
        val typed = kit.code.lowercase().replace("-", " ")
        assertContentEquals(material, GitSyncRecovery.open(file, GitSyncRecovery.Kit.fromCode(typed, dataset)))

        recoveryFailure(GitSyncRecovery.Failure.IncorrectCode()) {
            GitSyncRecovery.open(file, GitSyncRecovery.Kit.generate(dataset))
        }
        recoveryFailure(GitSyncRecovery.Failure.InvalidEnvelope()) {
            GitSyncRecovery.open(file, GitSyncRecovery.Kit(UUID.randomUUID(), kit.secret()))
        }
        val typo = (if (kit.code[0] == 'A') "B" else "A") + kit.code.drop(1)
        recoveryFailure(GitSyncRecovery.Failure.InvalidCode()) { GitSyncRecovery.Kit.fromCode(typo, dataset) }
        recoveryFailure(GitSyncRecovery.Failure.InvalidCode()) { GitSyncRecovery.Kit.fromCode("short", dataset) }
        val tampered = file.decodeToString().replace("\"schemaVersion\" : 1", "\"schemaVersion\" : 2")
        recoveryFailure(GitSyncRecovery.Failure.InvalidEnvelope()) { GitSyncRecovery.open(tampered.toByteArray(), kit) }
    }

    @Test fun aKitKeepsItsOwnCopyAndPrintsNothing() {
        val secret = ByteArray(16) { 7 }
        val kit = GitSyncRecovery.Kit(dataset, secret)
        val code = kit.code
        secret.fill(0)
        assertEquals(code, kit.code)
        kit.secret().fill(0)
        assertEquals(code, kit.code)
        assertEquals("GitSyncRecovery.Kit(redacted)", kit.toString())
        kit.close()
        assertContentEquals(ByteArray(16), kit.secret())
        assertFailsWith<IllegalArgumentException> { GitSyncRecovery.Kit(dataset, ByteArray(15)) }
    }

    // Vault

    @Test fun fileOpensOnlyWithItsLibraryKeyAndLibrary() {
        val identity = anyIdentity()
        val file = GitSyncVault.seal(identity, material, dataset)
        val text = file.decodeToString()
        assertTrue(text.startsWith("{\n  \"algorithm\" : \"snippets-git-vault-hkdf-sha256-aes256gcm-v1\",\n  \"ciphertext\" : \""))
        assertTrue(text.endsWith("\",\n  \"datasetID\" : \"617a0001-0000-4000-8000-0000000000aa\",\n  \"schemaVersion\" : 1\n}\n"))
        // Nothing about the vault is readable without the library key.
        assertFalse(identity.kid in text || identity.vaultSalt in text || identity.wrapRecovery in text)

        assertEquals(identity, GitSyncVault.open(file, material, dataset))

        for (index in listOf(0, 63)) {
            val other = material.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            vaultFailure(GitSyncVault.Failure.IncorrectKey()) { GitSyncVault.open(file, other, dataset) }
        }
        // Another library's file is refused even under the same key.
        vaultFailure(GitSyncVault.Failure.InvalidEnvelope()) { GitSyncVault.open(file, material, UUID.randomUUID()) }
        val otherDataset = UUID.fromString("617a0001-0000-4000-8000-0000000000ab")
        val moved = text.replace(dataset.toString(), otherDataset.toString())
        vaultFailure(GitSyncVault.Failure.IncorrectKey()) { GitSyncVault.open(moved.toByteArray(), material, otherDataset) }

        // A newer format reads as "update", never as damage to overwrite.
        for (newer in listOf(
            text.replace("\"schemaVersion\" : 1", "\"schemaVersion\" : 2"),
            "{\"algorithm\":\"x\",\"schemaVersion\":2,\"wraps\":[]}",
        )) {
            vaultFailure(GitSyncVault.Failure.UnsupportedVersion(), newer) { GitSyncVault.open(newer.toByteArray(), material, dataset) }
        }
        for (damaged in listOf("", "[]", "{}", text.dropLast(20), text.replace("-v1\"", "-v0\""), text + " ".repeat(8_192))) {
            vaultFailure(GitSyncVault.Failure.InvalidEnvelope(), damaged) { GitSyncVault.open(damaged.toByteArray(), material, dataset) }
        }
        vaultFailure(GitSyncVault.Failure.InvalidEnvelope()) { GitSyncVault.open(file, material.copyOf(63), dataset) }
        vaultFailure(GitSyncVault.Failure.InvalidEnvelope()) { GitSyncVault.seal(identity, material.copyOf(63), dataset) }
    }

    @Test fun onlyWellFormedIdentitiesAreWritten() {
        val good = anyIdentity()
        fun kdf(change: VaultKdfParameters.() -> VaultKdfParameters) = good.copy(kdf = good.kdf.change())
        val bad = listOf(
            good.copy(kid = ""), good.copy(kid = "k \"quoted\""), good.copy(kid = "k".repeat(129)), good.copy(kid = "k-é"),
            good.copy(vaultSalt = "AAAA"), good.copy(vaultSalt = "not base64url!"),
            kdf { copy(alg = "") }, kdf { copy(iterations = 0) }, kdf { copy(iterations = 100_000_001) }, kdf { copy(saltP = "+/==") },
            good.copy(wrapRecovery = ""), good.copy(wrapRecovery = "line\nbreak"), good.copy(wrapRecovery = "A".repeat(1_025)),
        )
        for (identity in bad) {
            vaultFailure(GitSyncVault.Failure.InvalidEnvelope()) { GitSyncVault.seal(identity, material, dataset) }
        }
    }

    /** What an older or newer build kept beside the passphrase parameters stays on the device. */
    @Test fun unknownPassphraseParametersDoNotTravel() {
        val identity = anyIdentity()
        val extended = identity.copy(kdf = identity.kdf.copy(x = mapOf("future" to JsonValue.of("value"))))
        assertEquals(identity, GitSyncVault.open(GitSyncVault.seal(extended, material, dataset), material, dataset))
    }

    /**
     * The whole point: a device that has nothing but the recovery code reaches the vault
     * key, and the library key alone does not.
     */
    @Test fun oneRecoveryCodeOpensTheLibraryAndItsVaultKey() {
        val libraryMaterial = Bytes.random(64)
        val vaultKey = Bytes.random(32)
        val vaultSalt = Bytes.random(32)
        val kit = GitSyncRecovery.Kit.generate(dataset)
        val recoveryFile = GitSyncRecovery.seal(libraryMaterial, kit)
        val vaultFile = GitSyncVault.seal(identity(vaultKey, vaultSalt, kit.secret()), libraryMaterial, dataset)

        // The new device: the two files from the repository, and what the user typed.
        val typed = GitSyncRecovery.Kit.fromCode(kit.code.lowercase(), dataset)
        val opened = GitSyncRecovery.open(recoveryFile, typed)
        val identity = GitSyncVault.open(vaultFile, opened, dataset)
        val salt = assertNotNull(identity.vaultSaltBytes)
        fun unwrap(secret: ByteArray) = KeyWrap.unwrap(identity.wrapRecovery, secret, KeyWrap.Purpose.RECOVERY, identity.kid, salt)
        val key = unwrap(typed.secret())
        assertContentEquals(vaultKey, key)

        // A sealed body made on the first device opens on the second.
        val context = SnippetCrypto.RecordContext(identity.kid, UUID.randomUUID())
        val sealed = SnippetCrypto.seal("hunter2".toByteArray(), context, SnippetCrypto.Keyring(vaultKey, vaultSalt))
        assertContentEquals("hunter2".toByteArray(), SnippetCrypto.open(sealed, context, SnippetCrypto.Keyring(key, salt)))

        // Holding the library key (every syncing device does) is not enough.
        assertFailsWith<KeyWrap.Failure.WrongKey> { unwrap(GitSyncRecovery.Kit.generate(dataset).secret()) }
        assertFailsWith<KeyWrap.Failure.WrongKey> { unwrap(opened.copyOf(16)) }
    }

    /**
     * Fixed bytes shared with `GitSyncVaultTests.swift` and `snippets-linux`
     * (`git_tests.rs`): every side must open this file and unwrap this key. Change them together.
     */
    @Test fun knownAnswerMatchesTheOtherPlatforms() {
        val key = ByteArray(32) { (0x80 + it).toByte() }
        val salt = ByteArray(32) { (0x40 + it).toByte() }
        val secret = ByteArray(16) { (0xa0 + it).toByte() }
        val identity = identity(key, salt, secret, nonces = WireFixtures.fixedNonce(ByteArray(12) { (0x10 + it).toByte() }))
        val file = GitSyncVault.seal(identity, material, dataset, WireFixtures.fixedNonce(ByteArray(12) { (0x20 + it).toByte() }))
        assertEquals(KNOWN_CODE, RecoveryKey.formatted(secret))
        assertEquals(KNOWN_WRAP, identity.wrapRecovery)
        assertEquals(KNOWN_FILE, file.decodeToString())

        val opened = GitSyncVault.open(KNOWN_FILE.toByteArray(), material, dataset)
        assertEquals(identity, opened)
        assertContentEquals(
            key, KeyWrap.unwrap(opened.wrapRecovery, RecoveryKey.decode(KNOWN_CODE), KeyWrap.Purpose.RECOVERY, opened.kid, salt),
        )
    }

    private companion object {
        const val KNOWN_CODE = "M2GT-58X4-MPKA-FA59-NANT-SBDE-NWJ"
        const val KNOWN_WRAP =
            "v1.EBESExQVFhcYGRob.qUF4uXZngBvzSRgme_SKaRQDkG-x67b2_sbB8MU6aK6jjnoZqp7TQGXxuoj-7Mf_Vz_Yw697Ajxzygx1" +
            "rVrF-Qy0RkQqGDiLVfEUNhedNvQr4o0l6Q_9hWxHiaxMkenw9HpreSqCE93FTxFr8siez0bnIPGvOCsVY8L7R_C2o7fEWIPVMRV1" +
            "cDmXepTFGsf4lp_Wi8yAe4z0o7SwO_sLbuVXooNbn_3VVHyYWsgr6wtdsJC5ZJu5o3BJlNInXj08zidXd8pPj6sJoF8XHX9Y9BDx" +
            "Z_XgUIkmK2DB_jyi7cIXTNJsEo0ApPvCQOrZTLYLgfRs7tia7CFlrLJrUHHluOjnQOHfRlRfZYN8y6MBqUU"
        const val KNOWN_CIPHERTEXT =
            "ICEiIyQlJicoKSorul4Dv23bwTOhvOYKTu1b+0rWFeE2UdslKKtfLiTwkw4Q/aNUqUeyELUg84tqzJwhiQQlOtY9MBswBrDtosF2" +
            "sCT2cE0McqvKBXTN9ppi/ZtjnlfXiG3yNd2DBGJHKMBCzoAf3Pipt/jhmrui2oUL6JFhWQR/tbcoC1kgdISIQO7tlMHMvClol2oP" +
            "GArvEFk+GhHYVhdoIuGG/kO9Vt29GSbUq6wFi7YBXf4uZPMOeQP6OZh5mNLcY8nKqqnGPibPYxjKHXQ14Pl++Yhwzq3T612lwlt6" +
            "hPHQSWnUChK9/8/W3SsYa+ulItytSDrG0rGWT01u8AdipQ9qG3OIlz3D/KlUJKrOhfgKpIGooirpC7+IhGqTisPc2koF9Lo3EC3W" +
            "FlHNXGj/cUHXHkYIrM3OvtwfY4fxpMqaWzDyy4nd8xGOQhRK9KCCvkbian9NMKi/doF8+Yq3sokaNyOz5ixd80mYT47c4v2Kg9d/" +
            "hURNrpDBgub2NbenZQsoyMvTmoelRgxST4VtNF8WAlkA9GRYDST6oXRrNkzqSo3tVMgkHIt8uxT5uZyYGksiiroicR3GbZ1qBd48" +
            "/waDrljrtld4LODOWlrrAs90TOTcKAqiyPWPEWLrsO1ASsFdpeuNVZpuwd3GH8q5ySIKqJe9rP5ISGb3LR/osq3EshxTrRwwBPGf" +
            "AJ9eEaGT85wpsiJfvd60bTh5VCAVnLNNCL47xkI/Drtv9PhBA4YDeCYS5BNUfGTGPYEs10IQhlnN9snawHg13t1hvxpO2ONSHVw1" +
            "s+7afsptDD9Jrb6XixZsJx0="
        const val KNOWN_FILE = "{\n  \"algorithm\" : \"snippets-git-vault-hkdf-sha256-aes256gcm-v1\",\n" +
            "  \"ciphertext\" : \"" + KNOWN_CIPHERTEXT + "\",\n" +
            "  \"datasetID\" : \"617a0001-0000-4000-8000-0000000000aa\",\n  \"schemaVersion\" : 1\n}\n"
    }
}
