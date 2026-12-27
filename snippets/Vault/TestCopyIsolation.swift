import CryptoKit
import Foundation
import Security

nonisolated extension UserDefaults {
    /// Where the sync provider, its connection and the key fingerprint are kept.
    static var librarySync: UserDefaults {
        #if DEBUG
        TestCopyIsolation.current?.syncDefaults ?? .standard
        #else
        .standard
        #endif
    }
}

#if DEBUG
/// A Debug app on another library folder than the normal one, for example a test copy
/// started with `SNIPPETS_SUPPORT_DIR`. It has keychain items of its own, because the
/// normal ones belong to a library it does not show, and it can never make macOS ask for
/// a password.
///
/// A Debug app on the normal folder is not isolated. Under other names it would miss the
/// keys of a real library.
nonisolated struct TestCopyIsolation: Equatable {
    /// Decided once. The app delegates ask at launch, before anything opens the keychain.
    static let current: TestCopyIsolation? = {
        #if os(macOS)
        // Hosted tests have a keychain in memory and preferences of their own.
        if HostedTestProcess.isActive { return nil }
        #endif
        return decide(
            folder: SnippetStorageLocations.supportFolderURL, normalFolder: normalFolder,
            forbidKeychainWindows: forbidKeychainWindows)
    }()

    /// Not `supportFolderURL`: a test copy may have its folder built into that.
    static var normalFolder: URL {
        FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("SnippetsClone", isDirectory: true)
    }

    static func decide(
        folder: URL, normalFolder: URL, forbidKeychainWindows: () -> Bool
    ) -> TestCopyIsolation? {
        guard !isSameFolder(folder, normalFolder) else { return nil }
        guard forbidKeychainWindows() else {
            fatalError("could not forbid keychain windows in a test copy")
        }
        return TestCopyIsolation(folder: folder)
    }

    private static func forbidKeychainWindows() -> Bool {
        #if os(macOS)
        SecKeychainSetUserInteractionAllowed(false) == errSecSuccess
        #else
        true
        #endif
    }

    /// The normal folder can be named in several ways, and must be recognised in each.
    private static func isSameFolder(_ one: URL, _ other: URL) -> Bool {
        func path(_ url: URL) -> String { url.standardizedFileURL.resolvingSymlinksInPath().path }
        if path(one).caseInsensitiveCompare(path(other)) == .orderedSame { return true }
        func identity(_ url: URL) -> NSObject? {
            let values = try? url.resolvingSymlinksInPath()
                .resourceValues(forKeys: [.fileResourceIdentifierKey])
            return values?.fileResourceIdentifier as? NSObject
        }
        guard let first = identity(one), let second = identity(other) else { return false }
        return first.isEqual(second)
    }

    private let suffix: String

    /// Every folder has its own items, so one test library never meets another's keys.
    init(folder: URL) {
        let digest = SHA256.hash(data: Data(folder.path.utf8))
        suffix = ".test-copy-" + digest.prefix(6).map { String(format: "%02x", $0) }.joined()
    }

    func name(for service: String) -> String { service + suffix }

    /// Opening the normal connection without its secrets would "repair" it.
    var syncDefaults: UserDefaults { UserDefaults(suiteName: name(for: "com.khm.snippets.sync"))! }

    /// What this process uses in place of `system`.
    static func keychain(
        _ system: KeychainItemOperations, for copy: TestCopyIsolation?
    ) -> KeychainItemOperations {
        copy?.isolating(system) ?? system
    }

    /// Changes the service in every call, so no caller has to know about test copies. A
    /// call that could reach an item without naming its service is refused.
    private func isolating(_ keychain: KeychainItemOperations) -> KeychainItemOperations {
        KeychainItemOperations(
            copyMatching: { query, result in
                guard let query = isolated(query) else { return errSecParam }
                return keychain.copyMatching(query, result)
            },
            update: { query, values in
                guard let query = isolated(query),
                      (values as? [String: Any])?[kSecAttrService as String] == nil,
                      (values as? [String: Any])?[kSecAttrSynchronizable as String] == nil
                else { return errSecParam }
                return keychain.update(query, values)
            },
            add: { attributes, result in
                guard let attributes = isolated(attributes) else { return errSecParam }
                return keychain.add(attributes, result)
            },
            delete: { query in
                guard let query = isolated(query) else { return errSecParam }
                return keychain.delete(query)
            })
    }

    private func isolated(_ query: CFDictionary) -> CFDictionary? {
        guard var query = query as? [String: Any],
              query[kSecClass as String] as? String == kSecClassGenericPassword as String,
              let service = query[kSecAttrService as String] as? String, !service.isEmpty,
              query[kSecValueRef as String] == nil,
              query[kSecValuePersistentRef as String] == nil,
              query[kSecMatchItemList as String] == nil
        else { return nil }
        query[kSecAttrService as String] = name(for: service)
        // iCloud Keychain would carry a test copy's items to the person's other devices.
        if query[kSecAttrSynchronizable as String] != nil {
            query[kSecAttrSynchronizable as String] = false
        }
        return query as CFDictionary
    }
}
#endif
