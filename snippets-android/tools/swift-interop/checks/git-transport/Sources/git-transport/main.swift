import CryptoKit
import Foundation
@testable import SnippetsCore

// Reads one JSON command per line on stdin and answers each with one JSON object on
// stdout, until the input ends. `{"error": "<Type>.<case>…"}` is an answer like any other.
//
//   git-transport            drives GitSyncTransport devices
//   git-transport codec      answers codec questions (manifest, record file, Markdown file)
//
// Everything it is given is fictional test data in temporary directories; it opens no
// Keychain and no support directory.

typealias JSON = [String: Any]

struct Usage: Error { let text: String }

extension Dictionary where Key == String, Value == Any {
    func text(_ key: String) throws -> String {
        guard let value = self[key] as? String else { throw Usage(text: "missing \(key)") }
        return value
    }
    func data(_ key: String) throws -> Data {
        guard let value = Data(base64Encoded: try text(key)) else { throw Usage(text: "bad base64 in \(key)") }
        return value
    }
    func uuid(_ key: String) throws -> UUID {
        guard let value = UUID(uuidString: try text(key)) else { throw Usage(text: "bad UUID in \(key)") }
        return value
    }
    func mode() throws -> GitLibraryMode {
        guard let mode = GitLibraryMode(rawValue: try text("mode")) else { throw Usage(text: "bad mode") }
        return mode
    }
    func files() throws -> [String: Data] {
        var files: [String: Data] = [:]
        for (path, value) in self["files"] as? [String: String] ?? [:] { files[path] = Data(base64Encoded: value) }
        return files
    }
}

func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }
func text(_ version: SyncRecordVersion?) -> Any {
    version.map { String(decoding: $0.data, as: UTF8.self) } ?? NSNull()
}
func version(_ value: Any?) -> SyncRecordVersion? { (value as? String).map { SyncRecordVersion(Data($0.utf8)) } }

/// One device: a transport and the library key it seals with.
struct Device {
    let transport: GitSyncTransport
    let sealer: SnippetCryptoSealer

    init(_ command: JSON) throws {
        let material = try command.data("material")
        sealer = SnippetCryptoSealer(
            keyring: SnippetCrypto.Keyring(
                libraryKey: SymmetricKey(data: material.prefix(32)), salt: Data(material.suffix(32))),
            scopeID: "sync-v1")
        let mode = try command.mode()
        transport = GitSyncTransport(configuration: .init(
            remote: try GitRemote(
                url: URL(string: try command.text("url"))!, branch: "main", username: try command.text("username"),
                password: try command.text("password"), allowsInsecureLoopback: true),
            cacheDirectory: URL(fileURLWithPath: try command.text("cache"), isDirectory: true),
            expectedDatasetID: (command["expectedDataset"] as? String).flatMap(UUID.init(uuidString:)),
            plainText: mode == .plainText ? GitPlainCodec(sealer: sealer) : nil,
            expectedMode: mode))
    }

    /// A record as the other side compares it: the transport's fields and the opened envelope.
    func describe(_ record: WireRecord) -> JSON {
        let envelope = try? WireCodec.open(record, using: sealer).canonicalData()
        return [
            "id": record.id.uuidString.lowercased(), "rev": record.rev, "deleted": record.deleted,
            "blob": record.blob.base64EncodedString(), "version": text(record.recordVersion),
            "envelope": envelope.map { String(decoding: $0, as: UTF8.self) } ?? NSNull(),
        ]
    }

    func run(_ command: JSON) async throws -> JSON {
        switch try command.text("do") {
        case "inspect":
            switch try await transport.inspectRepository() {
            case .empty: return ["state": "empty"]
            case .foreign: return ["state": "foreign"]
            case .library(let id, let mode):
                return ["state": "library", "dataset": id.uuidString.lowercased(), "mode": mode.rawValue]
            }
        case "initialize":
            let id = try await transport.initializeRepository(
                datasetID: try command.uuid("dataset"), files: try command.files(), mode: try command.mode())
            return ["dataset": id.uuidString.lowercased()]
        case "preflight":
            let scope = try await transport.preflightScope()
            return ["identity": hex(scope.identity!.data), "datasetIdentity": hex(scope.datasetIdentity!.data)]
        case "fetch":
            let fetch = try await transport.fetchChanges(since: (command["cursor"] as? String).map { SyncCursor($0) })
            return [
                "cursor": fetch.cursor?.rawValue ?? NSNull(), "isFullResync": fetch.isFullResync,
                "records": fetch.records.map(describe),
            ]
        case "submit":
            let records = try (command["records"] as? [JSON] ?? []).map { item -> WireRecord in
                var record = try WireCodec.seal(
                    try SyncEnvelope.parse(Data(try item.text("envelope").utf8)), using: sealer)
                record.recordVersion = version(item["version"])
                return record
            }
            let submission = try await transport.submit(records, at: nil)
            return [
                "cursor": submission.cursor?.rawValue ?? NSNull(),
                "results": submission.results.map { result -> JSON in
                    switch result.outcome {
                    case .accepted(let rev, let version): return ["accepted": rev, "version": text(version)]
                    case .rejected(.conflict(let remote)): return ["conflict": remote.map(describe) ?? NSNull()]
                    case .rejected(let rejection): return ["rejected": "\(rejection)"]
                    }
                },
            ]
        case "readFile":
            return ["content": try await transport.readFile(try command.text("path"))?.base64EncodedString() ?? NSNull()]
        case "writeFiles":
            try await transport.writeFiles(try command.files(), message: try command.text("message"))
            return [:]
        case "replaceLibrary":
            try await transport.replaceLibrary(
                try command.uuid("dataset"), with: try command.uuid("newDataset"), files: try command.files(),
                mode: try command.mode(),
                expectedHead: (command["expectedHead"] as? String).flatMap { GitObjectID(hex: $0) })
            return [:]
        case "shutdown":
            await transport.shutdown()
            return [:]
        default: throw Usage(text: "unknown command")
        }
    }
}

/// The key files, with the randomness of the shipping code.
func keyFiles(_ command: JSON) throws -> JSON {
    let dataset = try command.uuid("dataset")
    switch try command.text("do") {
    case "sealRecovery":
        let kit = GitSyncRecovery.Kit(datasetID: dataset)
        let file = try GitSyncRecovery.seal(material: try command.data("material"), kit: kit)
        return ["file": file.base64EncodedString(), "code": kit.code]
    case "openRecovery":
        let kit = try GitSyncRecovery.Kit(code: try command.text("code"), datasetID: dataset)
        return ["material": try GitSyncRecovery.open(try command.data("file"), kit: kit).base64EncodedString()]
    case "sealVault":
        let kit = try GitSyncRecovery.Kit(code: try command.text("code"), datasetID: dataset)
        let vault = SnippetCrypto.Keyring.generate()
        let kid = "k-swift-fixture"
        let identity = GitSyncVault.Identity(
            kid: kid, vaultSalt: SnippetCrypto.base64URL(vault.salt),
            kdf: .init(alg: PassphraseKDF.algorithm, iterations: PassphraseKDF.iterations, saltP: "AAECAwQFBgcICQoLDA0ODw"),
            wrapRecovery: try KeyWrap.wrap(
                vault.libraryKey, under: kit.secret, purpose: .recovery, kid: kid, salt: vault.salt))
        let file = try GitSyncVault.seal(identity, material: try command.data("material"), datasetID: dataset)
        return ["file": file.base64EncodedString(), "kid": kid,
                "vaultKey": vault.libraryKey.withUnsafeBytes { Data($0) }.base64EncodedString()]
    case "openVault":
        let kit = try GitSyncRecovery.Kit(code: try command.text("code"), datasetID: dataset)
        let identity = try GitSyncVault.open(
            try command.data("file"), material: try command.data("material"), datasetID: dataset)
        let key = try KeyWrap.unwrap(
            identity.wrapRecovery, under: kit.secret, purpose: .recovery, kid: identity.kid, salt: identity.vaultSaltBytes!)
        return ["kid": identity.kid, "vaultSalt": identity.vaultSalt,
                "vaultKey": key.withUnsafeBytes { Data($0) }.base64EncodedString()]
    default: throw Usage(text: "unknown command")
    }
}

/// One secure snippet body under a vault key, as `SecureSnippetStore` seals and opens it.
func secureBody(_ command: JSON) throws -> JSON {
    let keyring = SnippetCrypto.Keyring(
        libraryKey: SymmetricKey(data: try command.data("vaultKey")),
        salt: SnippetCrypto.data(fromBase64URL: try command.text("vaultSalt"))!)
    let context = SnippetCrypto.RecordContext(scopeID: try command.text("kid"), recordID: try command.uuid("id"))
    if let body = command["body"] as? String {
        return ["sealed": try SnippetCrypto.seal(Data(body.utf8), for: context, keyring: keyring),
                "hash": SnippetCrypto.contentHash(of: Data(body.utf8), keyring: keyring)]
    }
    let opened = try SnippetCrypto.open(try command.text("sealed"), for: context, keyring: keyring)
    return ["body": String(decoding: opened, as: UTF8.self)]
}

func codec(_ command: JSON) throws -> JSON {
    let data = try command.data("file")
    switch try command.text("do") {
    case "manifest":
        let manifest = try GitSyncManifest.decode(data)
        return ["ok": "\(manifest.datasetID.uuidString.lowercased()) \(manifest.mode.rawValue) \(manifest.schemaVersion)"]
    case "record":
        let record = try GitRecordFile.decode(data, id: try command.uuid("id"), version: SyncRecordVersion(Data()))
        return ["ok": "\(record.deleted) \(record.blob.base64EncodedString()) \(Data(record.rev.utf8).base64EncodedString())"]
    case "markdown":
        let path = try command.text("path")
        let assigned = (command["assigned"] as? String).flatMap(UUID.init(uuidString:))
        var answer: JSON = ["declared": GitPlainSnippetFile.declaredID(data, path: path).uuidString.lowercased()]
        do {
            let (envelope, edited) = try GitPlainSnippetFile.read(data, path: path, assigning: assigned)
            answer["ok"] = String(decoding: try envelope.canonicalData(), as: UTF8.self)
            answer["edited"] = edited
            answer["rendered"] = (try? GitPlainSnippetFile.render(envelope))?.base64EncodedString() ?? NSNull()
        } catch {
            answer["error"] = error as? GitPlainSnippetFile.Failure == .tooNew ? "tooNew" : "unreadable"
        }
        return answer
    case "recovery":
        let kit = try GitSyncRecovery.Kit(code: try command.text("code"), datasetID: try command.uuid("dataset"))
        return ["ok": try GitSyncRecovery.open(data, kit: kit).base64EncodedString()]
    case "vault":
        let identity = try GitSyncVault.open(data, material: try command.data("material"), datasetID: try command.uuid("dataset"))
        return ["ok": identity.kid]
    default: throw Usage(text: "unknown command")
    }
}

func answer(_ value: JSON) {
    var data = try! JSONSerialization.data(withJSONObject: value, options: [.sortedKeys, .withoutEscapingSlashes])
    data.append(UInt8(ascii: "\n"))
    FileHandle.standardOutput.write(data)
}

var devices: [String: Device] = [:]
let isCodec = CommandLine.arguments.dropFirst().first == "codec"
while let line = readLine(strippingNewline: true) {
    do {
        guard let command = try JSONSerialization.jsonObject(with: Data(line.utf8)) as? JSON else {
            throw Usage(text: "not an object")
        }
        if isCodec {
            answer(try codec(command))
        } else if let name = command["device"] as? String {
            if try command.text("do") == "open" {
                devices[name] = try Device(command)
                answer([:])
            } else if let device = devices[name] {
                answer(try await device.run(command))
            } else {
                throw Usage(text: "no such device")
            }
        } else if try command.text("do") == "secureBody" {
            answer(try secureBody(command))
        } else {
            answer(try keyFiles(command))
        }
    } catch {
        answer(["error": "\(error)"])
    }
}
