package com.khm.snippets.core.vault

import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.SnippetCrypto

/** What identifies a vault, and what its `vault.json` keeps besides the records. */
data class VaultScope(
    val kid: String,
    /** base64url, unpadded, as in [VaultDocument.vaultSalt]. */
    val vaultSalt: String,
    val kdf: VaultKdfParameters,
    /** The vault key under the recovery key the user keeps, or `null` when there is none. */
    val wrapRecovery: String?,
) {
    val vaultSaltBytes: ByteArray? get() = Base64Url.decode(vaultSalt)

    /**
     * The shape every writer produces. A reader refuses anything else, so that a file from
     * elsewhere can never smuggle an oversized or unprintable value into `vault.json`.
     */
    val isWellFormed: Boolean
        get() = isToken(kid, 128) &&
            vaultSaltBytes?.size == SnippetCrypto.SALT_BYTE_COUNT &&
            isToken(kdf.alg, 64) &&
            kdf.iterations in 1L..100_000_000L &&
            isToken(kdf.saltP, 128) && Base64Url.decode(kdf.saltP) != null &&
            (wrapRecovery == null || isToken(wrapRecovery, 1_024))

    /** Printable ASCII without quotes or backslashes, which has one JSON spelling in every encoder. */
    private fun isToken(text: String, limit: Int): Boolean =
        text.length in 1..limit && text.all { it in '\u0021'..'\u007e' && it != '"' && it != '\\' }

    override fun toString(): String = "VaultScope(redacted)"
}

/**
 * The vault of an iCloud library, as an Apple device hands it to a phone that is being linked
 * (`docs/spec/05-icloud.md` §7): its scope and its key.
 *
 * Unlike [LibraryVaultIdentity] it carries the key itself and not a wrap of it. The wrap in
 * the link file is under a code that is used once; stored in `vault.json` it would turn that
 * code into a permanent key, and the recovery key the user saved would not open the vault.
 *
 * Copies [libraryKey]. [close] wipes the copy.
 */
class LinkedVault(val scope: VaultScope, libraryKey: ByteArray) : AutoCloseable {

    init {
        require(libraryKey.size == SnippetCrypto.KEY_BYTE_COUNT) { "a vault key is ${SnippetCrypto.KEY_BYTE_COUNT} bytes" }
    }

    private val key = libraryKey.copyOf()

    /** A copy the caller wipes. */
    fun libraryKey(): ByteArray = key.copyOf()

    override fun close() = key.fill(0)

    override fun toString(): String = "LinkedVault(redacted)"
}
