import Foundation

// This file is compiled into THREE targets with different default isolation:
//   - the Snippets app target (SWIFT_DEFAULT_ACTOR_ISOLATION = MainActor)
//   - the snippets-cli target (no default isolation)
//   - the SnippetsCore test package (no default isolation)
// Every top-level declaration below is therefore explicitly `nonisolated`. Without
// it the same source compiles with two different semantics in two targets, and the
// mismatch only ever shows up as a confusing diagnostic in the target you were not
// looking at.

nonisolated struct Snippet: Identifiable, Codable, Equatable, Sendable {
    var id: UUID
    var name: String
    var keyword: String
    var content: String
    var tags: [String]
    var isEnabled: Bool
    var isPinned: Bool
    var createdAt: Date
    var updatedAt: Date

    init(
        id: UUID = UUID(),
        name: String,
        keyword: String,
        content: String,
        tags: [String] = [],
        isEnabled: Bool = true,
        isPinned: Bool = false,
        createdAt: Date = Date(),
        updatedAt: Date = Date()
    ) {
        self.id = id
        self.name = name
        self.keyword = keyword
        self.content = content
        self.tags = tags
        self.isEnabled = isEnabled
        self.isPinned = isPinned
        self.createdAt = createdAt
        self.updatedAt = updatedAt
    }

    static var starterSnippet: Snippet {
        Snippet(
            name: "Temporary Password",
            keyword: "tp",
            content: "TP-{date:yyyyMMdd}-{clipboard}"
        )
    }

    var displayName: String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty { return trimmed }

        let firstLine = contentFirstLine
        return firstLine.isEmpty ? "Untitled Snippet" : firstLine
    }

    var normalizedKeyword: String {
        Self.sanitizedKeyword(keyword)
    }

    static func sanitizedKeyword(_ rawKeyword: String) -> String {
        var keyword = rawKeyword.trimmingCharacters(in: .whitespacesAndNewlines)

        while keyword.hasPrefix("\\") {
            keyword.removeFirst()
            keyword = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        }

        return keyword
            .components(separatedBy: .whitespacesAndNewlines)
            .filter { !$0.isEmpty }
            .joined(separator: "-")
    }
}

/// The canonical order for every user-facing library listing.
///
/// The arrays in `snippets.json` and `vault.json` deliberately keep their local file
/// order for compatibility, undo, and merge bookkeeping. That order is not synced,
/// though, so it cannot be used as presentation state: a fresh device receives
/// CloudKit records in transport order and would render a different library. Every
/// field below is already part of the synced snippet payload, making this order the
/// same on every device without adding a position field to the frozen local format.
nonisolated enum SnippetDisplayOrder {
    static func ranks(_ lhs: Snippet, before rhs: Snippet) -> Bool {
        if lhs.isPinned != rhs.isPinned {
            return lhs.isPinned
        }
        // Creation time, not update time: editing, pinning, and secure transitions
        // must not make a row jump within its section.
        if lhs.createdAt != rhs.createdAt {
            return lhs.createdAt > rhs.createdAt
        }
        // Imported batches can legitimately share a timestamp. UUID spelling is
        // locale-independent and terminates the comparison deterministically.
        return lhs.id.uuidString < rhs.id.uuidString
    }

    static func sorted(_ snippets: [Snippet]) -> [Snippet] {
        snippets.sorted(by: ranks)
    }
}

nonisolated enum SnippetStorageSync {
    static let distributedChangeNotification = Notification.Name("com.khm.snippets.storageDidChange")
}

/// Every durable file owned by one sync provider.
///
/// iCloud deliberately keeps the paths shipped before provider selection existed. HTTP
/// providers live below an opaque directory so their cursor, CAS generations, pending
/// journal and rejected ciphertext can never be interpreted as CloudKit state (or as
/// another Snippets Cloud library). `Sync/state.json` is not included: it owns the
/// device-local HLC and primary-library generation shared by every provider.
nonisolated struct SyncProtocolLocations: Equatable, Sendable {
    let identifier: String
    let folderURL: URL
    let baseURL: URL
    let journalURL: URL
    let quarantineFolderURL: URL
    let switchReceiptURL: URL

    static var legacyICloud: SyncProtocolLocations {
        let folder = SnippetStorageLocations.syncFolderURL
        return SyncProtocolLocations(
            identifier: "icloud",
            folderURL: folder,
            baseURL: SnippetStorageLocations.syncBaseFileURL,
            journalURL: SnippetStorageLocations.syncJournalFileURL,
            quarantineFolderURL: SnippetStorageLocations.syncQuarantineFolderURL,
            switchReceiptURL: folder.appendingPathComponent(
                "icloud-switch-receipt.json", isDirectory: false))
    }

    static func http(opaqueProviderKey: String) -> SyncProtocolLocations? {
        let key = opaqueProviderKey.lowercased()
        guard key.count == 32,
              key.unicodeScalars.allSatisfy({
                  CharacterSet(charactersIn: "0123456789abcdef").contains($0)
              }) else { return nil }
        let folder = SnippetStorageLocations.syncFolderURL
            .appendingPathComponent("Providers", isDirectory: true)
            .appendingPathComponent(key, isDirectory: true)
        return SyncProtocolLocations(
            identifier: "http-\(key)",
            folderURL: folder,
            baseURL: folder.appendingPathComponent("base.json", isDirectory: false),
            journalURL: folder.appendingPathComponent("journal.json", isDirectory: false),
            quarantineFolderURL: folder.appendingPathComponent("Quarantine", isDirectory: true),
            switchReceiptURL: folder.appendingPathComponent(
                "switch-receipt.json", isDirectory: false))
    }

    func createDirectories(fileManager: FileManager = .default) throws {
        for folder in [folderURL, quarantineFolderURL] {
            try fileManager.createDirectory(at: folder, withIntermediateDirectories: true)
            try? fileManager.setAttributes(
                [.posixPermissions: 0o700], ofItemAtPath: folder.path)
            #if os(iOS)
            try? fileManager.setAttributes(
                [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication],
                ofItemAtPath: folder.path)
            #endif
        }
    }
}

nonisolated enum SnippetStorageLocations {

    /// Redirects every path below to a different root.
    ///
    /// This exists because there is no other honest way to test the cross-process
    /// concurrency behaviour. Proving that two processes do not lose each other's
    /// writes means actually running two processes, and those processes resolve their
    /// own paths — so the test has to be able to point them somewhere safe. Overriding
    /// `HOME` does not work: `FileManager.urls(for:.applicationSupportDirectory)`
    /// resolves the real home regardless, which is how a concurrency test once wrote
    /// sixty rows into a live library.
    ///
    /// Unset in every shipping configuration; the app and the CLI both simply ignore it.
    static let rootOverrideEnvironmentKey = "SNIPPETS_SUPPORT_DIR"

    static var supportFolderURL: URL {
        if let override = ProcessInfo.processInfo.environment[rootOverrideEnvironmentKey],
           !override.isEmpty {
            return URL(fileURLWithPath: override, isDirectory: true)
        }
        return FileManager.default
            .urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("SnippetsClone", isDirectory: true)
    }

    static var snippetsFileURL: URL {
        supportFolderURL.appendingPathComponent("snippets.json", isDirectory: false)
    }

    /// Deliberately a subdirectory: `SnippetStore` watches the parent folder
    /// with a `DispatchSource`, and an atomic write renames an inode into the
    /// destination directory. Writing usage data next to `snippets.json` would
    /// fire that monitor on every expansion and collapse the editor's write
    /// debounce.
    static var usageFolderURL: URL {
        supportFolderURL.appendingPathComponent("Usage", isDirectory: true)
    }

    static var usageFileURL: URL {
        usageFolderURL.appendingPathComponent("usage.json", isDirectory: false)
    }

    /// Stable lock for the usage document's cross-process read/join/write transaction.
    /// It must not be the JSON file itself because atomic replacement changes that inode.
    static var usageLockFileURL: URL {
        usageFolderURL.appendingPathComponent("usage.lock", isDirectory: false)
    }

    // MARK: - Sync, vault, and backup locations
    //
    // Every one of these is a SUBDIRECTORY, for exactly the reason spelled out
    // above `usageFolderURL`. `SnippetStore` watches `supportFolderURL` with a
    // `DispatchSource`, and `rename(2)` — which is what an atomic write ends in —
    // mutates the *destination* directory's vnode. A sidecar file living next to
    // `snippets.json` would fire that monitor on every sync tick, every lock
    // acquisition, and every backup, collapsing the editor's write debounce each
    // time. Nothing outside this type may ever put a file directly in
    // `supportFolderURL`.

    /// Sync protocol state and ancillary bookkeeping. `base.json` and `journal.json`
    /// are durable correctness state: deleting either can lose the only evidence of an
    /// acknowledged or in-flight user change, so reset/cleanup code must handle them as
    /// a coordinated protocol migration. Other files here (for example caches and
    /// projection metadata) may be derived, but the directory as a whole is not.
    static var syncFolderURL: URL {
        supportFolderURL.appendingPathComponent("Sync", isDirectory: true)
    }

    static var syncStateFileURL: URL {
        syncFolderURL.appendingPathComponent("state.json", isDirectory: false)
    }

    /// Independent evidence that an unreadable primary library was deliberately moved
    /// out of the data path. This cannot live only in `state.json`: losing or damaging
    /// that replaceable scheduler state must not make an absent quarantined library look
    /// like a first launch. The sync recovery flow removes this marker durably only after
    /// `base.json` contains its non-destructive full-merge crash fence.
    static var libraryQuarantineMarkerURL: URL {
        syncFolderURL.appendingPathComponent("library-quarantine", isDirectory: false)
    }

    /// The confirmed snapshot of the library — the common ancestor every three-way
    /// merge is resolved against. This is durable protocol state, not a disposable cache.
    static var syncBaseFileURL: URL {
        syncFolderURL.appendingPathComponent("base.json", isDirectory: false)
    }

    /// Durable desired/offered sync state. Unlike the projection metadata, losing this
    /// file can erase the only evidence of a delete after an ambiguous server commit,
    /// so sync treats an unreadable journal as a safety stop rather than regenerating it.
    static var syncJournalFileURL: URL {
        syncFolderURL.appendingPathComponent("journal.json", isDirectory: false)
    }

    /// Provider selection is a local transaction. Keeping its phase outside either
    /// provider directory lets startup find it before deciding which directory is active.
    static var syncProviderSwitchFileURL: URL {
        syncFolderURL.appendingPathComponent("provider-switch.json", isDirectory: false)
    }

    /// Encrypted CKSyncEngine scheduler state and the inbound generations it already
    /// advanced past. Unlike `base.json`, this is transport-private and may contain
    /// CloudKit account coordinates, so its complete envelope is device-key encrypted.
    static var cloudKitSyncCheckpointFileURL: URL {
        syncFolderURL.appendingPathComponent("cksync-checkpoint.bin", isDirectory: false)
    }

    /// The app's own change token for the CloudKit zone. It belongs to the checkpoint
    /// beside it, but released apps refuse a checkpoint with a field they do not know.
    static var cloudKitZoneTokenFileURL: URL {
        syncFolderURL.appendingPathComponent("cksync-zone-token.bin", isDirectory: false)
    }

    /// The last envelope projected into the frozen local library files.
    ///
    /// Unlike `base.json`, this is the local side of the merge. It retains clocks,
    /// origins and extension data that neither `snippets.json` nor `vault.json` can
    /// represent, and is entirely derived/recoverable.
    static var syncLibraryMetadataFileURL: URL {
        syncFolderURL.appendingPathComponent("library-metadata.json", isDirectory: false)
    }

    static var tombstonesFileURL: URL {
        syncFolderURL.appendingPathComponent("tombstones.json", isDirectory: false)
    }

    /// A zero-byte `flock(2)` target, created once and **never unlinked or
    /// replaced**. Locking `snippets.json` itself does not work: an atomic write
    /// renames a fresh inode over the path, so the next writer flocks a different
    /// file than the one already held and both proceed. Measured: locking the data
    /// file loses as many writes as no lock at all.
    static var libraryLockFileURL: URL {
        syncFolderURL.appendingPathComponent("library.lock", isDirectory: false)
    }

    /// Remote records that could not be decrypted. Kept for diagnosis, never applied.
    static var syncQuarantineFolderURL: URL {
        syncFolderURL.appendingPathComponent("Quarantine", isDirectory: true)
    }

    /// Secure snippets. Metadata is plaintext here; `content` never is.
    static var vaultFolderURL: URL {
        supportFolderURL.appendingPathComponent("Vault", isDirectory: true)
    }

    static var vaultFileURL: URL {
        vaultFolderURL.appendingPathComponent("vault.json", isDirectory: false)
    }

    /// Retired reveal-audit location, retained only so DiagnosticsService can migrate
    /// old installations into the bounded, privacy-filtered JSONL store.
    static var vaultAuditFileURL: URL {
        vaultFolderURL.appendingPathComponent("audit.json", isDirectory: false)
    }

    /// Persistent, privacy-filtered operational diagnostics. Keeping this below its
    /// own subdirectory prevents log rotation from waking the Mac library observer.
    static var diagnosticsFolderURL: URL {
        supportFolderURL.appendingPathComponent("Diagnostics", isDirectory: true)
    }

    static var diagnosticsLogsFolderURL: URL {
        diagnosticsFolderURL.appendingPathComponent("Logs", isDirectory: true)
    }

    /// Rolling snapshots taken before anything destructive.
    static var backupsFolderURL: URL {
        supportFolderURL.appendingPathComponent("Backups", isDirectory: true)
    }

    /// Scratch for `mkstemp`. Creating the temp file in the *same* directory as the
    /// final path would make every atomic write two monitor events (create, then
    /// rename) instead of one.
    static var tmpFolderURL: URL {
        supportFolderURL.appendingPathComponent("Tmp", isDirectory: true)
    }

    /// Creates every directory the app needs.
    ///
    /// Must be called from `SnippetStore.init` *before* `startObservingExternalChanges()`,
    /// so these `mkdir`s happen while no monitor exists to observe them. Creating
    /// them lazily on first use would fire the folder monitor at an arbitrary later
    /// moment — the exact bug the `Usage/` comment above was written to prevent.
    /// Read-only originals of the agent skill's guide and rules (`AgentSkill`), for the
    /// user to compare their edited copies in `~/.config/snippets/agent-skill/` against.
    /// Created with the other subdirectories, before `SnippetStore` starts watching.
    static var agentSkillOriginalsFolderURL: URL {
        supportFolderURL.appendingPathComponent("AgentSkill", isDirectory: true)
    }

    static func createAllDirectories(fileManager: FileManager = .default) {
        // Resolve the sandbox/application-support root once. Each computed path above
        // intentionally stays dynamic for tests that redirect storage between cases,
        // but resolving it nine times during process launch needlessly repeats
        // ProcessInfo and FileManager work on the main thread.
        let root = supportFolderURL
        let sync = root.appendingPathComponent("Sync", isDirectory: true)
        let diagnostics = root.appendingPathComponent("Diagnostics", isDirectory: true)
        for folder in [
            root,
            root.appendingPathComponent("Usage", isDirectory: true),
            sync,
            sync.appendingPathComponent("Quarantine", isDirectory: true),
            sync.appendingPathComponent("Providers", isDirectory: true),
            root.appendingPathComponent("Vault", isDirectory: true),
            diagnostics,
            diagnostics.appendingPathComponent("Logs", isDirectory: true),
            root.appendingPathComponent("Backups", isDirectory: true),
            root.appendingPathComponent("Tmp", isDirectory: true),
        ] + agentSkillFolders(root) {
            try? fileManager.createDirectory(at: folder, withIntermediateDirectories: true)
        }
    }
}

extension SnippetStorageLocations {
    /// The agent skill exists only where `snippets-cli` does.
    nonisolated fileprivate static func agentSkillFolders(_ root: URL) -> [URL] {
        #if os(macOS)
        [root.appendingPathComponent("AgentSkill", isDirectory: true)]
        #else
        []
        #endif
    }
}

nonisolated enum SnippetTagging {
    /// Trims whitespace, drops empties, and dedupes case-insensitively while
    /// preserving the first-seen casing and input order.
    static func normalizedTags(_ rawTags: [String]) -> [String] {
        var seenKeys = Set<String>()
        var normalized: [String] = []

        for rawTag in rawTags {
            let tag = rawTag
                .trimmingCharacters(in: .whitespacesAndNewlines)
                .components(separatedBy: .whitespacesAndNewlines)
                .filter { !$0.isEmpty }
                .joined(separator: " ")
            guard !tag.isEmpty else { continue }

            if seenKeys.insert(filterKey(for: tag)).inserted {
                normalized.append(tag)
            }
        }

        return normalized
    }

    /// Canonical key used for tag comparison, filtering, and color hashing.
    ///
    /// Folded against a FIXED locale, never `.current`. This key decides tag identity
    /// and keyword collisions, and the merge is specified as a pure function of its
    /// inputs — reading `Locale.current` would make it a function of ambient process
    /// state as well, so two machines with different system languages could compute
    /// different results from byte-identical files and never converge. Turkish is the
    /// live case: with a Turkish locale `I` folds to `ı`, not `i`, so a tag written on
    /// one Mac stops matching itself on another.
    ///
    /// `en_US_POSIX` is the usual choice for a locale that is guaranteed not to drift.
    static func filterKey(for tag: String) -> String {
        tag.folding(options: [.caseInsensitive, .diacriticInsensitive], locale: foldingLocale)
    }

    private static let foldingLocale = Locale(identifier: "en_US_POSIX")
}

nonisolated extension Snippet {
    func hasTag(withKey key: String) -> Bool {
        tags.contains { SnippetTagging.filterKey(for: $0) == key }
    }

    /// The one line that stands in for an unnamed snippet, whole. Which line it
    /// is gets decided here and nowhere else, so `displayName` and the row's
    /// content preview can never disagree about it.
    ///
    /// Lines that hold only whitespace are skipped rather than returned: a name
    /// made of blanks paints an empty row, which reads as a broken app rather
    /// than as a snippet nobody named.
    var contentFirstLineUntruncated: String {
        let newlineCharacters = CharacterSet.newlines
        let trimCharacters = CharacterSet.whitespacesAndNewlines
        let scalars = content.unicodeScalars

        func trimmedLine(from start: String.Index, to end: String.Index) -> String? {
            var trimmedStart = start
            while trimmedStart < end, trimCharacters.contains(scalars[trimmedStart]) {
                trimmedStart = scalars.index(after: trimmedStart)
            }
            guard trimmedStart < end else { return nil }

            var trimmedEnd = end
            while trimmedEnd > trimmedStart {
                let previous = scalars.index(before: trimmedEnd)
                guard trimCharacters.contains(scalars[previous]) else { break }
                trimmedEnd = previous
            }
            return String(content[trimmedStart..<trimmedEnd])
        }

        var lineStart = scalars.startIndex
        var index = lineStart
        while index < scalars.endIndex {
            guard newlineCharacters.contains(scalars[index]) else {
                index = scalars.index(after: index)
                continue
            }

            if let line = trimmedLine(from: lineStart, to: index) {
                return line
            }
            index = scalars.index(after: index)
            lineStart = index
        }

        return trimmedLine(from: lineStart, to: scalars.endIndex) ?? ""
    }

    /// The same line cut to a name's length, with the "…" baked in because these
    /// consumers are plain text — `displayName`, status strings, alerts, the CLI
    /// — where a silent cut would pass a truncated line off as the whole name.
    ///
    /// A label that truncates for itself wants `contentFirstLineUntruncated`: a
    /// count decided here lands the ellipsis wherever 50 characters happen to
    /// end, which in a resizable row is mid-width with empty space after it.
    var contentFirstLine: String {
        let maxCharacters = 50

        let line = contentFirstLineUntruncated
        guard line.count > maxCharacters else { return line }

        let endIndex = line.index(line.startIndex, offsetBy: maxCharacters)
        return String(line[..<endIndex]) + "…"
    }
}

nonisolated extension Snippet {
    private enum CodingKeys: String, CodingKey {
        case id
        case name
        case keyword
        case content
        case tags
        case isEnabled
        case isPinned
        case createdAt
        case updatedAt
    }

    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)

        id = try container.decode(UUID.self, forKey: .id)
        name = try container.decode(String.self, forKey: .name)
        keyword = try container.decode(String.self, forKey: .keyword)
        content = try container.decode(String.self, forKey: .content)
        tags = SnippetTagging.normalizedTags(try container.decodeIfPresent([String].self, forKey: .tags) ?? [])
        isEnabled = try container.decodeIfPresent(Bool.self, forKey: .isEnabled) ?? true
        isPinned = try container.decodeIfPresent(Bool.self, forKey: .isPinned) ?? false
        createdAt = try container.decodeIfPresent(Date.self, forKey: .createdAt) ?? Date()
        updatedAt = try container.decodeIfPresent(Date.self, forKey: .updatedAt) ?? createdAt
    }

    func encode(to encoder: Encoder) throws {
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encode(id, forKey: .id)
        try container.encode(name, forKey: .name)
        try container.encode(keyword, forKey: .keyword)
        try container.encode(content, forKey: .content)
        try container.encode(tags, forKey: .tags)
        try container.encode(isEnabled, forKey: .isEnabled)
        try container.encode(isPinned, forKey: .isPinned)
        try container.encode(createdAt, forKey: .createdAt)
        try container.encode(updatedAt, forKey: .updatedAt)
    }
}
