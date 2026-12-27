import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

// Compiled into the apps and the test package. Not part of `snippets-cli`.

/// The file that gives one Android phone the keys of an iCloud library.
///
/// Apple devices get the keys through iCloud Keychain, which Android cannot read. So an
/// Apple device leaves this file in the user's own private database for ten minutes, and
/// shows the one-time code that opens it. Neither is of use without the other: the file is
/// sealed under the code's 128 random bits, and the code opens nothing but this file.
///
/// ```
/// code      = RecoveryKey.formatted(16 random bytes)
/// linkID    = random UUID, lower case
/// aad       = "snippets-icloud-link-v1" 00 linkID
/// key       = HKDF-SHA256(code bytes, salt "snippets-icloud-link-salt-v1", info aad)
/// plaintext = {"accountIdentity","library","schemaVersion","vault"}
/// file      = {"algorithm","ciphertext","linkID","schemaVersion"}
/// ```
///
/// Compact JSON, sorted keys, `/` unescaped, explicit nulls, no newline. The Android app
/// reads it with `core.icloud.ICloudLinkFile`; vector `I01-icloud-link` pins the bytes for
/// both sides, so neither can change alone.
///
/// A vault travels with two wraps that must not be confused. `keyWrap` is the vault key
/// under the one-time code. `wrapRecovery` is the user's own recovery wrap out of
/// `vault.json`, untouched, so that the recovery key the user saved also opens the phone's
/// vault. The phone never stores `keyWrap`; stored, the one-time code would become a
/// permanent key.
nonisolated enum ICloudLinkFile {
    static let algorithm = "snippets-icloud-link-hkdf-sha256-aes256gcm-v1"
    static let schemaVersion = 1
    static let maximumFileBytes = 8_192
    private static let identityByteCount = 32

    enum Failure: Error, Equatable, Sendable {
        /// Not a well-formed code: a typo.
        case invalidCode
        /// A well-formed code that does not open this file, or a file that was changed.
        case incorrectCode
        case invalidFile
        /// Written by a newer build.
        case unsupportedVersion
        /// Written on a device that uses another iCloud account.
        case otherAccount
        /// The keys handed to `seal` do not have the shape the phone accepts.
        case invalidContents
    }

    /// One code and the file it opens.
    struct Kit: Sendable, CustomStringConvertible, CustomReflectable {
        let linkID: UUID
        let secret: Data

        init(linkID: UUID = UUID(), secret: Data = RecoveryKey.generate()) {
            precondition(secret.count == RecoveryKey.byteCount)
            self.linkID = linkID
            self.secret = secret
        }

        /// `XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXX`.
        var code: String { (try? RecoveryKey.formatted(secret)) ?? "" }

        var description: String { "ICloudLinkFile.Kit(hidden)" }
        var customMirror: Mirror { Mirror(self, children: [:]) }
    }

    struct Vault: Equatable, Sendable {
        let kid: String
        /// base64url, unpadded, as in `VaultDocument.vaultSalt`.
        let vaultSalt: String
        let kdf: GitSyncVault.Identity.KDF
        /// The vault key under the one-time code (`KeyWrap`, purpose `recovery`).
        let keyWrap: String
        /// `vault.json`'s own recovery wrap, or nil when the vault has none.
        let wrapRecovery: String?

        fileprivate var isWellFormed: Bool {
            Self.isToken(kid, limit: 128)
                && SnippetCrypto.data(fromBase64URL: vaultSalt)?.count == SnippetCrypto.saltByteCount
                && Self.isToken(kdf.alg, limit: 64)
                && (1...100_000_000).contains(kdf.iterations)
                && Self.isToken(kdf.saltP, limit: 128)
                && SnippetCrypto.data(fromBase64URL: kdf.saltP) != nil
                && Self.isToken(keyWrap, limit: 1_024)
                && wrapRecovery.map { Self.isToken($0, limit: 1_024) } != false
                // Never the one-time wrap in the place the phone keeps.
                && wrapRecovery != keyWrap
        }

        /// Printable ASCII without quotes or backslashes: one JSON spelling everywhere.
        private static func isToken(_ text: String, limit: Int) -> Bool {
            let bytes = Array(text.utf8)
            return !bytes.isEmpty && bytes.count <= limit && bytes.allSatisfy {
                (0x21...0x7e).contains($0) && $0 != UInt8(ascii: "\"") && $0 != UInt8(ascii: "\\")
            }
        }
    }

    struct Contents: Equatable, Sendable, CustomStringConvertible, CustomReflectable {
        /// The account whose private database the file lies in.
        let account: SyncAccountIdentity
        /// `K_sync`: 32 bytes of key, 32 of salt.
        let material: Data
        /// Nil when secure snippets are not set up.
        let vault: Vault?

        var description: String { "ICloudLinkFile.Contents(hidden)" }
        var customMirror: Mirror { Mirror(self, children: [:]) }
    }

    // MARK: - Writing

    /// The file for `contents` under `kit`. Opened again before it is returned: what the
    /// phone could not read never leaves this device. `nonce` is a test seam.
    static func seal(_ contents: Contents, kit: Kit, nonce: AES.GCM.Nonce? = nil) throws -> Data {
        guard contents.account.data.count == identityByteCount,
              contents.vault?.isWellFormed != false,
              let library = try? LibraryKeyBootstrap.PortableKeyBundle(material: contents.material) else {
            throw Failure.invalidContents
        }
        let linkID = kit.linkID.uuidString.lowercased()
        let aad = associatedData(linkID)
        let plaintext = try encode(Payload(
            accountIdentity: contents.account.data.base64EncodedString(), library: library,
            schemaVersion: schemaVersion, vault: contents.vault.map(PayloadVault.init)))
        let sealed = try AES.GCM.seal(
            plaintext, using: key(secret: kit.secret, aad: aad), nonce: nonce, authenticating: aad)
        guard let combined = sealed.combined else { throw Failure.invalidContents }
        let file = try encode(File(
            algorithm: algorithm, ciphertext: combined.base64EncodedString(),
            linkID: linkID, schemaVersion: schemaVersion))
        guard file.count <= maximumFileBytes,
              (try? open(file, code: kit.code, signedIn: contents.account))?.contents == contents else {
            throw Failure.invalidContents
        }
        return file
    }

    // MARK: - Reading

    /// Checked in the phone's order: the code, the size, the version before the shape (a
    /// newer file must read as "update Snippets"), the shape, the seal, the account, then
    /// the keys. `libraryKey` is the vault key out of `keyWrap`.
    static func open(
        _ file: Data, code: String, signedIn: SyncAccountIdentity
    ) throws -> (contents: Contents, libraryKey: SymmetricKey?) {
        guard let secret = try? RecoveryKey.decode(code) else { throw Failure.invalidCode }
        guard file.count <= maximumFileBytes else { throw Failure.invalidFile }
        let outer = try decode(File.self, from: file)
        guard outer.algorithm == algorithm, isLinkID(outer.linkID),
              let combined = canonicalBase64(outer.ciphertext),
              let box = try? AES.GCM.SealedBox(combined: combined) else { throw Failure.invalidFile }

        let aad = associatedData(outer.linkID)
        guard let plaintext = try? AES.GCM.open(
            box, using: key(secret: secret, aad: aad), authenticating: aad) else {
            throw Failure.incorrectCode
        }
        let payload = try decode(Payload.self, from: plaintext)
        guard let identity = canonicalBase64(payload.accountIdentity),
              identity.count == identityByteCount else { throw Failure.invalidFile }
        let account = SyncAccountIdentity(identity)
        guard account == signedIn else { throw Failure.otherAccount }
        guard let library = try? LibraryKeyBootstrap.PortableKeyBundle(
            jsonData: encode(payload.library)) else { throw Failure.invalidFile }

        let vault = payload.vault?.vault
        var libraryKey: SymmetricKey?
        if let vault {
            guard vault.isWellFormed,
                  let salt = SnippetCrypto.data(fromBase64URL: vault.vaultSalt),
                  let key = try? KeyWrap.unwrap(
                    vault.keyWrap, under: secret, purpose: .recovery, kid: vault.kid, salt: salt) else {
                // The code has opened the file, so it is not the code that is wrong.
                throw Failure.invalidFile
            }
            libraryKey = key
        }
        return (Contents(account: account, material: library.material, vault: vault), libraryKey)
    }

    /// Which link a file belongs to, read without its code. Nil for anything that is not a
    /// file of this version.
    static func linkID(of file: Data) -> UUID? {
        guard file.count <= maximumFileBytes, let outer = try? decode(File.self, from: file),
              isLinkID(outer.linkID) else { return nil }
        return UUID(uuidString: outer.linkID)
    }

    // MARK: - Format

    private struct File: Codable {
        let algorithm: String
        let ciphertext: String
        let linkID: String
        let schemaVersion: Int
    }

    private struct Payload: Codable {
        let accountIdentity: String
        let library: LibraryKeyBootstrap.PortableKeyBundle
        let schemaVersion: Int
        let vault: PayloadVault?

        enum CodingKeys: String, CodingKey { case accountIdentity, library, schemaVersion, vault }

        // `encode` rather than `encodeIfPresent`: the phone insists on the explicit null.
        func encode(to encoder: any Encoder) throws {
            var values = encoder.container(keyedBy: CodingKeys.self)
            try values.encode(accountIdentity, forKey: .accountIdentity)
            try values.encode(library, forKey: .library)
            try values.encode(schemaVersion, forKey: .schemaVersion)
            try values.encode(vault, forKey: .vault)
        }
    }

    private struct PayloadVault: Codable {
        let kdf: GitSyncVault.Identity.KDF
        let keyWrap: String
        let kid: String
        let vaultSalt: String
        let wrapRecovery: String?

        enum CodingKeys: String, CodingKey { case kdf, keyWrap, kid, vaultSalt, wrapRecovery }

        init(_ vault: Vault) {
            kdf = vault.kdf
            keyWrap = vault.keyWrap
            kid = vault.kid
            vaultSalt = vault.vaultSalt
            wrapRecovery = vault.wrapRecovery
        }

        var vault: Vault {
            Vault(kid: kid, vaultSalt: vaultSalt, kdf: kdf, keyWrap: keyWrap, wrapRecovery: wrapRecovery)
        }

        func encode(to encoder: any Encoder) throws {
            var values = encoder.container(keyedBy: CodingKeys.self)
            try values.encode(kdf, forKey: .kdf)
            try values.encode(keyWrap, forKey: .keyWrap)
            try values.encode(kid, forKey: .kid)
            try values.encode(vaultSalt, forKey: .vaultSalt)
            try values.encode(wrapRecovery, forKey: .wrapRecovery)
        }
    }

    private static func encode(_ value: some Encodable) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return try encoder.encode(value)
    }

    /// Version, then shape. The shape is "exactly the bytes the writer produces": encoding
    /// the decoded value again has to give the input back, which refuses extra, missing and
    /// repeated keys, other spellings of a number and white space in one comparison.
    private static func decode<T: Codable>(_ type: T.Type, from data: Data) throws -> T {
        guard let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw Failure.invalidFile
        }
        if let version = object["schemaVersion"] as? Int, version > schemaVersion {
            throw Failure.unsupportedVersion
        }
        guard object["schemaVersion"] as? Int == schemaVersion,
              let value = try? JSONDecoder().decode(type, from: data),
              try encode(value) == data else { throw Failure.invalidFile }
        return value
    }

    private static func isLinkID(_ text: String) -> Bool {
        UUID(uuidString: text)?.uuidString.lowercased() == text
    }

    private static func canonicalBase64(_ text: String) -> Data? {
        guard let data = Data(base64Encoded: text), data.base64EncodedString() == text else { return nil }
        return data
    }

    private static func associatedData(_ linkID: String) -> Data {
        Data(["snippets-icloud-link-v1", linkID].joined(separator: "\0").utf8)
    }

    private static func key(secret: Data, aad: Data) -> SymmetricKey {
        HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: secret),
            salt: Data("snippets-icloud-link-salt-v1".utf8),
            info: aad,
            outputByteCount: 32)
    }
}
