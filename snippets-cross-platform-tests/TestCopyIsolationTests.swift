import Foundation
import Security
import XCTest
#if os(macOS)
@testable import Snippets_Debug
#else
@testable import Snippets
#endif

/// Nothing here reaches a real keychain: every store gets a fake one.
@MainActor
final class TestCopyIsolationTests: XCTestCase {
    private var root: URL!
    private var normal: URL { root.appendingPathComponent("SnippetsClone", isDirectory: true) }

    override func setUpWithError() throws {
        root = FileManager.default.temporaryDirectory
            .appendingPathComponent("TestCopyIsolation-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: normal, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        try FileManager.default.removeItem(at: root)
    }

    private func decide(_ folder: URL, windows: (() -> Bool)? = nil) -> TestCopyIsolation? {
        TestCopyIsolation.decide(
            folder: folder, normalFolder: normal, forbidKeychainWindows: windows ?? { true })
    }

    // MARK: Which process is a test copy

    func testTheNormalFolderIsNotIsolatedHoweverItIsNamed() throws {
        let link = root.appendingPathComponent("link")
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: normal)
        for folder in [
            normal, URL(fileURLWithPath: normal.path), URL(fileURLWithPath: normal.path + "/"),
            root.appendingPathComponent("other/../SnippetsClone"),
            root.appendingPathComponent("snippetsclone"), link,
        ] {
            XCTAssertNil(decide(folder) {
                XCTFail("macOS must still be able to ask for the real library's keys")
                return true
            }, folder.path)
        }
        // Before the first launch the folder does not exist.
        let missing = root.appendingPathComponent("missing/SnippetsClone")
        XCTAssertNil(TestCopyIsolation.decide(
            folder: URL(fileURLWithPath: missing.path + "/"), normalFolder: missing,
            forbidKeychainWindows: { false }))
    }

    func testTheRealNormalFolderIsTheOneTheAppUses() {
        XCTAssertEqual(TestCopyIsolation.normalFolder.lastPathComponent, "SnippetsClone")
        XCTAssertEqual(
            TestCopyIsolation.normalFolder.deletingLastPathComponent().lastPathComponent,
            "Application Support")
    }

    func testAnotherFolderIsIsolatedAndForbidsKeychainWindowsOnce() throws {
        var forbidden = 0
        let folder = root.appendingPathComponent("test")
        let copy = try XCTUnwrap(decide(folder) { forbidden += 1; return true })
        XCTAssertEqual(forbidden, 1)
        XCTAssertEqual(copy, decide(folder), "the next launch must find its own items")
        XCTAssertNotEqual(copy, decide(root.appendingPathComponent("test 2")))
        XCTAssertNotNil(decide(normal.appendingPathComponent("inside")))
        XCTAssertFalse(copy.name(for: "service").contains(folder.path))
    }

    // MARK: Names

    /// Renaming one of these loses the keys of real libraries.
    func testTheNormalFolderKeepsTheExactNames() throws {
        XCTAssertEqual(GitSyncKeyStore.service, "com.khm.snippets.git-sync")
        XCTAssertEqual(
            SyncBackendSelectionStore.gitCredentialService, "com.khm.snippets.git-sync.credentials")
        XCTAssertEqual(GitSSHDeviceIdentity.keychainService, "com.khm.snippets.git-ssh")
        XCTAssertEqual(
            SnippetsCloudKeychainScope.Store.allCases.map {
                SnippetsCloudKeychainScope.service(for: $0, bundleIdentifier: "com.khm.snippets")
            }.sorted(),
            ["com.khm.snippets.cloud-bootstrap.com.khm.snippets",
             "com.khm.snippets.cloud-library-key.com.khm.snippets",
             "com.khm.snippets.sync-http.com.khm.snippets"])

        let items = FakeItems()
        let keychain = TestCopyIsolation.keychain(items.operations, for: nil)
        try useEveryStore(keychain)
        XCTAssertEqual(items.services, [
            "com.khm.snippets.vault", "com.khm.snippets.clipboard-history",
            "com.khm.snippets.cksync-checkpoint",
        ])
        #if os(macOS)
        XCTAssertEqual(
            TerminalRevealKeychainStore(location: .loginKeychain).service,
            "com.khm.snippets.terminal-reveal")
        #endif

        // Not only the service: the whole call arrives as it was made.
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "s",
            kSecAttrSynchronizable as String: true, kSecAttrAccount as String: "a",
        ]
        items.calls = []
        _ = keychain.copyMatching(query as CFDictionary, nil)
        _ = keychain.update(query as CFDictionary, [:] as CFDictionary)
        _ = keychain.delete(query as CFDictionary)
        XCTAssertEqual(items.calls.count, 3)
        for call in items.calls {
            XCTAssertEqual(call as NSDictionary, query as NSDictionary)
        }
    }

    func testATestCopyNeverTouchesTheNormalItems() throws {
        let items = FakeItems()
        try useEveryStore(TestCopyIsolation.keychain(items.operations, for: nil))
        for service in ["com.khm.snippets.terminal-reveal", GitSyncKeyStore.service] {
            for account in ["item", "sync-v1"] {
                items.all.append([
                    kSecClass as String: kSecClassGenericPassword,
                    kSecAttrService as String: service, kSecAttrAccount as String: account,
                    kSecValueData as String: Data("real".utf8),
                ])
            }
        }
        let before = items.all
        let normalServices = items.services
        XCTAssertFalse(before.isEmpty)
        items.calls = []

        let copy = try XCTUnwrap(decide(root.appendingPathComponent("test")))
        let keychain = TestCopyIsolation.keychain(items.operations, for: copy)
        try useEveryStore(keychain)
        for service in ["com.khm.snippets.terminal-reveal", "a.service.added.later"] {
            let query: [String: Any] = [
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: service, kSecAttrAccount as String: "item",
            ]
            XCTAssertEqual(keychain.copyMatching(query as CFDictionary, nil), errSecItemNotFound)
            XCTAssertEqual(keychain.delete(query as CFDictionary), errSecItemNotFound)
            XCTAssertEqual(
                keychain.update(query as CFDictionary, [kSecValueData: Data()] as CFDictionary),
                errSecItemNotFound)
        }

        XCTAssertFalse(items.calls.isEmpty)
        for call in items.calls {
            let service = try XCTUnwrap(call[kSecAttrService as String] as? String)
            XCTAssertFalse(normalServices.contains(service), service)
            XCTAssertTrue(service.contains(".test-copy-"), service)
            // Own items never travel to the person's other devices.
            XCTAssertNotEqual(call[kSecAttrSynchronizable as String] as? Bool, true, service)
        }
        XCTAssertEqual(
            items.all.filter { normalServices.contains($0[kSecAttrService as String] as! String) }
                as NSArray,
            before as NSArray)
    }

    func testATestCopyFindsItsItemsAgainAndNotThoseOfAnother() throws {
        let items = FakeItems()
        func store(_ folder: String) throws -> KeychainSecretStore {
            KeychainSecretStore(
                tier: .synchronizable(accessGroup: "group"),
                keychainOperations: TestCopyIsolation.keychain(
                    items.operations,
                    for: try XCTUnwrap(decide(root.appendingPathComponent(folder)))))
        }
        try store("one").storeItem(Data("one".utf8), account: "sync-v1")
        XCTAssertEqual(try store("one").loadItem(account: "sync-v1"), Data("one".utf8))
        XCTAssertNil(try store("two").loadItem(account: "sync-v1"))
        XCTAssertFalse(try store("two").hasItem(account: "sync-v1"))
        try store("two").deleteItem(account: "sync-v1")
        XCTAssertTrue(try store("one").hasItem(account: "sync-v1"))
    }

    /// These could match an item without naming its service.
    func testATestCopyRefusesACallItCannotIsolate() throws {
        let items = FakeItems()
        let keychain = TestCopyIsolation.keychain(
            items.operations, for: try XCTUnwrap(decide(root.appendingPathComponent("test"))))
        let good: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "s",
        ]
        var bad: [[String: Any]] = [[:], [kSecClass as String: kSecClassGenericPassword]]
        for (key, value) in [
            (kSecClass, kSecClassKey as Any), (kSecClass, kSecClassInternetPassword),
            (kSecAttrService, ""), (kSecValuePersistentRef, Data()), (kSecMatchItemList, [Any]()),
            (kSecValueRef, "item"),
        ] {
            bad.append(good.merging([key as String: value]) { $1 })
        }
        for query in bad.map({ $0 as CFDictionary }) {
            XCTAssertEqual(keychain.copyMatching(query, nil), errSecParam)
            XCTAssertEqual(keychain.add(query, nil), errSecParam)
            XCTAssertEqual(keychain.update(query, [:] as CFDictionary), errSecParam)
            XCTAssertEqual(keychain.delete(query), errSecParam)
        }
        for key in [kSecAttrService, kSecAttrSynchronizable] {
            XCTAssertEqual(
                keychain.update(good as CFDictionary, [key: "s"] as CFDictionary), errSecParam)
        }
        XCTAssertTrue(items.calls.isEmpty)
    }

    // MARK: Preferences

    /// Without their secrets the normal connection would be taken apart, and another key's
    /// fingerprint would make the normal app upload its library again.
    func testATestCopyHasSyncPreferencesOfItsOwn() throws {
        let copy = try XCTUnwrap(decide(root.appendingPathComponent("test")))
        let suite = copy.name(for: "com.khm.snippets.sync")
        defer { copy.syncDefaults.removePersistentDomain(forName: suite) }
        let key = "TestCopyIsolation-\(UUID().uuidString)"
        copy.syncDefaults.set("copy", forKey: key)
        XCTAssertNil(UserDefaults.standard.object(forKey: key))
        XCTAssertEqual(copy.syncDefaults.string(forKey: key), "copy")
        XCTAssertNil(TestCopyIsolation.current, "tests run on the normal names")
        XCTAssertTrue(UserDefaults.librarySync === UserDefaults.standard)
    }

    // MARK: Helpers

    /// The stores that take a keychain, in both tiers, doing all they can do.
    private func useEveryStore(_ keychain: KeychainItemOperations) throws {
        for tier in [KeychainSecretStore.Tier.deviceOnly, .synchronizable(accessGroup: "group")] {
            let vault = KeychainSecretStore(tier: tier, keychainOperations: keychain)
            let history = KeychainSecretStore(
                tier: tier, service: "com.khm.snippets.clipboard-history",
                keychainOperations: keychain)
            for store in [vault, history] {
                XCTAssertNil(try store.loadItem(account: "item"))
                try store.storeItem(Data("one".utf8), account: "item")
                try store.storeItem(Data("two".utf8), account: "item")
                XCTAssertEqual(
                    try store.addItemIfAbsent(Data("three".utf8), account: "item"),
                    Data("two".utf8))
                XCTAssertTrue(store.hasItem(account: "item"))
                try store.deleteItem(account: "item")
                XCTAssertFalse(store.hasItem(account: "item"))
            }
            try vault.storeItem(Data("kept".utf8), account: "kept-\(tier)")
        }
        let cryptor = LocalCloudKitSyncCheckpointCryptor(
            keys: LocalCloudKitSyncCheckpointKeyStore(keychainOperations: keychain))
        XCTAssertEqual(try cryptor.open(try cryptor.seal(Data("state".utf8))), Data("state".utf8))
    }
}

/// A keychain in memory that remembers how it was called.
private final class FakeItems: @unchecked Sendable {
    var all: [[String: Any]] = []
    var calls: [[String: Any]] = []
    var services: Set<String> {
        Set((all + calls).compactMap { $0[kSecAttrService as String] as? String })
    }

    private func matches(_ query: CFDictionary) -> [Int] {
        let query = query as! [String: Any]
        calls.append(query)
        return all.indices.filter { index in
            [kSecClass, kSecAttrService, kSecAttrAccount].allSatisfy {
                guard let wanted = query[$0 as String] as? String else { return true }
                return all[index][$0 as String] as? String == wanted
            }
        }
    }

    var operations: KeychainItemOperations {
        KeychainItemOperations(
            copyMatching: { [self] query, result in
                guard let found = matches(query).first else { return errSecItemNotFound }
                let query = query as! [String: Any]
                if query[kSecReturnAttributes as String] as? Bool == true {
                    result?.pointee = all[found] as CFDictionary
                } else if query[kSecReturnData as String] as? Bool == true {
                    result?.pointee = all[found][kSecValueData as String] as? NSData
                }
                return errSecSuccess
            },
            update: { [self] query, values in
                let found = matches(query)
                for index in found { all[index].merge(values as! [String: Any]) { $1 } }
                return found.isEmpty ? errSecItemNotFound : errSecSuccess
            },
            add: { [self] attributes, _ in
                guard matches(attributes).isEmpty else { return errSecDuplicateItem }
                all.append(attributes as! [String: Any])
                return errSecSuccess
            },
            delete: { [self] query in
                let found = matches(query)
                for index in found.reversed() { all.remove(at: index) }
                return found.isEmpty ? errSecItemNotFound : errSecSuccess
            })
    }
}
