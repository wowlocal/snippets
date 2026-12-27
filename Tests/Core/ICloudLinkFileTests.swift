import CryptoKit
import Foundation
import Testing

@testable import SnippetsCore

/// The file an Android phone is linked with. `Tests/Vectors/I01-icloud-link.json` is the
/// Android app's own test vector (`core/src/test/resources/vectors/swift/sealed`), which its
/// reader opens: writing the same bytes is what makes the two sides one format.
@Suite("iCloud link file")
struct ICloudLinkFileTests {
    private struct Vector: Decodable {
        let name: String
        let kind: String
        let code: String?
        let secretHex: String?
        let linkID: String?
        let nonceHex: String?
        let plaintext: String?
        let file: String?
        let identityHex: String?
        let materialHex: String?
        let libraryKeyHex: String?
        let userRecoveryKeyHex: String?
    }

    private static func vectorURL() throws -> URL {
        var url = URL(fileURLWithPath: #filePath).resolvingSymlinksInPath()
        while !FileManager.default.fileExists(atPath: url.appendingPathComponent("AGENTS.md").path) {
            let parent = url.deletingLastPathComponent()
            guard parent.path != url.path else { throw CocoaError(.fileNoSuchFile) }
            url = parent
        }
        return url.appendingPathComponent("Tests/Vectors/I01-icloud-link.json")
    }

    private static func vectors() throws -> [Vector] {
        struct File: Decodable { let cases: [Vector] }
        return try JSONDecoder().decode(File.self, from: Data(contentsOf: vectorURL()))
            .cases.filter { $0.kind == "link-file" }
    }

    private static func bytes(_ hex: String?) throws -> Data {
        let hex = try #require(hex)
        var data = Data()
        var index = hex.startIndex
        while index < hex.endIndex {
            let next = hex.index(index, offsetBy: 2)
            data.append(try #require(UInt8(hex[index..<next], radix: 16)))
            index = next
        }
        return data
    }

    private static func hex(_ data: some Sequence<UInt8>) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    private struct Sample {
        let kit: ICloudLinkFile.Kit
        let libraryKey: SymmetricKey
        let contents: ICloudLinkFile.Contents
        let userRecoveryKey: Data
    }

    /// Random keys throughout, as the app has them.
    private static func sample(
        vault: Bool = true, userWrap: Bool = true, linkID: UUID = UUID()
    ) throws -> Sample {
        let kit = ICloudLinkFile.Kit(linkID: linkID)
        let key = SymmetricKey(size: .bits256)
        let salt = SnippetCrypto.randomBytes(32)
        let recovery = RecoveryKey.generate()
        let kid = "k-0123456789ab"
        let value = vault ? ICloudLinkFile.Vault(
            kid: kid, vaultSalt: SnippetCrypto.base64URL(salt),
            kdf: .init(alg: PassphraseKDF.algorithm, iterations: PassphraseKDF.iterations,
                       saltP: SnippetCrypto.base64URL(SnippetCrypto.randomBytes(16))),
            keyWrap: try KeyWrap.wrap(key, under: kit.secret, purpose: .recovery, kid: kid, salt: salt),
            wrapRecovery: userWrap
                ? try KeyWrap.wrap(key, under: recovery, purpose: .recovery, kid: kid, salt: salt) : nil) : nil
        return Sample(
            kit: kit, libraryKey: key,
            contents: .init(
                account: SyncAccountIdentity(SnippetCrypto.randomBytes(32)),
                material: SnippetCrypto.randomBytes(64), vault: value),
            userRecoveryKey: recovery)
    }

    /// `plaintext` sealed as the writer does it, whatever it says.
    private static func sealed(_ plaintext: String, _ kit: ICloudLinkFile.Kit) throws -> Data {
        let id = kit.linkID.uuidString.lowercased()
        let aad = Data("snippets-icloud-link-v1\u{0}\(id)".utf8)
        let key = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: kit.secret),
            salt: Data("snippets-icloud-link-salt-v1".utf8), info: aad, outputByteCount: 32)
        let combined = try #require(try AES.GCM.seal(Data(plaintext.utf8), using: key, authenticating: aad).combined)
        return Data(("{\"algorithm\":\"\(ICloudLinkFile.algorithm)\",\"ciphertext\":\""
            + "\(combined.base64EncodedString())\",\"linkID\":\"\(id)\",\"schemaVersion\":1}").utf8)
    }

    // MARK: - The vector

    @Test func theVectorsOpenAndAreWrittenByteForByte() throws {
        let vectors = try Self.vectors()
        #expect(vectors.map(\.name) == ["link-with-vault", "link-vault-without-recovery-key", "link-without-vault"])
        for vector in vectors {
            let file = Data(try #require(vector.file).utf8)
            let account = SyncAccountIdentity(try Self.bytes(vector.identityHex))
            let code = try #require(vector.code)
            let opened = try ICloudLinkFile.open(file, code: code, signedIn: account)
            #expect(opened.contents.material == (try Self.bytes(vector.materialHex)))
            #expect(opened.contents.account == account)
            #expect(opened.libraryKey.map { Self.hex($0.withUnsafeBytes { Data($0) }) } == vector.libraryKeyHex)
            #expect((opened.contents.vault == nil) == (vector.libraryKeyHex == nil))
            #expect((opened.contents.vault?.wrapRecovery == nil) == (vector.userRecoveryKeyHex == nil))

            let kit = ICloudLinkFile.Kit(
                linkID: try #require(vector.linkID.flatMap { UUID(uuidString: $0) }),
                secret: try Self.bytes(vector.secretHex))
            #expect(kit.code == code)
            let nonce = try AES.GCM.Nonce(data: try Self.bytes(vector.nonceHex))
            #expect(try ICloudLinkFile.seal(opened.contents, kit: kit, nonce: nonce) == file, "\(vector.name)")
            #expect(ICloudLinkFile.linkID(of: file) == kit.linkID)
        }
    }

    // MARK: - Round trips

    @Test func theUsersOwnRecoveryWrapTravelsAndTheOneTimeCodeOpensOnlyTheOther() throws {
        let sample = try Self.sample()
        let file = try ICloudLinkFile.seal(sample.contents, kit: sample.kit)
        #expect(file.count < ICloudLinkFile.maximumFileBytes / 4)
        let opened = try ICloudLinkFile.open(file, code: sample.kit.code.lowercased(), signedIn: sample.contents.account)
        #expect(opened.contents == sample.contents)
        #expect(opened.libraryKey == sample.libraryKey)
        let vault = try #require(opened.contents.vault)
        let salt = try #require(SnippetCrypto.data(fromBase64URL: vault.vaultSalt))
        let kept = try #require(vault.wrapRecovery)
        #expect(try KeyWrap.unwrap(
            kept, under: sample.userRecoveryKey, purpose: .recovery, kid: vault.kid, salt: salt) == sample.libraryKey)
        #expect(throws: KeyWrap.Failure.wrongKey(.recovery)) {
            try KeyWrap.unwrap(kept, under: sample.kit.secret, purpose: .recovery, kid: vault.kid, salt: salt)
        }
    }

    @Test func withoutAVaultTheFileSaysNullAndWithoutARecoveryKeyToo() throws {
        let none = try Self.sample(vault: false)
        #expect(try ICloudLinkFile.open(
            ICloudLinkFile.seal(none.contents, kit: none.kit), code: none.kit.code,
            signedIn: none.contents.account).libraryKey == nil)
        let bare = try Self.sample(userWrap: false)
        let opened = try ICloudLinkFile.open(
            ICloudLinkFile.seal(bare.contents, kit: bare.kit), code: bare.kit.code, signedIn: bare.contents.account)
        #expect(opened.contents.vault?.wrapRecovery == nil && opened.libraryKey == bare.libraryKey)
    }

    @Test func everyFileHasItsOwnSecretLinkAndNonce() throws {
        let sample = try Self.sample(vault: false)
        #expect(try ICloudLinkFile.seal(sample.contents, kit: sample.kit)
            != ICloudLinkFile.seal(sample.contents, kit: sample.kit))
        let kits = (0..<20).map { _ in ICloudLinkFile.Kit() }
        #expect(Set(kits.map(\.secret)).count == 20 && Set(kits.map(\.linkID)).count == 20)
    }

    // MARK: - What the writer refuses

    @Test func contentsThePhoneWouldRefuseAreNeverWritten() throws {
        let sample = try Self.sample()
        let good = try #require(sample.contents.vault)
        func refused(_ contents: ICloudLinkFile.Contents, _ what: String) {
            #expect(throws: ICloudLinkFile.Failure.invalidContents, "\(what)") {
                try ICloudLinkFile.seal(contents, kit: sample.kit)
            }
        }
        func with(
            kid: String? = nil, salt: String? = nil, iterations: Int? = nil, saltP: String? = nil,
            keyWrap: String? = nil, wrapRecovery: String?? = nil
        ) -> ICloudLinkFile.Contents {
            .init(account: sample.contents.account, material: sample.contents.material, vault: .init(
                kid: kid ?? good.kid, vaultSalt: salt ?? good.vaultSalt,
                kdf: .init(alg: good.kdf.alg, iterations: iterations ?? good.kdf.iterations, saltP: saltP ?? good.kdf.saltP),
                keyWrap: keyWrap ?? good.keyWrap, wrapRecovery: wrapRecovery ?? good.wrapRecovery))
        }
        refused(.init(account: sample.contents.account, material: Data(count: 63), vault: nil), "short key")
        refused(.init(account: SyncAccountIdentity(Data(count: 31)), material: sample.contents.material, vault: nil), "short identity")
        refused(with(kid: "k-other"), "a wrap of another vault")
        refused(with(kid: "k\n"), "unprintable")
        refused(with(kid: String(repeating: "k", count: 129)), "long id")
        refused(with(salt: SnippetCrypto.base64URL(Data(count: 16))), "short salt")
        refused(with(iterations: 0), "no iterations")
        refused(with(saltP: ""), "no KDF salt")
        refused(with(wrapRecovery: String(repeating: "x", count: 1_025)), "long wrap")
        refused(with(wrapRecovery: good.keyWrap), "the one-time wrap where the phone keeps it")
        // A wrap under some other code: the phone could open the file and not the vault.
        let salt = try #require(SnippetCrypto.data(fromBase64URL: good.vaultSalt))
        refused(with(keyWrap: try KeyWrap.wrap(
            sample.libraryKey, under: RecoveryKey.generate(), purpose: .recovery, kid: good.kid, salt: salt)), "another code's wrap")
        _ = try ICloudLinkFile.seal(with(), kit: sample.kit)
    }

    // MARK: - What the reader refuses

    @Test func typosOtherCodesOtherAccountsAndChangesAreToldApart() throws {
        let sample = try Self.sample(linkID: UUID(uuidString: "11111111-2222-4333-8444-555555555555")!)
        let file = try ICloudLinkFile.seal(sample.contents, kit: sample.kit)
        let text = String(decoding: file, as: UTF8.self)
        func expect(
            _ failure: ICloudLinkFile.Failure, _ changed: String, code: String? = nil,
            account: SyncAccountIdentity? = nil
        ) {
            #expect(throws: failure, "\(changed.prefix(50))") {
                try ICloudLinkFile.open(
                    Data(changed.utf8), code: code ?? sample.kit.code, signedIn: account ?? sample.contents.account)
            }
        }
        expect(.invalidCode, text, code: "M2GT")
        expect(.invalidCode, text, code: "M2GT-58X4-MPKA-FA59-NANT-SBDE-NWK")
        expect(.incorrectCode, text, code: ICloudLinkFile.Kit().code)
        expect(.otherAccount, text, account: SyncAccountIdentity(Data(repeating: 7, count: 32)))
        expect(.incorrectCode, text.replacingOccurrences(of: "11111111-2222", with: "11111111-2223"))
        expect(.unsupportedVersion, text.replacingOccurrences(of: "\"schemaVersion\":1", with: "\"schemaVersion\":2"))
        expect(.unsupportedVersion, "{\"schemaVersion\":2,\"somethingNew\":true}")
        for damaged in [
            "", "{", "[]", "null", String(text.dropLast()), text + "\n", text + String(repeating: " ", count: 8_192),
            text.replacingOccurrences(of: "\"schemaVersion\":1", with: "\"schemaVersion\":0"),
            text.replacingOccurrences(of: "\"schemaVersion\":1", with: "\"schemaVersion\":1.0"),
            text.replacingOccurrences(of: "\"schemaVersion\":1", with: "\"schemaVersion\":\"1\""),
            text.replacingOccurrences(of: "\"schemaVersion\":1", with: "\"schemaVersion\":true"),
            text.replacingOccurrences(of: "{\"algorithm\"", with: "{\"a\":1,\"algorithm\""),
            text.replacingOccurrences(of: "gcm-v1", with: "gcm-v0"),
            text.replacingOccurrences(of: "\"linkID\":\"1", with: "\"linkID\":\"A"),
            text.replacingOccurrences(of: "\"ciphertext\":\"", with: "\"ciphertext\":\"!"),
        ] { expect(.invalidFile, damaged) }
        let start = try #require(text.range(of: "\"ciphertext\":\"")).upperBound
        for offset in [0, 20, 400] {
            let index = text.index(start, offsetBy: offset)
            expect(.incorrectCode, text.replacingCharacters(in: index...index, with: text[index] == "A" ? "B" : "A"))
        }
    }

    @Test func whatIsInsideIsCheckedToo() throws {
        let vector = try #require(try Self.vectors().first)
        let kit = ICloudLinkFile.Kit(secret: try Self.bytes(vector.secretHex))
        let account = SyncAccountIdentity(try Self.bytes(vector.identityHex))
        let plaintext = try #require(vector.plaintext)
        func open(_ text: String) throws {
            _ = try ICloudLinkFile.open(try Self.sealed(text, kit), code: kit.code, signedIn: account)
        }
        try open(plaintext)
        #expect(throws: ICloudLinkFile.Failure.unsupportedVersion) {
            try open(plaintext.replacingOccurrences(of: "},\"schemaVersion\":1,\"vault\"", with: "},\"schemaVersion\":2,\"vault\""))
        }
        for (old, new) in [
            ("{\"accountIdentity\"", "{\"a\":1,\"accountIdentity\""), ("sync-v1", "sync-v2"), ("\"kid\":\"k", "\"kid\":\"x"),
            ("\"iterations\":600000", "\"iterations\":0"), ("\"iterations\":600000", "\"iterations\":600000.5"),
            ("\"wrapRecovery\":\"", "\"x\":\"\",\"wrapRecovery\":\""), ("\"vaultSalt\":\"", "\"vaultSalt\":\"="),
        ] {
            let changed = plaintext.replacingOccurrences(of: old, with: new)
            #expect(changed != plaintext, "\(old)")
            #expect(throws: ICloudLinkFile.Failure.invalidFile, "\(new)") { try open(changed) }
        }
    }

    @Test func nothingSecretIsPrinted() throws {
        let sample = try Self.sample()
        for text in ["\(sample.kit)", "\(sample.contents)", String(reflecting: sample.kit), String(reflecting: sample.contents)] {
            #expect(!text.contains(sample.kit.code) && !text.contains("k-0123456789ab") && !text.contains("bytes"))
        }
        var dumped = ""
        dump(sample.kit, to: &dumped)
        dump(sample.contents, to: &dumped)
        #expect(!dumped.contains("bytes") && !dumped.contains("k-0123456789ab"))
    }

    // MARK: - For the Kotlin reader

    /// Writes a copy of vector I01 whose three files come from `ICloudLinkFile.seal` itself,
    /// with random keys, code and nonce. Put in the place of I01, the Android app's own tests
    /// open it. Only on request: `SNIPPETS_LINK_VECTOR_OUT=<file>`.
    @Test(.enabled(if: ProcessInfo.processInfo.environment["SNIPPETS_LINK_VECTOR_OUT"] != nil))
    func writeVectorForTheKotlinReader() throws {
        let out = URL(fileURLWithPath: try #require(ProcessInfo.processInfo.environment["SNIPPETS_LINK_VECTOR_OUT"]))
        var root = try #require(try JSONSerialization.jsonObject(
            with: Data(contentsOf: try Self.vectorURL())) as? [String: Any])
        var cases = try #require(root["cases"] as? [[String: Any]])
        for index in cases.indices where cases[index]["kind"] as? String == "link-file" {
            let old = cases[index]
            let linkID = try #require((old["linkID"] as? String).flatMap { UUID(uuidString: $0) })
            let fresh = try Self.sample(
                vault: !(old["libraryKeyHex"] is NSNull), userWrap: !(old["userRecoveryKeyHex"] is NSNull), linkID: linkID)
            // The account of the vector: the tests compare it with a signed-in one.
            let contents = ICloudLinkFile.Contents(
                account: SyncAccountIdentity(try Self.bytes(old["identityHex"] as? String)),
                material: fresh.contents.material, vault: fresh.contents.vault)
            let file = try ICloudLinkFile.seal(contents, kit: fresh.kit)
            let aad = Data("snippets-icloud-link-v1\u{0}\(linkID.uuidString.lowercased())".utf8)
            let key = HKDF<SHA256>.deriveKey(
                inputKeyMaterial: SymmetricKey(data: fresh.kit.secret),
                salt: Data("snippets-icloud-link-salt-v1".utf8), info: aad, outputByteCount: 32)
            let outer = try #require(try JSONSerialization.jsonObject(with: file) as? [String: Any])
            let combined = try #require((outer["ciphertext"] as? String).flatMap { Data(base64Encoded: $0) })
            let plaintext = try AES.GCM.open(.init(combined: combined), using: key, authenticating: aad)
            cases[index]["code"] = fresh.kit.code
            cases[index]["secretHex"] = Self.hex(fresh.kit.secret)
            cases[index]["nonceHex"] = Self.hex(combined.prefix(12))
            cases[index]["keyHex"] = Self.hex(key.withUnsafeBytes { Data($0) })
            cases[index]["plaintext"] = String(decoding: plaintext, as: UTF8.self)
            cases[index]["file"] = String(decoding: file, as: UTF8.self)
            cases[index]["materialHex"] = Self.hex(contents.material)
            if contents.vault != nil {
                cases[index]["libraryKeyHex"] = Self.hex(fresh.libraryKey.withUnsafeBytes { Data($0) })
            }
            if contents.vault?.wrapRecovery != nil {
                cases[index]["userRecoveryKeyHex"] = Self.hex(fresh.userRecoveryKey)
            }
        }
        root["cases"] = cases
        try JSONSerialization.data(withJSONObject: root, options: [.sortedKeys, .prettyPrinted, .withoutEscapingSlashes])
            .write(to: out)
    }
}
