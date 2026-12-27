import XCTest
#if os(macOS)
@testable import Snippets_Debug
#else
@testable import Snippets
#endif

/// The library side of "Add an Android Phone": the real coordinator, key store and vault, in
/// a temporary folder and an in-memory Keychain.
@MainActor
final class ICloudPhoneLinkLibraryTests: XCTestCase {
    private static let fingerprintKey = "SnippetsSyncWireKeyFingerprint"
    private let account = SyncAccountIdentity(Data(repeating: 7, count: 32))

    private var root: URL!
    private var previousRoot: String?
    private var previousFingerprint: Any?
    private var defaultsName = ""
    private var defaults: UserDefaults!

    private var keychain: KeychainSecretStore!
    private var selection: SyncBackendSelectionStore!
    private var secureStore: SecureSnippetStore!
    private var coordinator: SyncCoordinator!
    private var library: ICloudPhoneLinkLibrary!
    private var ownerAgrees = true
    private var canAskOwner = true
    private var prompts = 0

    override func setUp() async throws {
        previousRoot = ProcessInfo.processInfo.environment[SnippetStorageLocations.rootOverrideEnvironmentKey]
        root = FileManager.default.temporaryDirectory.appendingPathComponent("ICloudPhoneLink-\(UUID())")
        setenv(SnippetStorageLocations.rootOverrideEnvironmentKey, root.path, 1)
        SnippetStorageLocations.createAllDirectories()
        previousFingerprint = UserDefaults.standard.object(forKey: Self.fingerprintKey)
        UserDefaults.standard.removeObject(forKey: Self.fingerprintKey)
        SyncCoordinator.runtimeEnabledOverride = true
        defaultsName = "ICloudPhoneLinkLibraryTests.\(UUID())"
        defaults = UserDefaults(suiteName: defaultsName)
        keychain = KeychainSecretStore(tier: .deviceOnly, service: "phone-link-tests", inMemory: true)
        selection = SyncBackendSelectionStore(
            defaults: defaults,
            keychain: KeychainSecretStore(tier: .deviceOnly, service: "phone-link-tests.cloud", inMemory: true))
    }

    override func tearDown() async throws {
        coordinator?.stop()
        SyncCoordinator.runtimeEnabledOverride = nil
        library = nil
        coordinator = nil
        secureStore = nil
        selection = nil
        keychain = nil
        defaults.removePersistentDomain(forName: defaultsName)
        if let previousFingerprint {
            UserDefaults.standard.set(previousFingerprint, forKey: Self.fingerprintKey)
        } else {
            UserDefaults.standard.removeObject(forKey: Self.fingerprintKey)
        }
        if let previousRoot {
            setenv(SnippetStorageLocations.rootOverrideEnvironmentKey, previousRoot, 1)
        } else {
            unsetenv(SnippetStorageLocations.rootOverrideEnvironmentKey)
        }
        try? FileManager.default.removeItem(at: root)
    }

    private func build(bindsAccount: Bool = true, background: Bool = false) {
        let store = SnippetStore(configuration: .iOS)
        let provider: @MainActor () -> SyncBackendSelectionStore.Provider? = { [selection] in selection?.provider }
        secureStore = SecureSnippetStore(
            session: VaultSession(keychain: keychain, authenticationEvaluator: { [weak self] _ in
                self?.prompts += 1
                return self?.ownerAgrees == true
            }),
            keychain: keychain, maintainsKeychainInBackground: background,
            selectedSyncProvider: provider, syncIsEnabled: { SyncCoordinator.isEnabled },
            deviceID: store.deviceID)
        let transport = LinkedAccountTransport(account: bindsAccount ? account : nil)
        coordinator = SyncCoordinator(
            library: SnippetLibraryBridge(store: store, secureStore: secureStore),
            keys: SyncKeyStore(keychain: keychain), device: store.deviceID,
            transportFactory: { transport }, backendSelection: selection)
        library = ICloudPhoneLinkLibrary(
            coordinator: coordinator, selection: selection, vault: secureStore,
            authenticateOwner: { [weak self] _ in
                self?.prompts += 1
                if self?.ownerAgrees != true { throw CancellationError() }
            },
            canAuthenticateOwner: { [weak self] in self?.canAskOwner == true })
    }

    private func sync(file: StaticString = #filePath, line: UInt = #line) async {
        guard case .completed(.idle(let last)) = await coordinator.requestSync(trigger: .manual), last != nil else {
            return XCTFail("the round should complete: \(coordinator.state)", file: file, line: line)
        }
    }

    private func createVault() throws -> (document: VaultDocument, recoveryKey: String) {
        var recoveryKey = ""
        let document = try secureStore.createVaultIfNeeded {
            recoveryKey = $0
            return true
        }
        return (document, recoveryKey)
    }

    // MARK: - Conditions

    func testReadyOnlyAfterASyncedRoundAndWithTheEnginesOwnKey() async throws {
        build()
        var ready = await library.readiness()
        XCTAssertEqual(ready, .blocked(.syncUnfinished))
        await sync()
        ready = await library.readiness()
        XCTAssertEqual(ready, .ready(hasSecureSnippets: false))
        XCTAssertEqual(library.displayReadiness, ready)
        let confirmed = await library.confirmedLibrary()
        XCTAssertEqual(confirmed?.wireKey, try SyncKeyStore(keychain: keychain).material())
        XCTAssertEqual(confirmed?.account, account)
    }

    func testAnEngineWithAnotherKeyThanTheStoredOneIsRefused() async throws {
        build()
        await sync()
        // What iCloud Keychain does when another device's key wins.
        try keychain.storeItem(SnippetCrypto.randomBytes(64), account: SyncKeyStore.account)
        let confirmed = await library.confirmedLibrary()
        XCTAssertNil(confirmed)
        let ready = await library.readiness()
        XCTAssertEqual(ready, .blocked(.syncUnfinished))
    }

    func testAMissingKeyIsRefusedAndNeverMinted() async throws {
        build()
        await sync()
        try keychain.deleteItem(account: SyncKeyStore.account)
        let confirmed = await library.confirmedLibrary()
        XCTAssertNil(confirmed)
        let ready = await library.readiness()
        XCTAssertEqual(ready, .blocked(.syncUnfinished))
        XCTAssertNil(try keychain.loadItem(account: SyncKeyStore.account), "a key was minted")
    }

    func testALibraryWithoutABoundAccountIsRefused() async throws {
        build(bindsAccount: false)
        await sync()
        let ready = await library.readiness()
        XCTAssertEqual(ready, .blocked(.syncUnfinished))
    }

    func testSyncOffOrAnotherProviderIsNotOffered() async throws {
        build()
        await sync()
        XCTAssertTrue(library.isSyncing)
        var changes = 0
        library.onChange = { changes += 1 }
        SyncCoordinator.runtimeEnabledOverride = false
        coordinator.stop()
        XCTAssertGreaterThan(changes, 0)
        XCTAssertFalse(library.isSyncing)
        XCTAssertFalse(library.isOffered)
        let ready = await library.readiness()
        XCTAssertEqual(ready, .blocked(.syncUnfinished))

        SyncCoordinator.runtimeEnabledOverride = true
        XCTAssertTrue(library.isOffered)
        defaults.set(
            SyncBackendSelectionStore.Provider.git.rawValue, forKey: SyncBackendSelectionStore.providerDefaultsKey)
        XCTAssertFalse(library.isOffered)
        XCTAssertFalse(library.isSyncing)
    }

    // MARK: - The vault

    func testWithoutAVaultTheOwnerIsStillAskedAndNothingIsMinted() async throws {
        build()
        await sync()
        let vault = try await library.authorize(wrappingUnder: RecoveryKey.generate(), reason: "test")
        XCTAssertNil(vault)
        XCTAssertEqual(prompts, 1)
        XCTAssertNil(secureStore.document, "a vault was minted")
        XCTAssertNil(try keychain.loadItem(account: VaultIdentityStore.account))
        XCTAssertFalse(FileManager.default.fileExists(atPath: SnippetStorageLocations.vaultFileURL.path))
    }

    func testTheVaultGoesWrappedUnderTheCodeBesideTheUsersOwnWrap() async throws {
        build()
        await sync()
        let (document, recoveryKey) = try createVault()
        let ready = await library.readiness()
        XCTAssertEqual(ready, .ready(hasSecureSnippets: true))

        let secret = RecoveryKey.generate()
        let authorized = try await library.authorize(wrappingUnder: secret, reason: "test")
        let vault = try XCTUnwrap(authorized)
        XCTAssertEqual(prompts, 1, "one prompt for one code")
        XCTAssertEqual(vault.kid, document.kid)
        XCTAssertEqual(vault.wrapRecovery, document.wrapRecovery)
        let salt = try XCTUnwrap(SnippetCrypto.data(fromBase64URL: vault.vaultSalt))
        let key = try KeyWrap.unwrap(
            vault.keyWrap, under: secret, purpose: .recovery, kid: vault.kid, salt: salt)
        let users = try KeyWrap.unwrap(
            try XCTUnwrap(vault.wrapRecovery), under: try RecoveryKey.decode(recoveryKey), purpose: .recovery,
            kid: vault.kid, salt: salt)
        XCTAssertEqual(key.withUnsafeBytes { Data($0) }, users.withUnsafeBytes { Data($0) })
        XCTAssertEqual(secureStore.document, document, "nothing about the vault may change")

        // And the whole of it is a file the phone's rules accept.
        let kit = ICloudLinkFile.Kit(secret: secret)
        let file = try ICloudLinkFile.seal(
            .init(account: account, material: SnippetCrypto.randomBytes(64), vault: vault), kit: kit)
        XCTAssertNoThrow(try ICloudLinkFile.open(file, code: kit.code, signedIn: account))
    }

    func testAVaultWithoutItsKeyIsRefused() async throws {
        build()
        await sync()
        let (document, _) = try createVault()
        try keychain.deleteKey(keyID: document.kid)
        let ready = await library.readiness()
        XCTAssertEqual(ready, .blocked(.vaultKeyMissing))
        do {
            _ = try await library.authorize(wrappingUnder: RecoveryKey.generate(), reason: "test")
            XCTFail("there is no key to give")
        } catch {
            XCTAssertEqual(error as? ICloudPhoneLinkOwnerFailure, .blocked(.vaultKeyMissing))
        }
    }

    func testAnUnreadableVaultIsRefusedAndNotMistakenForNone() async throws {
        try Data("{not-a-vault".utf8).write(to: SnippetStorageLocations.vaultFileURL)
        build()
        coordinator.start()
        _ = await coordinator.requestSync(trigger: .manual)
        XCTAssertTrue(secureStore.isUnreadable)
        do {
            _ = try await library.authorize(wrappingUnder: RecoveryKey.generate(), reason: "test")
            XCTFail("an unreadable vault is not an absent one")
        } catch {
            XCTAssertEqual(error as? ICloudPhoneLinkOwnerFailure, .blocked(.vaultUnreadable))
        }
        XCTAssertEqual(prompts, 0)
    }

    /// Another device made the vault and iCloud Keychain brought it. Saying "no secure
    /// snippets" here would link a phone that can never read them.
    func testAVaultSharedByAnotherDeviceIsJoinedFirst() async throws {
        for background in [false, true] {
            build()
            await sync()
            let (document, _) = try createVault()
            coordinator.stop()
            try FileManager.default.removeItem(at: SnippetStorageLocations.vaultFileURL)
            try keychain.deleteItem(account: VaultIdentityStore.account)

            build(background: background)
            await sync()
            XCTAssertNil(secureStore.document)
            var identity = document
            identity.records = []
            try keychain.storeItem(try VaultFile.encode(identity), account: VaultIdentityStore.account)
            let ready = await library.readiness()
            XCTAssertEqual(ready, .ready(hasSecureSnippets: true), "background \(background)")
            XCTAssertEqual(secureStore.document?.kid, document.kid)

            coordinator.stop()
            try FileManager.default.removeItem(at: root)
            SnippetStorageLocations.createAllDirectories()
            UserDefaults.standard.removeObject(forKey: Self.fingerprintKey)
        }
    }

    func testARefusedPromptIsSilentAndAMissingPasscodeIsNot() async throws {
        build()
        await sync()
        ownerAgrees = false
        for hasVault in [false, true] {
            if hasVault { _ = try createVault() }
            for (canAsk, failure) in [(true, ICloudPhoneLinkOwnerFailure.declined), (false, .unavailable)] {
                canAskOwner = canAsk
                do {
                    _ = try await library.authorize(wrappingUnder: RecoveryKey.generate(), reason: "test")
                    XCTFail("the owner did not agree")
                } catch {
                    XCTAssertEqual(error as? ICloudPhoneLinkOwnerFailure, failure)
                }
            }
        }
    }
}

/// Every round completes, in one account.
private nonisolated final class LinkedAccountTransport: SyncTransport, @unchecked Sendable {
    let identifier = "phone-link-test"
    let supportsPush = true
    let pollInterval: TimeInterval = 3_600
    let events = AsyncStream<SyncTransportEvent> { _ in }
    private let account: SyncAccountIdentity?

    init(account: SyncAccountIdentity?) { self.account = account }

    func resolveAccountIdentity() async throws -> SyncAccountIdentity? { account }

    func fetchChanges(since cursor: SyncCursor?) async throws -> SyncFetch {
        SyncFetch(records: [], cursor: SyncCursor("phone-link-test"), accountIdentity: account)
    }

    func submit(_ records: [WireRecord], at cursor: SyncCursor?) async throws -> SyncSubmission {
        SyncSubmission(
            results: records.map {
                SyncSubmitResult(id: $0.id, outcome: .accepted(
                    rev: $0.rev, recordVersion: SyncRecordVersion(Data($0.rev.utf8))))
            },
            cursor: cursor, accountIdentity: account)
    }

    func acknowledgeFetched(through cursor: SyncCursor?) async throws {}
}
