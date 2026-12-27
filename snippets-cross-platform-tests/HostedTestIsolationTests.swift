#if os(macOS)
import AppKit
import Security
import XCTest

@testable import Snippets_Debug

/// These tests run inside the real app on somebody's Mac. Nothing here may read, change
/// or ask for what that person keeps in the login keychain.
@MainActor
final class HostedTestIsolationTests: XCTestCase {
    func testMacOSMayNotShowAKeychainWindow() {
        var allowed: DarwinBoolean = true
        XCTAssertEqual(SecKeychainGetUserInteractionAllowed(&allowed), errSecSuccess)
        XCTAssertFalse(allowed.boolValue)
    }

    func testTheDefaultStoreDoesNotReachTheLoginKeychain() throws {
        var allowed: DarwinBoolean = true
        guard SecKeychainGetUserInteractionAllowed(&allowed) == errSecSuccess,
              !allowed.boolValue else { return XCTFail("a window would be possible") }

        let service = "com.khm.snippets.hosted-test.\(UUID().uuidString)"
        let store = KeychainSecretStore(tier: .deviceOnly, service: service)
        try store.storeItem(Data("first".utf8), account: "item")
        try store.storeItem(Data("second".utf8), account: "item")
        XCTAssertEqual(
            try KeychainSecretStore(tier: .deviceOnly, service: service)
                .loadItem(account: "item", expectedByteCount: 6),
            Data("second".utf8))

        // The only direct call: names and dates of a service that exists nowhere else.
        let inLoginKeychain = SecItemCopyMatching([
            kSecClass: kSecClassGenericPassword,
            kSecAttrService: service,
            kSecReturnAttributes: true,
        ] as CFDictionary, nil)
        XCTAssertEqual(inLoginKeychain, errSecItemNotFound)

        try store.deleteItem(account: "item")
        XCTAssertFalse(store.hasItem(account: "item"))
    }

    func testTheOtherDefaultStoresUseTheSameMemory() throws {
        let sealed = try LocalCloudKitSyncCheckpointCryptor().seal(Data("state".utf8))
        XCTAssertEqual(
            try LocalCloudKitSyncCheckpointCryptor().open(sealed), Data("state".utf8))
        XCTAssertEqual(status(service: "com.khm.snippets.cksync-checkpoint"), errSecSuccess)

        let reveal = TerminalRevealKeychainStore(location: .loginKeychain)
        try reveal.replace(Data("record".utf8), account: "hosted-test")
        XCTAssertEqual(try reveal.load(account: "hosted-test"), Data("record".utf8))
        try reveal.remove(account: "hosted-test")
        XCTAssertNil(try reveal.load(account: "hosted-test"))
    }

    /// Other tests switch sync on for the whole process, and macOS may activate the app
    /// meanwhile.
    func testTheAppItselfNeverSyncsWhileATestDoes() throws {
        let app = try XCTUnwrap(NSApp.delegate as? AppDelegate)
        let previous = SyncCoordinator.runtimeEnabledOverride
        SyncCoordinator.runtimeEnabledOverride = true
        defer { SyncCoordinator.runtimeEnabledOverride = previous }
        app.syncCoordinator.startIfEnabled()
        app.syncCoordinator.syncAfterActivation()
        XCTAssertNil(app.syncEngine)
        XCTAssertTrue(app.syncCoordinator.isQuiescent)
    }

    /// The app's own observers, not only the coordinator's two methods.
    func testTheMacAsksICloudNothingWhileItSleeps() throws {
        let coordinator = try XCTUnwrap(NSApp.delegate as? AppDelegate).syncCoordinator
        let workspace = NSWorkspace.shared.notificationCenter
        workspace.post(name: NSWorkspace.willSleepNotification, object: NSWorkspace.shared)
        XCTAssertTrue(coordinator.changeChecksPaused)
        workspace.post(name: NSWorkspace.didWakeNotification, object: NSWorkspace.shared)
        XCTAssertFalse(coordinator.changeChecksPaused)
    }

    /// Any other direct call would bypass the memory store, and in a test copy its
    /// separate items (`TestCopyIsolation`). So this also catches a new keychain service
    /// that is not isolated.
    func testOnlyOneFileCallsTheKeychain() throws {
        let repository = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent()
        var callers: Set<String> = []
        var makers: Set<String> = []
        for folder in ["snippets", "snippets-ios", "snippets-cli"] {
            let files = try XCTUnwrap(FileManager.default.enumerator(
                at: repository.appendingPathComponent(folder, isDirectory: true),
                includingPropertiesForKeys: nil))
            var count = 0
            for case let file as URL in files where file.pathExtension == "swift" {
                count += 1
                let text = try String(contentsOf: file, encoding: .utf8)
                let name = file.lastPathComponent
                if Self.callsTheKeychain(text) { callers.insert(name) }
                if text.contains("KeychainItemOperations(") { makers.insert(name) }
            }
            XCTAssertGreaterThan(count, 0, folder)
        }
        XCTAssertEqual(callers, ["KeychainSecretStore.swift"])
        XCTAssertEqual(makers, ["KeychainSecretStore.swift", "TestCopyIsolation.swift"])
        let gateway = try String(
            contentsOf: repository.appendingPathComponent(
                "snippets/Vault/KeychainSecretStore.swift"), encoding: .utf8)
        XCTAssertEqual(
            gateway.matches(of: /\bSecItem(CopyMatching|Add|Update|Delete)\b/).count, 5,
            "four calls and one comment; a fifth call would not be isolated")
        // This process has its keychain in memory, so only the text can show this.
        XCTAssertTrue(gateway.contains("TestCopyIsolation.keychain(system, for: .current)"))
    }

    func testTheSearchRecognisesOtherWaysToTheKeychain() {
        for call in ["SecItemAdd(a, nil)", "copy: SecItemCopyMatching,",
                     "SecKeychainFindGenericPassword(", "SecKeychainItemDelete(item)",
                     "SecKeyCreateRandomKey(a, nil)", "SecPKCS12Import(d, o, &r)"] {
            XCTAssertTrue(Self.callsTheKeychain(call), call)
        }
        XCTAssertFalse(Self.callsTheKeychain("SecKeychainSetUserInteractionAllowed(false)"))
    }

    private static func callsTheKeychain(_ source: String) -> Bool {
        source.range(
            of: "SecItem(CopyMatching|Add|Update|Delete)\\b|SecKeychain(?!SetUserInteraction)\\w+"
                + "|SecKeyCreateRandomKey|SecKeyGeneratePair|SecPKCS12Import",
            options: .regularExpression) != nil
    }

    func testTheHostUsesNeitherTheRealLibraryNorSync() throws {
        let real = try XCTUnwrap(FileManager.default.urls(
            for: .applicationSupportDirectory, in: .userDomainMask).first)
            .appendingPathComponent("SnippetsClone").standardizedFileURL.path
        let used = SnippetStorageLocations.supportFolderURL.standardizedFileURL.path
        XCTAssertFalse((used + "/").hasPrefix(real + "/"))
        XCTAssertFalse(SyncCoordinator.isEnabled)
        let app = try XCTUnwrap(NSApp.delegate as? AppDelegate)
        XCTAssertNil(app.syncEngine)
        XCTAssertFalse(HostedTestProcess.syncDefaults === UserDefaults.standard)
    }

    private func status(service: String) -> OSStatus {
        KeychainItemOperations.live.copyMatching([
            kSecClass: kSecClassGenericPassword, kSecAttrService: service,
        ] as CFDictionary, nil)
    }
}
#endif
