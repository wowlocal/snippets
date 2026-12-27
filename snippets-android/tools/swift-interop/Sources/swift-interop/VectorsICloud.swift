import CloudKit
import CryptoKit
import Foundation
@testable import SnippetsCore

/// Vectors for the iCloud provider design (`docs/spec/05-icloud.md`).
///
/// The account identity and the record fields come from the shipping
/// `CloudKitRecordMapping.swift`, compiled unmodified. The link file has no shipping
/// implementation yet: this is its reference writer, built only from existing pieces
/// (`PortableKeyBundle`, `KeyWrap`, `RecoveryKey`, HKDF-SHA256, AES-256-GCM). The Apple
/// implementation must reproduce these bytes.
enum ICloudVectors {
    static let algorithm = "snippets-icloud-link-hkdf-sha256-aes256gcm-v1"

    struct KDF: Codable { let alg: String; let iterations: Int; let saltP: String }

    struct Vault: Codable {
        let kdf: KDF
        let keyWrap: String
        let kid: String
        let vaultSalt: String
        let wrapRecovery: String?

        enum CodingKeys: String, CodingKey { case kdf, keyWrap, kid, vaultSalt, wrapRecovery }

        // Explicit null: the reader checks the exact key set.
        func encode(to encoder: Encoder) throws {
            var values = encoder.container(keyedBy: CodingKeys.self)
            try values.encode(kdf, forKey: .kdf)
            try values.encode(keyWrap, forKey: .keyWrap)
            try values.encode(kid, forKey: .kid)
            try values.encode(vaultSalt, forKey: .vaultSalt)
            try values.encode(wrapRecovery, forKey: .wrapRecovery)
        }
    }

    struct Payload: Codable {
        let accountIdentity: String
        let library: LibraryKeyBootstrap.PortableKeyBundle
        let schemaVersion: Int
        let vault: Vault?

        enum CodingKeys: String, CodingKey { case accountIdentity, library, schemaVersion, vault }

        func encode(to encoder: Encoder) throws {
            var values = encoder.container(keyedBy: CodingKeys.self)
            try values.encode(accountIdentity, forKey: .accountIdentity)
            try values.encode(library, forKey: .library)
            try values.encode(schemaVersion, forKey: .schemaVersion)
            try values.encode(vault, forKey: .vault)
        }
    }

    struct File: Codable {
        let algorithm: String
        let ciphertext: String
        let linkID: String
        let schemaVersion: Int
    }

    static func json<T: Encodable>(_ value: T) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        return try encoder.encode(value)
    }

    static func identity(_ environment: CloudKitContainerEnvironment, _ user: String) -> SyncAccountIdentity {
        CloudKitAccountIdentity.derive(
            containerIdentifier: CloudKitSchema.containerIdentifier,
            databaseScope: .private,
            environment: environment,
            userRecordID: CKRecord.ID(recordName: user))
    }

    static func i1() throws -> VectorFile {
        var cases: [J] = []

        for (name, environment, user) in [
            ("identity-production", CloudKitContainerEnvironment.production, "_0123456789abcdef0123456789abcdef"),
            ("identity-development", .development, "_0123456789abcdef0123456789abcdef"),
            ("identity-other-user", .production, "_fedcba9876543210fedcba9876543210"),
        ] {
            cases.append(vcase(name, [
                ("kind", .str("account-identity")),
                ("container", .str(CloudKitSchema.containerIdentifier)),
                ("environment", .str(environment.rawValue)),
                ("userRecordName", .str(user)),
                ("identityHex", .hex(identity(environment, user).data)),
            ]))
        }

        let secret = Fixture.recoverySecret
        let userRecoveryKey = Data.filled(0x5a, 16)
        let kid = Fixture.kid
        let keyWrap = try KeyWrap.wrap(
            SymmetricKey(data: Fixture.libraryKey), under: secret, purpose: .recovery,
            kid: kid, salt: Fixture.vaultSalt, nonces: fixedNonce(0x41))
        let userWrap = try KeyWrap.wrap(
            SymmetricKey(data: Fixture.libraryKey), under: userRecoveryKey, purpose: .recovery,
            kid: kid, salt: Fixture.vaultSalt, nonces: fixedNonce(0x42))
        let kdf = KDF(
            alg: PassphraseKDF.algorithm, iterations: PassphraseKDF.iterations,
            saltP: SnippetCrypto.base64URL(Data.filled(0x33, 16)))
        let vaultSalt = SnippetCrypto.base64URL(Fixture.vaultSalt)
        let owner = identity(.production, "_0123456789abcdef0123456789abcdef")

        for (name, vault) in [
            ("link-with-vault", Vault(
                kdf: kdf, keyWrap: keyWrap, kid: kid, vaultSalt: vaultSalt, wrapRecovery: userWrap)),
            ("link-vault-without-recovery-key", Vault(
                kdf: kdf, keyWrap: keyWrap, kid: kid, vaultSalt: vaultSalt, wrapRecovery: nil)),
            ("link-without-vault", nil),
        ] as [(String, Vault?)] {
            let linkID = Fixture.uuidA
            let aad = Data(["snippets-icloud-link-v1", lower(linkID)].joined(separator: "\0").utf8)
            let key = HKDF<SHA256>.deriveKey(
                inputKeyMaterial: SymmetricKey(data: secret),
                salt: Data("snippets-icloud-link-salt-v1".utf8), info: aad, outputByteCount: 32)
            let plaintext = try json(Payload(
                accountIdentity: owner.data.base64EncodedString(),
                library: try LibraryKeyBootstrap.PortableKeyBundle(material: Fixture.syncMaterial),
                schemaVersion: 1, vault: vault))
            let nonce = Data.counting(from: 0x30, 12)
            let sealed = try AES.GCM.seal(
                plaintext, using: key, nonce: try AES.GCM.Nonce(data: nonce), authenticating: aad)
            guard let combined = sealed.combined else { throw InteropFailure("I01 combined") }
            let file = try json(File(
                algorithm: algorithm, ciphertext: combined.base64EncodedString(),
                linkID: lower(linkID), schemaVersion: 1))
            cases.append(vcase(name, [
                ("kind", .str("link-file")),
                ("code", .str(try RecoveryKey.formatted(secret))),
                ("secretHex", .hex(secret)),
                ("linkID", .str(lower(linkID))),
                ("nonceHex", .hex(nonce)),
                ("aadHex", .hex(aad)),
                ("keyHex", .hex(key.raw)),
                ("plaintext", utf8Text(plaintext)),
                ("file", utf8Text(file)),
                ("identityHex", .hex(owner.data)),
                ("materialHex", .hex(Fixture.syncMaterial)),
                ("libraryKeyHex", vault == nil ? .null : .hex(Fixture.libraryKey)),
                ("userRecoveryKeyHex", vault?.wrapRecovery == nil ? .null : .hex(userRecoveryKey)),
            ]))
        }

        // What the shipping mapper writes, and how its reader takes the INT64 a web
        // service client stores for `deleted`.
        let zone = CKRecordZone.ID(zoneName: CloudKitSchema.zoneName, ownerName: CKCurrentUserDefaultName)
        for deleted in [false, true] {
            let wire = WireRecord(id: Fixture.uuidB, rev: "fixture-rev", deleted: deleted, blob: Data("blob".utf8))
            let record = try CloudKitRecordMapping.makeRecord(from: wire, in: zone)
            let native = record[CloudKitSchema.Field.deleted]
            let web = CKRecord(recordType: CloudKitSchema.recordType, recordID: record.recordID)
            web[CloudKitSchema.Field.deleted] = NSNumber(value: Int64(deleted ? 1 : 0))
            let read = web[CloudKitSchema.Field.deleted] as? Bool
            try require(read == deleted, "I01: an INT64 deleted flag reads as Bool")
            cases.append(vcase(deleted ? "record-tombstone" : "record-live", [
                ("kind", .str("record-fields")),
                ("recordName", .str(record.recordID.recordName)),
                ("recordType", .str(record.recordType)),
                ("zoneName", .str(record.recordID.zoneID.zoneName)),
                ("fields", .strings(record.allKeys().sorted())),
                ("deletedIsNumber", .bool(native is NSNumber)),
                ("deletedAsInt64", .int((native as? NSNumber)?.int64Value ?? -1)),
                ("webInt64ReadsAs", .bool(read ?? !deleted)),
            ]))
        }

        return VectorFile(
            name: "I01-icloud-link",
            pins: "CloudKitAccountIdentity.derive and CloudKitRecordMapping.makeRecord (shipping code); the link file of docs/spec/05-icloud.md §7 (reference writer)",
            notes: ["The link file is a design: no Apple build writes it yet. Its account identity is the shipping derivation."],
            cases: cases)
    }
}
