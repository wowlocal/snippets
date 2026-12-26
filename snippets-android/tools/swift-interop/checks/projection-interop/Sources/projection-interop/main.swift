import Foundation
@testable import SnippetsCore

// projection-interop <work directory>
//
// Reads one JSON object per line and answers each with one line; see `handle`. An error
// answers `{"error": <Type.case>}` and the tool goes on. The clients are three Kotlin tests:
// `ProjectionInteropTest`, `ICloudInteropTest` and `SwiftEngineInteropTest`.

guard CommandLine.arguments.count == 2 else {
    FileHandle.standardError.write(Data("usage: projection-interop <work directory>\n".utf8))
    exit(2)
}
let work = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
// Before anything can resolve a path: the user's own support folder must be unreachable.
Device.use(work.appendingPathComponent("no-device", isDirectory: true))

// Answers go to the original stdout; anything the sources print goes to stderr.
let answers = FileHandle(fileDescriptor: dup(STDOUT_FILENO), closeOnDealloc: true)
dup2(STDERR_FILENO, STDOUT_FILENO)

var devices: [String: Device] = [:]
var backend = InMemoryTransport()
var world = EngineWorld(
    root: work.appendingPathComponent("world", isDirectory: true), pageSize: 100,
    sealer: SnippetCryptoSealer(keyring: SnippetCrypto.Keyring.generate(), scopeID: "sync-v1"))
var sealer = SnippetCryptoSealer(keyring: SnippetCrypto.Keyring.generate(), scopeID: "sync-v1")

func wire(_ record: WireRecord) -> Object {
    [
        "id": record.id.uuidString.lowercased(), "rev": record.rev, "deleted": record.deleted,
        "blob": record.blob.hex, "version": record.recordVersion.map { $0.data.hex as Any } ?? NSNull(),
    ]
}

func wire(_ object: Object) throws -> WireRecord {
    guard let deleted = object["deleted"] as? Bool else { throw ToolFailure(message: "missing deleted") }
    return WireRecord(
        id: try object.id("id"), rev: try object.string("rev"), deleted: deleted, blob: try object.bytes("blob"),
        recordVersion: try object.optionalBytes("version").map { SyncRecordVersion($0) })
}

func handle(_ request: Object) async throws -> Object {
    let operation = try request.string("op")
    switch operation {

    // The pure functions.
    case "project":
        let vault = try request.vault("vault")
        return ["envelopes": try hexes(SyncLibraryProjection.currentEnvelopes(
            snippets: try request.snippets("library"), records: vault?.records ?? [],
            deviceID: try request.string("deviceID"), metadata: try request.base("metadata"),
            agreedBase: try request.base("agreed"), vaultKID: vault?.kid).values)]
    case "sidecar":
        var current: [UUID: SyncEnvelope] = [:]
        for envelope in try request.envelopes("current") { current[envelope.id] = envelope }
        return ["envelopes": try hexes(SyncLibraryProjection.projectionSidecar(
            for: current, replacing: try request.base("previous")).envelopes.values)]
    case "vaultRecord":
        // `vault` holds the record to preserve, if any; the result comes back in the same document.
        guard var vault = try request.vault("vault") else { throw ToolFailure(message: "missing vault") }
        let envelope = try parseEnvelope(try request.string("envelope"))
        let existing = vault.record(envelope.id)
        let exact = existing.map {
            SyncLibraryProjection.matchesExactSecurePrimary(envelope, record: $0, vaultKID: vault.kid)
        }
        let legacy = existing.map {
            SyncLibraryProjection.matchesExactLegacyUnstampedSecurePrimary(envelope, record: $0, vaultKID: vault.kid)
        }
        let record = try SyncLibraryProjection.vaultRecord(from: envelope, preserving: existing)
        vault.records = record.map { [$0] } ?? []
        return ["vault": try VaultFile.encode(vault).hex, "exact": exact ?? false, "legacy": legacy ?? false]
    case "materialize":
        guard var vault = try request.vault("vault"), let salt = vault.vaultSaltBytes else {
            throw ToolFailure(message: "missing vault")
        }
        let keyring = SnippetCrypto.Keyring(libraryKey: .init(data: try request.bytes("key")), salt: salt)
        let result = try SyncSecureConflictMaterializer.materialize(
            envelope: try parseEnvelope(try request.string("envelope")), keyring: keyring, vaultKID: vault.kid,
            existingSnippets: try request.snippets("library"), existingRecords: vault.records)
        vault.records = result.records
        return ["vault": try VaultFile.encode(vault).hex, "materialized": ids(result.materializedIDs)]

    // The real bridge over real files, once: open a device, apply one batch, read it back.
    case "applyBatch":
        let device = try Device(root: work.appendingPathComponent("batch", isDirectory: true), request: request)
        defer { device.close() }
        if request["unlocked"] as? Bool == true { try await device.unlock() }
        var answer: Object
        do {
            answer = try device.apply(request)
        } catch {
            answer = ["error": errorName(error)]
        }
        answer["after"] = try device.read()
        if answer["error"] == nil {
            answer["projected"] = try device.snapshot(agreed: try request.base("agreed"))["envelopes"]
        }
        return answer

    // One device that stays.
    case "open":
        let name = try request.string("device")
        devices[name]?.close()
        devices[name] = nil
        let device = try Device(root: work.appendingPathComponent(name, isDirectory: true), request: request)
        if let origin = request.optionalString("iCloudOrigin") {
            device.iCloud = try iCloudTransport(origin: origin, user: try request.string("iCloudUser"))
        }
        devices[name] = device
        return [:]
    // The engine alone, on plain values.
    case "world":
        world = EngineWorld(
            root: work.appendingPathComponent("world", isDirectory: true), pageSize: request["pageSize"] as? Int ?? 100, sealer: sealer,
            iCloud: try request.optionalString("iCloudOrigin").map { ($0, try request.string("iCloudUser")) })
        return [:]
    case "engineFaults": try world.configure(request); return [:]
    case "engineBackend": return try world.backend()
    case "enginePut": try world.device(try request.string("device")).put(try parseEnvelope(try request.string("envelope"))); return [:]
    case "engineRemove":
        try world.device(try request.string("device")).remove(try request.id("id"), noted: request["noted"] as? Bool ?? false)
        return [:]
    case "engineRestart": try world.device(try request.string("device")).restart(); return [:]
    case "engineSync":
        guard let now = request["now"] as? Double else { throw ToolFailure(message: "missing now") }
        return try await world.device(try request.string("device")).sync(
            now: Date(timeIntervalSinceReferenceDate: now), followUps: request["followUps"] as? Int ?? 0)

    case "unlock", "lock", "addKey", "edit", "read", "snapshot", "apply", "resolve", "reveal", "sync", "restart":
        guard let device = devices[try request.string("device")] else { throw ToolFailure(message: "no such device") }
        Device.use(device.root)
        switch operation {
        case "unlock": try await device.unlock(); return [:]
        case "lock": device.session.lock(); return [:]
        case "restart": device.restart(); return [:]
        case "addKey": try device.addKey(try request.bytes("key")); return [:]
        case "edit": return try device.edit(request)
        case "read": return try device.read()
        case "snapshot": return try device.snapshot(agreed: try request.base("agreed"))
        case "apply": return try device.apply(request)
        case "resolve": return try device.resolve(request)
        case "reveal": return ["text": try device.secure.contentData(for: try request.id("id")).hex]
        default:
            let state = await device.sync(over: backend, sealer: sealer)
            return ["state": state, "detail": device.haltDetail ?? NSNull()]
        }

    // The shared backend. Its records are sealed with the wire key both sides hold.
    case "backend":
        backend = InMemoryTransport()
        sealer = SnippetCryptoSealer(
            keyring: SnippetCrypto.Keyring(
                libraryKey: .init(data: try request.bytes("key")), salt: try request.bytes("salt")),
            scopeID: "sync-v1")
        return [:]
    case "fetch":
        return ["records": backend.snapshot.map { wire($0) }, "submitted": backend.submittedBatches.reduce(0) { $0 + $1.count }]
    // The same backend as a whole transport, for a device that runs an engine of its own.
    case "transportFetch":
        let page = try await backend.fetchChanges(since: request.optionalString("cursor").map { SyncCursor($0) })
        return [
            "records": page.records.map { wire($0) }, "cursor": page.cursor?.rawValue ?? NSNull(), "hasMore": page.hasMore,
            "isFullResync": page.isFullResync, "replacesPriorPages": page.replacesPriorPages,
        ]
    case "transportSubmit":
        let submission = try await backend.submit(try request.objects("records").map { try wire($0) }, at: nil)
        return ["results": submission.results.map { result -> Object in
            switch result.outcome {
            case .accepted(let rev, let version):
                return ["id": result.id.uuidString.lowercased(), "rev": rev, "version": version.data.hex]
            case .rejected(.conflict(let remote)):
                return ["id": result.id.uuidString.lowercased(), "conflict": remote.map { wire($0) as Any } ?? NSNull()]
            case .rejected:
                return ["id": result.id.uuidString.lowercased(), "refused": true]
            }
        }]
    case "push":
        let submission = try await backend.submit(try request.objects("records").map { try wire($0) }, at: nil)
        return ["accepted": ids(submission.results.compactMap { result in
            if case .accepted = result.outcome { return result.id }
            return nil
        })]
    default:
        throw ToolFailure(message: "unknown operation")
    }
}

while let line = readLine(strippingNewline: true) {
    var answer: Object
    do {
        guard let request = try JSONSerialization.jsonObject(with: Data(line.utf8)) as? Object else {
            throw ToolFailure(message: "not an object")
        }
        answer = try await handle(request)
    } catch {
        answer = ["error": errorName(error)]
    }
    var data = try JSONSerialization.data(withJSONObject: answer, options: [.sortedKeys])
    data.append(0x0A)
    answers.write(data)
}
for device in devices.values { device.close() }
