#if DEBUG
import Foundation
import Security

/// The macOS tests run inside the app, so the whole app starts with them: under the
/// Debug bundle identifier, as an unsigned build, on the Mac of whoever runs them. This
/// keeps that app away from the person's keychain, library and sync.
nonisolated enum HostedTestProcess {
    static let isActive: Bool = {
        let environment = ProcessInfo.processInfo.environment
        return environment["XCTestConfigurationFilePath"] != nil
            || environment["XCTestBundlePath"] != nil
            || NSClassFromString("XCTestCase") != nil
    }()

    /// Must run before anything else in the app can reach the keychain or the library.
    @MainActor
    static func isolate() {
        guard isActive else { return }
        // `KeychainItemOperations.live` is already in memory here. Should any other call
        // still reach the login keychain, macOS returns an error instead of asking the
        // person at the screen for a password. Without that guarantee no test may run.
        guard SecKeychainSetUserInteractionAllowed(false) == errSecSuccess else {
            fatalError("could not forbid keychain windows in a test process")
        }
        // The shared scheme names a scratch folder. A run without it must not fall back
        // to the real library.
        let key = SnippetStorageLocations.rootOverrideEnvironmentKey
        if (ProcessInfo.processInfo.environment[key] ?? "").isEmpty {
            setenv(key, FileManager.default.temporaryDirectory
                .appendingPathComponent("SnippetsHostedTests-\(getpid())").path, 1)
        }
        // Tests that need sync build their own coordinator and switch this on. The app's
        // own one stays off even then (`isBarredFromStarting`).
        SyncCoordinator.runtimeEnabledOverride = false
    }

    /// The Debug app's provider choice and account state live in `UserDefaults.standard`
    /// of the same bundle identifier, and opening them can finish an interrupted change.
    static let syncDefaults: UserDefaults = {
        guard isActive else { return .librarySync }
        let suite = "com.khm.snippets.sync.test-host"
        let defaults = UserDefaults(suiteName: suite)!
        defaults.removePersistentDomain(forName: suite)
        return defaults
    }()
}
#endif
