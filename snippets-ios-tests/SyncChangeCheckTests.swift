import XCTest

@testable import Snippets

/// Between rounds iCloud is asked every five minutes whether anything changed. These
/// tests turn a fake clock; no test waits for a real timer.
@MainActor
final class SyncChangeCheckTests: XCTestCase {
    private var rootURL: URL!
    private var previousSyncPreference: Any?
    private let clock = FakeCheckClock()
    private let interval: TimeInterval = 300

    override func setUpWithError() throws {
        rootURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("SyncChangeCheckTests-\(UUID().uuidString)", isDirectory: true)
        setenv(SnippetStorageLocations.rootOverrideEnvironmentKey, rootURL.path, 1)
        previousSyncPreference = UserDefaults.standard.object(
            forKey: SyncCoordinator.enabledDefaultsKey)
        UserDefaults.standard.set(true, forKey: SyncCoordinator.enabledDefaultsKey)
        SyncCoordinator.runtimeEnabledOverride = true
        SnippetStorageLocations.createAllDirectories()
    }

    override func tearDownWithError() throws {
        SyncCoordinator.runtimeEnabledOverride = nil
        unsetenv(SnippetStorageLocations.rootOverrideEnvironmentKey)
        UserDefaults.standard.set(
            previousSyncPreference ?? false, forKey: SyncCoordinator.enabledDefaultsKey)
        if let rootURL { try? FileManager.default.removeItem(at: rootURL) }
        rootURL = nil
    }

    // MARK: - Nothing changed

    func testAnIdleCheckShowsLogsAndWritesNothing() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }
        let rounds = transport.fetches
        var published = 0
        coordinator.onStateChange = { _ in published += 1 }
        let log = CountingDiagnosticsSink()
        Diagnostics.install(log)
        defer { Diagnostics.install(DiagnosticsService.shared) }
        let before = try filesOnDisk()

        clock.advance(interval - 1)
        await settle()
        XCTAssertEqual(transport.checks, 0)
        for check in 1...3 {
            clock.advance(check == 1 ? 1 : interval)
            await checksReach(check, transport)
            XCTAssertEqual(clock.armedCount, 1)
        }

        XCTAssertEqual(transport.checks, 3)
        XCTAssertEqual(transport.fetches, rounds, "no round, so nothing downloads or stores")
        XCTAssertEqual(published, 0, "no visible state may move")
        XCTAssertEqual(log.count, 0)
        XCTAssertEqual(try filesOnDisk(), before)
    }

    func testAChangeStartsOneRoundAndTheIntervalBeginsAgain() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }
        let rounds = transport.fetches

        transport.answer = .success(true)
        clock.advance(interval)
        await roundsReach(rounds + 1, transport, coordinator)
        transport.answer = .success(false)
        XCTAssertEqual(transport.checks, 1)

        clock.advance(interval - 1)
        await settle()
        XCTAssertEqual(transport.checks, 1)
        clock.advance(1)
        await checksReach(2, transport)
        XCTAssertEqual(transport.fetches, rounds + 1)
    }

    func testAnyRoundRestartsTheInterval() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }
        clock.advance(200)
        _ = await coordinator.requestSync(trigger: .manual)
        clock.advance(200)
        await settle()
        XCTAssertEqual(transport.checks, 0, "that round has just asked the server")
        clock.advance(100)
        await checksReach(1, transport)
    }

    func testATransportThatDeclaresNoIntervalIsNeverAsked() async throws {
        // What Git and the Snippets server get: they do not mention the interval.
        XCTAssertNil(PacingTestTransport(pacing: nil).changeCheckInterval)
        for pacing in [nil, SyncRoundPacing(
            localChangeDelay: 60, localChangeMaximumWait: 120, activationRefreshInterval: 60)] {
            let transport = PacingTestTransport(pacing: pacing)
            let coordinator = try await syncedCoordinator(transport)
            let rounds = transport.fetchAttempts
            XCTAssertNil(coordinator.nextChangeCheck)
            coordinator.pauseChangeChecks()
            coordinator.resumeChangeChecks(checkingNow: true)
            clock.advance(24 * 60 * 60)
            await settle()
            XCTAssertEqual(transport.fetchAttempts, rounds)
            finish(coordinator)
        }
    }

    func testICloudAsksEveryFiveMinutesAndKeepsItsFullRound() {
        let transport = CloudKitTransport()
        XCTAssertEqual(transport.changeCheckInterval, 300)
        XCTAssertEqual(transport.pollInterval, 6 * 60 * 60)
        XCTAssertNil(transport.roundPacing)
    }

    // MARK: - States without a check

    func testNoCheckWhileOfflineWaitingForReviewOrOff() async throws {
        let failures: [(String, SyncTransportFailure)] = [
            ("offline", .unreachable(detail: "offline")),
            ("signed out", .rejected(.authenticationRequired(detail: "sign in"))),
            ("halted", .accountChanged),
        ]
        for (name, failure) in failures {
            let transport = ChangeCheckTransport()
            let coordinator = try await syncedCoordinator(transport)
            XCTAssertNotNil(coordinator.nextChangeCheck, name)
            transport.fetchFailure = failure
            _ = await coordinator.requestSync(trigger: .manual)
            if case .idle = coordinator.state { XCTFail("\(name): the round should have failed") }
            XCTAssertNil(coordinator.nextChangeCheck, name)
            // Neither waking up nor returning to the app may bring it back.
            coordinator.pauseChangeChecks()
            coordinator.resumeChangeChecks(checkingNow: true)
            clock.advance(24 * 60 * 60)
            await settle()
            XCTAssertEqual(transport.checks, 0, name)
            finish(coordinator)
            await quiescent(coordinator)
            try resetLibraryState()
        }

        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        finish(coordinator)
        XCTAssertNil(coordinator.nextChangeCheck, "off")
        clock.advance(24 * 60 * 60)
        await settle()
        XCTAssertEqual(transport.checks, 0, "off")
    }

    func testAnUnreachableServerIsLeftToARoundWhichSaysSo() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }
        let rounds = transport.fetches
        let offline = SyncTransportFailure.unreachable(detail: "offline")
        transport.answer = .failure(offline)
        transport.fetchFailure = offline

        clock.advance(interval)
        await roundsReach(rounds + 1, transport, coordinator)

        guard case .offline = coordinator.state else {
            return XCTFail("the state must be true, not a stale \"synced\"")
        }
        XCTAssertNil(coordinator.nextChangeCheck, "the existing retry takes over")
    }

    func testAPendingLocalChangeOwnsTheNextRound() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }
        coordinator.libraryDidChange(.local)
        XCTAssertTrue(coordinator.hasPendingLibraryChangeSync)
        clock.advance(interval)
        XCTAssertEqual(transport.checks, 0)
        XCTAssertTrue(coordinator.hasPendingLibraryChangeSync, "its debounce is not cut short")
        await settle()
        XCTAssertEqual(transport.checks, 0)
    }

    // MARK: - The server's delay

    func testTheServersDelayIsRespectedEvenAfterWaking() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }
        let rounds = transport.fetches
        transport.answer = .failure(SyncTransportFailure.rejected(.rateLimited(retryAfter: 900)))
        clock.advance(interval)
        await checksReach(1, transport)
        transport.answer = .success(false)

        clock.advance(interval)
        await settle()
        coordinator.pauseChangeChecks()
        coordinator.resumeChangeChecks(checkingNow: true)
        clock.advance(599)
        await settle()
        XCTAssertEqual(transport.checks, 1)
        XCTAssertEqual(transport.fetches, rounds, "a round would ask the same busy server")

        clock.advance(1)
        await checksReach(2, transport)
        clock.advance(interval)
        await checksReach(3, transport)
    }

    func testAShortDelayDoesNotMakeChecksMoreFrequent() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }
        transport.answer = .failure(SyncTransportFailure.rejected(.rateLimited(retryAfter: 5)))
        clock.advance(interval)
        await checksReach(1, transport)
        clock.advance(interval - 1)
        await settle()
        XCTAssertEqual(transport.checks, 1)
    }

    // MARK: - Sleep and background

    func testWakingAsksOnceHoweverLongTheMacSlept() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }

        coordinator.pauseChangeChecks()
        // Something else may still finish a round while the machine falls asleep.
        _ = await coordinator.requestSync(trigger: .manual)
        clock.advance(8 * 60 * 60)
        await settle()
        XCTAssertEqual(transport.checks, 0)

        coordinator.resumeChangeChecks(checkingNow: true)
        coordinator.resumeChangeChecks(checkingNow: true)
        clock.advance(0)
        await checksReach(1, transport)
        coordinator.resumeChangeChecks(checkingNow: true)
        clock.advance(interval - 1)
        await settle()
        XCTAssertEqual(transport.checks, 1)
        clock.advance(1)
        await checksReach(2, transport)
    }

    func testTheRoundOfAnActivationReplacesTheCheckAfterWaking() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }
        let rounds = transport.fetches
        coordinator.pauseChangeChecks()
        clock.advance(8 * 60 * 60)

        coordinator.resumeChangeChecks(checkingNow: true)
        coordinator.syncAfterActivation()
        clock.advance(0)
        await roundsReach(rounds + 1, transport, coordinator)
        clock.advance(interval - 1)
        await settle()
        XCTAssertEqual(transport.checks, 0)
        XCTAssertEqual(transport.fetches, rounds + 1)
    }

    func testSleepEndsARunningCheckAndWakingRepeatsIt() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }
        let rounds = transport.fetches
        transport.holdsChecks = true
        clock.advance(interval)
        await checksReach(1, transport)

        coordinator.pauseChangeChecks()
        let ended = await waitUntil { transport.runningChecks == 0 }
        XCTAssertTrue(ended)
        await settle()
        XCTAssertNil(coordinator.nextChangeCheck)
        XCTAssertEqual(transport.fetches, rounds, "a cancelled check is no failure")

        transport.holdsChecks = false
        coordinator.resumeChangeChecks(checkingNow: true)
        clock.advance(0)
        await checksReach(2, transport)
    }

    func testOnlyTheLastWindowLeavingTheScreenStopsTheChecks() async throws {
        let transport = ChangeCheckTransport()
        let environment = AppEnvironment(
            keychain: KeychainSecretStore(tier: .deviceOnly, inMemory: true),
            cloudCredentialStore: KeychainSecretStore(tier: .deviceOnly, inMemory: true),
            cloudBootstrapSecrets: KeychainSecretStore(tier: .deviceOnly, inMemory: true),
            syncTransportFactory: { transport })
        let coordinator = environment.syncCoordinator
        defer { finish(coordinator) }
        guard case .completed(.idle) = await coordinator.requestSync(trigger: .manual) else {
            return XCTFail("the first round should complete")
        }

        environment.enteredBackground(anotherWindowIsOnScreen: true)
        XCTAssertNotNil(coordinator.nextChangeCheck)
        environment.enteredBackground()
        XCTAssertNil(coordinator.nextChangeCheck)
        _ = await coordinator.requestSync(trigger: .poll)
        XCTAssertNil(coordinator.nextChangeCheck, "a push in the background starts no checks")

        let rounds = transport.fetches
        environment.becameActive()
        await roundsReach(rounds + 1, transport, coordinator)
        XCTAssertNotNil(coordinator.nextChangeCheck)
        XCTAssertEqual(transport.checks, 0, "the round has just asked")
    }

    // MARK: - Never beside a round

    func testARoundWaitsUntilARunningCheckHasEnded() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        defer { finish(coordinator) }
        let rounds = transport.fetches
        transport.holdsChecks = true
        clock.advance(interval)
        await checksReach(1, transport)

        let result = await coordinator.requestSync(trigger: .manual)

        guard case .completed(.idle) = result else { return XCTFail("\(result)") }
        XCTAssertEqual(transport.fetches, rounds + 1, "the cancelled check adds no round")
        XCTAssertFalse(transport.fetchedDuringCheck)
        XCTAssertNotNil(coordinator.nextChangeCheck)
    }

    func testTurningSyncOffEndsARunningCheckBeforeTheTransportStops() async throws {
        let transport = ChangeCheckTransport()
        let coordinator = try await syncedCoordinator(transport)
        let rounds = transport.fetches
        transport.holdsChecks = true
        transport.answer = .success(true)
        clock.advance(interval)
        await checksReach(1, transport)

        finish(coordinator)
        await quiescent(coordinator)

        XCTAssertEqual(transport.runningChecks, 0)
        XCTAssertFalse(transport.stoppedDuringCheck)
        XCTAssertEqual(transport.fetches, rounds)
        XCTAssertNil(coordinator.nextChangeCheck)
    }

    // MARK: - Fixtures

    private func syncedCoordinator(_ transport: any SyncTransport) async throws -> SyncCoordinator {
        SyncCoordinator.runtimeEnabledOverride = true
        let coordinator = SyncCoordinator(
            library: SnapshotSyncLibrary([]),
            keys: SyncKeyStore(keychain: KeychainSecretStore(
                tier: .deviceOnly,
                service: "com.khm.snippets.change-check-tests.\(UUID().uuidString.lowercased())",
                inMemory: true)),
            device: "aaaaaaa1",
            transportFactory: { transport },
            changeCheckScheduler: SyncChangeCheckScheduler(
                now: { [clock] in clock.now }, arm: clock.arm))
        let result = await coordinator.requestSync(trigger: .manual)
        guard case .completed(.idle) = result else {
            XCTFail("the first round should complete: \(result)")
            throw CancellationError()
        }
        return coordinator
    }

    /// A stopped coordinator restarts itself while sync is enabled.
    private func finish(_ coordinator: SyncCoordinator) {
        SyncCoordinator.runtimeEnabledOverride = false
        coordinator.stop()
    }

    private func quiescent(_ coordinator: SyncCoordinator) async {
        let done = await waitUntil { coordinator.isQuiescent }
        XCTAssertTrue(done)
    }

    private func resetLibraryState() throws {
        try FileManager.default.removeItem(at: rootURL)
        SnippetStorageLocations.createAllDirectories()
    }

    private func filesOnDisk() throws -> [String: Data] {
        var files: [String: Data] = [:]
        let found = FileManager.default.enumerator(at: rootURL, includingPropertiesForKeys: nil)
        while let url = found?.nextObject() as? URL {
            if let data = try? Data(contentsOf: url) { files[url.path] = data }
        }
        XCTAssertFalse(files.isEmpty)
        return files
    }

    private func checksReach(
        _ count: Int, _ transport: ChangeCheckTransport,
        file: StaticString = #filePath, line: UInt = #line
    ) async {
        let reached = await waitUntil {
            transport.checks == count
                && (transport.holdsChecks || (transport.runningChecks == 0 && clock.armedCount > 0))
        }
        XCTAssertTrue(reached, "\(transport.checks) checks", file: file, line: line)
    }

    private func roundsReach(
        _ count: Int, _ transport: ChangeCheckTransport, _ coordinator: SyncCoordinator,
        file: StaticString = #filePath, line: UInt = #line
    ) async {
        let reached = await waitUntil { transport.fetches >= count && coordinator.isQuiescent }
        XCTAssertTrue(reached, file: file, line: line)
        XCTAssertEqual(transport.fetches, count, file: file, line: line)
    }

    /// Gives something that must not happen the time to happen.
    private func settle() async {
        try? await Task.sleep(nanoseconds: 100_000_000)
    }

    private func waitUntil(_ condition: () -> Bool) async -> Bool {
        let deadline = ProcessInfo.processInfo.systemUptime + 10
        while ProcessInfo.processInfo.systemUptime < deadline {
            if condition() { return true }
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        return condition()
    }
}

@MainActor
private final class FakeCheckClock {
    private(set) var now = Date(timeIntervalSince1970: 1_000_000)
    private var armed: [UUID: (due: Date, action: () -> Void)] = [:]

    var armedCount: Int { armed.count }

    lazy var arm: SyncOfflineRetryScheduler.Arm = { [unowned self] delay, action in
        let id = UUID()
        armed[id] = (now.addingTimeInterval(delay), action)
        return { [weak self] in self?.armed[id] = nil }
    }

    func advance(_ seconds: TimeInterval) {
        now += seconds
        for (id, entry) in armed where entry.due <= now {
            armed[id] = nil
            entry.action()
        }
    }
}

private nonisolated final class CountingDiagnosticsSink: DiagnosticsSink, @unchecked Sendable {
    private let lock = NSLock()
    private var events = 0
    var count: Int { lock.withLock { events } }
    func emit(_ event: DiagnosticEvent, level: DiagnosticLevel, synchronous: Bool) {
        // A store that an earlier test left behind may still be retrying its write.
        if case .storageFailure(area: .library, _, _, _) = event { return }
        lock.withLock { events += 1 }
    }
    func flush() {}
}

/// Completes every round and answers checks as told.
private nonisolated final class ChangeCheckTransport: SyncTransport, @unchecked Sendable {
    let identifier = "change-check-test"
    let supportsPush = true
    let pollInterval: TimeInterval = 6 * 60 * 60
    let changeCheckInterval: TimeInterval? = 300
    let events = AsyncStream<SyncTransportEvent> { _ in }

    private struct State {
        var checks = 0
        var runningChecks = 0
        var fetches = 0
        var fetchedDuringCheck = false
        var stoppedDuringCheck = false
        var holdsChecks = false
        var answer: Result<Bool, any Error> = .success(false)
        var fetchFailure: SyncTransportFailure?
    }
    private let lock = NSLock()
    private var state = State()
    private func with<T>(_ body: (inout State) -> T) -> T { lock.withLock { body(&state) } }

    var checks: Int { with { $0.checks } }
    var runningChecks: Int { with { $0.runningChecks } }
    var fetches: Int { with { $0.fetches } }
    var fetchedDuringCheck: Bool { with { $0.fetchedDuringCheck } }
    var stoppedDuringCheck: Bool { with { $0.stoppedDuringCheck } }
    var holdsChecks: Bool {
        get { with { $0.holdsChecks } }
        set { with { $0.holdsChecks = newValue } }
    }
    var answer: Result<Bool, any Error> {
        get { with { $0.answer } }
        set { with { $0.answer = newValue } }
    }
    var fetchFailure: SyncTransportFailure? {
        get { with { $0.fetchFailure } }
        set { with { $0.fetchFailure = newValue } }
    }

    @concurrent
    func hasRemoteChanges() async throws -> Bool {
        with { $0.checks += 1; $0.runningChecks += 1 }
        defer { with { $0.runningChecks -= 1 } }
        while holdsChecks, !Task.isCancelled { await Task.yield() }
        if Task.isCancelled {
            // A cancelled request still needs a moment to leave CloudKit.
            await Task.detached { try? await Task.sleep(nanoseconds: 50_000_000) }.value
            throw CancellationError()
        }
        return try answer.get()
    }

    func fetchChanges(since cursor: SyncCursor?) async throws -> SyncFetch {
        let failure = with { state -> SyncTransportFailure? in
            state.fetches += 1
            if state.runningChecks > 0 { state.fetchedDuringCheck = true }
            return state.fetchFailure
        }
        if let failure { throw failure }
        return SyncFetch(records: [], cursor: SyncCursor("change-check-test"))
    }

    func submit(_ records: [WireRecord], at cursor: SyncCursor?) async throws -> SyncSubmission {
        SyncSubmission(
            results: records.map {
                SyncSubmitResult(id: $0.id, outcome: .accepted(
                    rev: $0.rev, recordVersion: SyncRecordVersion(Data($0.rev.utf8))))
            },
            cursor: cursor)
    }

    func shutdown() async {
        with { if $0.runningChecks > 0 { $0.stoppedDuringCheck = true } }
    }

    func acknowledgeFetched(through cursor: SyncCursor?) async throws {}
}
