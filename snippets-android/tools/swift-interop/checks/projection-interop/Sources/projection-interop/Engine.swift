import Foundation
@testable import SnippetsCore

// The engine alone, for `EngineDifferentialTest`: devices whose library is a map of
// envelopes, over one `InMemoryTransport` per world. Times come from the client, so both
// implementations mint the same clocks.

final class ValueLibrary: SyncLibraryAccess {
    var envelopes: [UUID: SyncEnvelope] = [:]

    func currentEnvelopes(agreedBase: SyncBase) throws -> [UUID: SyncEnvelope] { envelopes }

    func classifyRemote(_ envelopes: [SyncEnvelope]) -> RemoteClassification {
        RemoteClassification(applicable: envelopes, deferredIDs: [], incompatibleVaultIDs: [])
    }

    func applyRemote(_ incoming: [SyncEnvelope]) throws -> ApplyOutcome {
        for envelope in incoming { envelopes[envelope.id] = envelope.deleted ? nil : envelope }
        return ApplyOutcome(changedIDs: incoming.map(\.id))
    }

    func liveIDs() -> Set<UUID> { Set(envelopes.keys) }
}

final class EngineWorld {
    let transport: InMemoryTransport
    private let root: URL
    private let sealer: SnippetCryptoSealer
    private var devices: [String: EngineDevice] = [:]

    init(root: URL, pageSize: Int, sealer: SnippetCryptoSealer) {
        self.root = root
        self.sealer = sealer
        transport = InMemoryTransport(pageSize: pageSize)
        try? FileManager.default.removeItem(at: root)
    }

    func device(_ name: String) throws -> EngineDevice {
        if let device = devices[name] { return device }
        let folder = root.appendingPathComponent(name, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let device = EngineDevice(name: name, folder: folder, transport: transport, sealer: sealer)
        devices[name] = device
        return device
    }

    func configure(_ request: Object) throws {
        let offline = request["offline"] as? Bool ?? false
        let atMost = request["acceptAtMost"] as? Int
        let duplicates = request["duplicatePages"] as? Bool ?? false
        let invalidate = request["invalidateCursor"] as? Bool ?? false
        let refused = try (request["refuse"] as? [String] ?? []).map { value -> UUID in
            guard let id = UUID(uuidString: value) else { throw ToolFailure(message: "refuse is not a UUID") }
            return id
        }
        transport.configure {
            $0.unreachable = offline
            $0.acceptAtMostPerBatch = atMost
            $0.deliverPagesTimes = duplicates ? 2 : 1
            $0.invalidateCursorOnNextFetch = invalidate
            $0.rejectRecords = Dictionary(uniqueKeysWithValues: refused.map { ($0, .permanent(detail: "refused")) })
        }
    }

    /// Everything the backend holds in feed order, and everything that was ever sent to it.
    func backend() throws -> Object {
        [
            "held": try transport.snapshot.map { try line($0) },
            "sent": try transport.submittedBatches.map { try $0.map { try line($0) } },
        ]
    }

    private func line(_ record: WireRecord) throws -> String {
        let version = record.recordVersion.map { String(decoding: $0.data, as: UTF8.self) } ?? "new"
        return try WireCodec.open(record, using: sealer).canonicalData().hex + "@" + version
    }
}

final class EngineDevice {
    let library = ValueLibrary()
    private let name: String
    private let folder: URL
    private let transport: InMemoryTransport
    private let sealer: SnippetCryptoSealer
    private var engine: SyncEngine?

    init(name: String, folder: URL, transport: InMemoryTransport, sealer: SnippetCryptoSealer) {
        self.name = name
        self.folder = folder
        self.transport = transport
        self.sealer = sealer
    }

    private func current() -> SyncEngine {
        if let engine { return engine }
        let made = SyncEngine(
            transport: transport, library: library, sealer: sealer, device: name,
            baseURL: folder.appendingPathComponent("base.json"),
            journalURL: folder.appendingPathComponent("journal.json"),
            stateURL: folder.appendingPathComponent("state.json"),
            quarantineFolderURL: folder.appendingPathComponent("Quarantine", isDirectory: true),
            lockURL: folder.appendingPathComponent("library.lock"),
            temporaryDirectory: folder)
        engine = made
        return made
    }

    func put(_ envelope: SyncEnvelope) {
        library.envelopes[envelope.id] = envelope
        current().cancelUserInitiatedDeletions([envelope.id])
    }

    func remove(_ id: UUID, noted: Bool) {
        library.envelopes[id] = nil
        if noted { current().noteUserInitiatedDeletions([id]) }
    }

    func restart() { engine = nil }

    func sync(now: Date, followUps: Int) async throws -> Object {
        let engine = current()
        engine.now = { now }
        engine.followUpRoundsAfterSettledOffers = followUps
        let state: String = switch await engine.sync(bypassingBackoff: true) {
        case .idle: "idle"
        case .halted(let reason, _): "halted.\(reason.rawValue)"
        case .waitingForVault: "waitingForVault"
        case .disabled: "disabled"
        case .syncing: "syncing"
        case .offline: "offline"
        case .needsAuthentication: "needsAuthentication"
        case .needsAttention: "needsAttention"
        }
        return try dump().merging(["state": state]) { $1 }
    }

    func dump() throws -> Object {
        var out: Object = ["library": try hexes(library.envelopes.values)]
        if case .loaded(let base) = SyncBaseFile.load(from: folder.appendingPathComponent("base.json")) {
            out["base"] = try base.envelopes.values.sorted { $0.id.uuidString < $1.id.uuidString }.map {
                try $0.canonicalData().hex + "@" + (base.recordVersion($0.id).map { String(decoding: $0.data, as: UTF8.self) } ?? "none")
            }
            out["cursor"] = base.cursor?.rawValue ?? NSNull()
            if case .loaded(let journal) = SyncJournalFile.load(from: folder.appendingPathComponent("journal.json")) {
                out["desired"] = try hexes(journal.entries.values.map(\.desired))
                out["edges"] = ids(journal.conflictDependencies.values.map(\.sourceSnapshot.id).sorted { $0.uuidString < $1.uuidString })
                out["pending"] = try hexes(journal.pending(confirmed: base))
            }
        }
        return out
    }
}
