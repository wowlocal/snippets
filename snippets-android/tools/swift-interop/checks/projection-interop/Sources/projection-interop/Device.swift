import CryptoKit
import Foundation
@testable import SnippetsCore

/// One Apple device: the real stores, vault session and sync bridge over a support folder
/// of its own, and on request the real engine. The Keychain is the in-memory test backend
/// of `KeychainSecretStore` and authentication always succeeds, so no prompt can appear
/// and nothing outside the folder is read or written.
final class Device {
    let root: URL
    let keychain: KeychainSecretStore
    let session: VaultSession
    let store: SnippetStore
    let secure: SecureSnippetStore
    let bridge: SnippetLibraryBridge
    private var engine: SyncEngine?
    /// Why the last round stopped, in the shipping engine's words. Fictional data only, so it may be shown.
    private(set) var haltDetail: String?
    /// The shipping iCloud transport over the Kotlin test's fake service, instead of the tool's own backend.
    var iCloud: (any SyncTransport)?

    init(root: URL, request: Object) throws {
        self.root = root
        Device.use(root)
        SnippetStorageLocations.createAllDirectories()
        try SyncStateFile.write(.fresh(deviceID: try request.string("deviceID")))
        try request.bytes("library").write(to: SnippetStorageLocations.snippetsFileURL)
        let vault = try request.optionalBytes("vault")
        try vault?.write(to: SnippetStorageLocations.vaultFileURL)
        keychain = KeychainSecretStore(
            tier: .deviceOnly, service: "interop.\(UUID().uuidString.lowercased())", inMemory: true)
        if let vault, let key = try request.optionalBytes("key") {
            try keychain.store(key, keyID: try VaultFile.decode(vault).kid)
        }
        session = VaultSession(
            keychain: keychain, authenticationEvaluator: { _ in true },
            lifecycleNotificationCenter: NotificationCenter())
        store = SnippetStore(configuration: .iOS)
        secure = SecureSnippetStore(
            session: session, keychain: keychain, selectedSyncProvider: { .git }, syncIsEnabled: { true },
            deviceID: store.deviceID)
        store.secureProvider = secure
        bridge = SnippetLibraryBridge(store: store, secureStore: secure)
        guard store.deviceID == (try request.string("deviceID")) else { throw ToolFailure(message: "device id not adopted") }
        guard vault == nil || secure.document != nil else { throw ToolFailure(message: "the vault did not load") }
        guard !store.isLibraryQuarantined else { throw ToolFailure(message: "the library did not load") }
    }

    /// Paths are resolved from the environment on every use, so each command selects its device first.
    static func use(_ root: URL) { setenv(SnippetStorageLocations.rootOverrideEnvironmentKey, root.path, 1) }

    func close() {
        session.lock()
        try? FileManager.default.removeItem(at: root)
    }

    func unlock() async throws { _ = try await session.unlock(reason: "interop") }

    /// The key arrives, as from a recovery code or a synced Keychain.
    func addKey(_ key: Data) throws {
        guard let kid = secure.document?.kid else { throw ToolFailure(message: "no vault") }
        try keychain.store(key, keyID: kid)
        secure.reload()
    }

    // MARK: What a user does

    func edit(_ request: Object) throws -> Object {
        let kind = try request.string("kind")
        switch kind {
        case "add":
            var snippet = try store.addSnippet(name: try request.text("name"), content: try request.text("text"))
            snippet.keyword = try request.text("keyword")
            store.update(snippet)
            try store.flushPendingWritesForSync()
            return ["id": snippet.id.uuidString.lowercased()]
        case "addSecure":
            let id = try secure.addSecure(
                name: try request.text("name"), keyword: try request.text("keyword"),
                body: try request.bytes("text"), tags: [], isEnabled: true, isPinned: false)
            return ["id": id.uuidString.lowercased()]
        default:
            break
        }
        let id = try request.id("id")
        let isSecure = secure.isSecure(id)
        switch kind {
        case "content":
            if isSecure {
                try secure.setContent(try request.text("text"), for: id)
            } else {
                try updatePlain(id) { $0.content = try request.text("text") }
            }
        case "name":
            if isSecure {
                try secure.updateMetadata(id: id, name: try request.text("text"))
            } else {
                try updatePlain(id) { $0.name = try request.text("text") }
            }
        case "toggle":
            if isSecure {
                let record = secure.record(id)!
                try secure.updateMetadata(id: id, isEnabled: !record.isEnabled, isPinned: !record.isPinned)
            } else {
                try updatePlain(id) {
                    $0.isEnabled.toggle()
                    $0.isPinned.toggle()
                }
            }
        case "promote":
            try secure.promote(snippetID: id)
            store.reloadAfterExternalWrite()
        case "demote":
            try secure.demote(recordID: id)
            store.reloadAfterExternalWrite()
        case "delete":
            if isSecure { try secure.delete(id: id) } else { store.delete(snippetID: id) }
            engine?.noteUserInitiatedDeletions([id])
        default:
            throw ToolFailure(message: "unknown edit \(kind)")
        }
        try store.flushPendingWritesForSync()
        return [:]
    }

    private func updatePlain(_ id: UUID, _ change: (inout Snippet) throws -> Void) throws {
        guard var snippet = store.snippet(id: id) else { throw ToolFailure(message: "no such snippet") }
        try change(&snippet)
        store.update(snippet)
    }

    // MARK: What is on disk

    func read() throws -> Object {
        try store.flushPendingWritesForSync()
        var sidecar: Any = NSNull()
        switch SyncBaseFile.load(from: SnippetStorageLocations.syncLibraryMetadataFileURL) {
        case .loaded(let base): sidecar = try hexes(base.envelopes.values)
        case .missing: break
        case .tooNew, .unreadable: throw ToolFailure(message: "the sidecar does not load")
        }
        let vault = try? Data(contentsOf: SnippetStorageLocations.vaultFileURL)
        return [
            "library": try Data(contentsOf: SnippetStorageLocations.snippetsFileURL).hex,
            "vault": vault.map { $0.hex as Any } ?? NSNull(),
            "sidecar": sidecar,
        ]
    }

    // MARK: Sync, one step at a time

    func snapshot(agreed: SyncBase) throws -> Object {
        let snapshot = try bridge.currentSnapshot(agreedBase: agreed)
        return ["envelopes": try hexes(snapshot.envelopes.values)]
    }

    /// The calls of one engine round between the merge and the base, in the engine's
    /// order. `evidence` replaces the copies this device would seal, as the frozen
    /// journal bytes do.
    func apply(_ request: Object) throws -> Object {
        let snapshot = try bridge.currentSnapshot(agreedBase: try request.base("agreed"))
        let classification = try bridge.prepareRemote(try request.envelopes("envelopes"))
        var expected: [UUID: SyncPrimaryState] = [:]
        for envelope in classification.applicable {
            expected[envelope.id] = snapshot.primaryState(for: envelope.id)
            for variant in try SyncMerge.secureContentConflictVariants(in: envelope) {
                expected[variant.copyID] = snapshot.primaryState(for: variant.copyID)
            }
        }
        let own = try bridge.prepareConflictCopyEvidence(from: classification.applicable)
        let evidence = request["evidence"] == nil ? own : try request.envelopes("evidence")
        var held: [UUID: SyncEnvelope] = [:]
        for intent in try request.envelopes("held") { held[intent.id] = intent }
        let outcome = try bridge.applyRemote(
            classification.applicable, expectedPrimary: expected,
            heldConflictCopyIntents: held, preparedConflictCopyEvidence: evidence)
        return [
            "applicable": ids(classification.applicable.map(\.id)),
            "ownEvidence": try hexes(own),
            "changed": ids(outcome.changedIDs),
            "deferred": ids(Set(classification.deferredIDs).union(outcome.deferredIDs).sorted { $0.uuidString < $1.uuidString }),
            "incompatible": ids(
                Set(classification.incompatibleVaultIDs).union(outcome.incompatibleVaultIDs).sorted { $0.uuidString < $1.uuidString }),
            "retry": ids(outcome.retryIDs),
            "evidence": try hexes(outcome.conflictCopyEvidence),
        ]
    }

    func resolve(_ request: Object) throws -> Object {
        let latest = try parseEnvelope(try request.string("source"))
        var expected: [String: CanonicalJSON.Value] = [:]
        for variant in try SyncMerge.secureContentConflictVariants(in: latest) {
            expected[variant.extensionKey] = latest.x[variant.extensionKey]
        }
        let outcome = try bridge.resolveConflictCarriers([
            SyncJournal.ConflictCarrierResolution(sourceID: latest.id, expected: expected, resolvedEnvelope: latest),
        ])
        return ["changed": ids(outcome.changedIDs)]
    }

    // MARK: Sync, for real

    /// The next launch as far as sync is concerned: only the files are left.
    func restart() { engine = nil }

    func sync(over backend: InMemoryTransport, sealer: SnippetCryptoSealer) async -> String {
        let engine = self.engine ?? SyncEngine(transport: iCloud ?? backend, library: bridge, sealer: sealer, device: store.deviceID)
        self.engine = engine
        haltDetail = nil
        switch await engine.sync() {
        case .idle: return "idle"
        case .halted(let reason, let detail):
            haltDetail = detail
            return "halted.\(reason.rawValue)"
        case .waitingForVault: return "waitingForVault"
        case .disabled: return "disabled"
        case .syncing: return "syncing"
        case .offline: return "offline"
        case .needsAuthentication: return "needsAuthentication"
        case .needsAttention: return "needsAttention"
        }
    }
}
