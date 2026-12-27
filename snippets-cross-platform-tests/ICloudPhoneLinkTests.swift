import CloudKit
import CryptoKit
import XCTest
#if os(macOS)
@testable import Snippets_Debug
#else
@testable import Snippets
#endif

// "Add an Android Phone" without CloudKit, a Keychain or a real clock: the state machine
// against a small imitation of the user's iCloud that several devices share.

/// The zone `SnippetLink` as iCloud keeps it: one record at most, with a change tag.
@MainActor
private final class LinkCloud {
    struct Record {
        var file: Data
        var deleted = false
        var tag: Int
    }

    var hasZone = false
    var record: Record?
    private var lastTag = 0

    func put(_ file: Data, deleted: Bool = false) {
        lastTag += 1
        record = Record(file: file, deleted: deleted, tag: lastTag)
    }

    /// What the phone does when it has the keys. It never removes the zone.
    func phoneTakesTheFile() { record = nil }

    var linkID: UUID? { record.flatMap { $0.deleted ? nil : ICloudLinkFile.linkID(of: $0.file) } }
    var holdsKeys: Bool { record.map { !$0.file.isEmpty } ?? false }
}

/// One device's access to it.
@MainActor
private final class LinkMailbox: ICloudLinkPublishing {
    enum Call: Equatable { case identity, saveZone, save, look, empty, deleteZone }

    let cloud: LinkCloud
    var account: SyncAccountIdentity
    private(set) var calls: [Call] = []
    /// Fails without having done anything.
    var fails: [Call: any Error] = [:]
    /// Does it, but the answer gets lost.
    var losesAnswer: Set<Call> = []
    /// Runs once, right before the call reaches iCloud.
    var before: [Call: () -> Void] = [:]
    private var held: Set<Call> = []
    private var waiting: [Call: [CheckedContinuation<Void, Never>]] = [:]

    init(_ cloud: LinkCloud, account: SyncAccountIdentity) {
        self.cloud = cloud
        self.account = account
    }

    func hold(_ call: Call) { held.insert(call) }

    func release(_ call: Call) {
        held.remove(call)
        waiting.removeValue(forKey: call)?.forEach { $0.resume() }
    }

    func isWaiting(at call: Call) -> Bool { waiting[call]?.isEmpty == false }

    private func perform<T>(_ call: Call, _ body: @MainActor () throws -> T) async throws -> T {
        calls.append(call)
        if held.contains(call) {
            await withCheckedContinuation { waiting[call, default: []].append($0) }
        }
        before.removeValue(forKey: call)?()
        if let error = fails[call] { throw error }
        let result = try body()
        if losesAnswer.contains(call) { throw CKError(.networkFailure) }
        return result
    }

    func accountIdentity() async throws -> SyncAccountIdentity {
        try await perform(.identity) { account }
    }

    func saveZone() async throws {
        try await perform(.saveZone) { cloud.hasZone = true }
    }

    func save(_ file: Data) async throws {
        try await perform(.save) {
            guard cloud.hasZone else { throw CKError(.zoneNotFound) }
            cloud.put(file)
        }
    }

    func look() async throws -> ICloudLinkZoneContent {
        try await perform(.look) {
            guard cloud.hasZone else { return .noZone }
            guard let record = cloud.record else { return .noRecord }
            return record.deleted ? .emptied : .letter(ICloudLinkLetter(
                file: record.file, version: Data("\(record.tag)".utf8)))
        }
    }

    func empty(_ letter: ICloudLinkLetter) async throws -> Bool {
        try await perform(.empty) {
            guard cloud.hasZone, let record = cloud.record,
                  letter.version == Data("\(record.tag)".utf8) else { return false }
            cloud.put(Data(), deleted: true)
            return true
        }
    }

    func deleteZone() async throws {
        try await perform(.deleteZone) {
            cloud.hasZone = false
            cloud.record = nil
        }
    }
}

@MainActor
private final class LinkSource: ICloudPhoneLinkSource {
    var isOffered = true
    var displayReadiness = ICloudPhoneLinkReadiness.ready(hasSecureSnippets: false)
    var isSyncing = true
    var onChange: (() -> Void)?
    var keys: ICloudPhoneLinkKeys?
    var vault: ICloudLinkFile.Vault?
    var ownerFailure: (any Error)?
    var holdsPrompt = false
    private var prompt: CheckedContinuation<Void, Never>?
    private(set) var prompts = 0

    init(account: SyncAccountIdentity) {
        keys = ICloudPhoneLinkKeys(wireKey: SnippetCrypto.randomBytes(64), account: account)
    }

    func readiness() async -> ICloudPhoneLinkReadiness { displayReadiness }

    func authorize(wrappingUnder secret: Data, reason: String) async throws -> ICloudLinkFile.Vault? {
        prompts += 1
        if holdsPrompt { await withCheckedContinuation { prompt = $0 } }
        if let ownerFailure { throw ownerFailure }
        return vault
    }

    var isPrompting: Bool { prompt != nil }

    func answerPrompt() {
        prompt?.resume()
        prompt = nil
    }

    func confirmedLibrary() async -> ICloudPhoneLinkKeys? { keys }
}

@MainActor
private final class LinkClock {
    var now: TimeInterval = 1_000
    private var tick: (() -> Void)?
    var isTicking: Bool { tick != nil }

    var clock: ICloudPhoneLinkClock {
        ICloudPhoneLinkClock(
            now: { self.now },
            everySecond: { tick in
                self.tick = tick
                return { self.tick = nil }
            })
    }

    func advance(_ seconds: TimeInterval) {
        now += seconds
        tick?()
    }
}

/// One Mac or iPhone.
@MainActor
private final class LinkDevice {
    let source: LinkSource
    let mailbox: LinkMailbox
    let clock = LinkClock()
    let notes: ICloudPhoneLinkNotes
    let link: ICloudPhoneLink
    var states: [ICloudPhoneLinkState] = []
    let reports: Reports

    final class Reports { var all: [ICloudPhoneLinkReport] = [] }

    init(_ cloud: LinkCloud, account: SyncAccountIdentity, defaults: UserDefaults) {
        source = LinkSource(account: account)
        mailbox = LinkMailbox(cloud, account: account)
        notes = ICloudPhoneLinkNotes(defaults: defaults)
        let reports = Reports()
        self.reports = reports
        link = ICloudPhoneLink(
            source: source, publisher: mailbox, notes: notes, clock: clock.clock,
            report: { reports.all.append($0) })
        link.onStateChange = { [weak self] in self?.states.append($0) }
    }

    var code: String? {
        if case .showing(let code) = link.state { code.text } else { nil }
    }

    var outcomes: [ICloudPhoneLinkReport.Outcome] { reports.all.map(\.outcome) }
}

@MainActor
final class ICloudPhoneLinkTests: XCTestCase {
    private let account = SyncAccountIdentity(Data(repeating: 7, count: 32))
    private var cloud: LinkCloud!
    private var suites: [String] = []

    override func setUp() async throws { cloud = LinkCloud() }

    override func tearDown() async throws {
        for suite in suites { UserDefaults().removePersistentDomain(forName: suite) }
        suites = []
        cloud = nil
    }

    private func newDefaults() -> UserDefaults {
        let name = "ICloudPhoneLinkTests.\(UUID())"
        suites.append(name)
        return UserDefaults(suiteName: name)!
    }

    private func device(_ defaults: UserDefaults? = nil) -> LinkDevice {
        LinkDevice(cloud, account: account, defaults: defaults ?? newDefaults())
    }

    private func wait(
        _ what: String, file: StaticString = #filePath, line: UInt = #line, _ condition: () -> Bool
    ) async {
        let deadline = Date().addingTimeInterval(10)
        while !condition(), Date() < deadline { try? await Task.sleep(nanoseconds: 1_000_000) }
        XCTAssertTrue(condition(), what, file: file, line: line)
    }

    /// Until nothing is left to do on the zone.
    private func settle(_ device: LinkDevice, file: StaticString = #filePath, line: UInt = #line) async {
        for _ in 0..<20 { await Task.yield() }
        await wait("the zone work should end", file: file, line: line) {
            if case .showing = device.link.state { return true }
            return !device.link.hasCodeToWithdraw
        }
        for _ in 0..<20 { await Task.yield() }
    }

    private func showCode(
        _ device: LinkDevice, file: StaticString = #filePath, line: UInt = #line
    ) async throws -> String {
        device.link.open()
        device.link.createCode()
        await wait("a code should show", file: file, line: line) { device.code != nil }
        return try XCTUnwrap(device.code, file: file, line: line)
    }

    private func wait(
        for state: ICloudPhoneLinkState, _ device: LinkDevice, file: StaticString = #filePath, line: UInt = #line
    ) async {
        await wait("expected \(state), is \(device.link.state)", file: file, line: line) { device.link.state == state }
    }

    private func assertNothingLeft(_ device: LinkDevice, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertFalse(cloud.holdsKeys, "sealed keys are still in iCloud", file: file, line: line)
        XCTAssertFalse(cloud.hasZone, "the zone is still there", file: file, line: line)
        XCTAssertTrue(device.notes.accounts.isEmpty, "the note is still there", file: file, line: line)
    }

    // MARK: - The way through

    func testAPhoneThatTakesTheFileIsLinkedAndTheZoneGoes() async throws {
        let mac = device()
        let code = try await showCode(mac)
        let ready = ICloudPhoneLinkState.explain(.ready(hasSecureSnippets: false))
        XCTAssertEqual(mac.states, [.authenticating, .publishing, mac.link.state])
        XCTAssertEqual(mac.link.remainingSeconds, 600)

        // The code opens what lies in iCloud, and that is this library's key.
        let file = try XCTUnwrap(cloud.record?.file)
        let opened = try ICloudLinkFile.open(file, code: code, signedIn: account)
        XCTAssertEqual(opened.contents.material, mac.source.keys?.wireKey)
        XCTAssertNil(opened.contents.vault)

        mac.clock.advance(3)
        await settle(mac)
        XCTAssertNotNil(mac.code, "the file is still there")

        cloud.phoneTakesTheFile()
        mac.clock.advance(3)
        await wait(for: .linked, mac)
        XCTAssertNil(mac.link.remainingSeconds)
        XCTAssertFalse(mac.clock.isTicking)
        await settle(mac)
        assertNothingLeft(mac)

        mac.link.close()
        XCTAssertEqual(mac.link.state, ready)
        XCTAssertEqual(mac.outcomes, [.linked])
    }

    func testTheVaultTravelsAndSaysSo() async throws {
        let mac = device()
        mac.source.displayReadiness = .ready(hasSecureSnippets: true)
        mac.source.vault = ICloudLinkFile.Vault(
            kid: "k-0123456789ab", vaultSalt: SnippetCrypto.base64URL(SnippetCrypto.randomBytes(32)),
            kdf: .init(alg: "pbkdf2-hmac-sha256", iterations: 600_000,
                       saltP: SnippetCrypto.base64URL(SnippetCrypto.randomBytes(16))),
            keyWrap: "wrap", wrapRecovery: nil)
        // The wrap is no wrap: such a file must not leave the device.
        mac.link.open()
        mac.link.createCode()
        await wait(for: .failed(.keys), mac)
        XCTAssertFalse(cloud.hasZone)
        XCTAssertFalse(mac.mailbox.calls.contains(.saveZone))
    }

    func testNothingInADescriptionShowsTheCode() async throws {
        let mac = device()
        let code = try await showCode(mac)
        XCTAssertFalse("\(mac.link.state)".contains(code))
        XCTAssertFalse(String(reflecting: mac.link.state).contains(code))
        XCTAssertFalse(mac.reports.all.contains { "\($0)".contains(code) })
    }

    // MARK: - No code before the save

    func testTheCodeShowsOnlyAfterICloudConfirmedTheFile() async throws {
        let mac = device()
        mac.mailbox.hold(.save)
        mac.link.open()
        mac.link.createCode()
        await wait("the save should be under way") { mac.mailbox.isWaiting(at: .save) }
        XCTAssertEqual(mac.link.state, .publishing)
        XCTAssertNil(mac.code)
        mac.mailbox.release(.save)
        await wait("then the code") { mac.code != nil }
        XCTAssertNotNil(cloud.linkID)
    }

    func testAFailedSaveNeverShowsACodeAndLeavesNothing() async throws {
        for (error, failure) in [
            (CKError(.networkFailure), ICloudPhoneLinkFailure.offline), (CKError(.quotaExceeded), .storageFull),
            (CKError(.notAuthenticated), .account), (CKError(.serverRejectedRequest), .refused),
        ] {
            for call in [LinkMailbox.Call.saveZone, .save] {
                let mac = device()
                mac.mailbox.fails[call] = error
                mac.link.open()
                mac.link.createCode()
                await wait(for: .failed(failure), mac)
                await settle(mac)
                XCTAssertFalse(mac.states.contains { if case .showing = $0 { true } else { false } })
                assertNothingLeft(mac)
                XCTAssertEqual(mac.outcomes, [.failed(failure)])
            }
        }
    }

    func testTryAgainAfterAFailureMakesACode() async throws {
        let mac = device()
        mac.mailbox.fails[.saveZone] = CKError(.networkUnavailable)
        mac.link.open()
        mac.link.createCode()
        await wait(for: .failed(.offline), mac)
        mac.mailbox.fails = [:]
        mac.link.createCode()
        await wait("a code should show") { mac.code != nil }
        XCTAssertEqual(mac.source.prompts, 2, "every code asks the owner")
    }

    // MARK: - Refusals

    func testEveryMissingConditionKeepsTheCodeBack() async throws {
        for blocker in [ICloudPhoneLinkBlocker.syncUnfinished, .vaultKeyMissing, .vaultUnreadable] {
            let mac = device()
            mac.source.displayReadiness = .blocked(blocker)
            mac.link.open()
            mac.link.createCode()
            await settle(mac)
            XCTAssertEqual(mac.link.state, .explain(.blocked(blocker)))
            XCTAssertEqual(mac.source.prompts, 0)
            XCTAssertEqual(mac.mailbox.calls, [])
        }
    }

    func testCancellingTheOwnerCheckIsSilentAndTouchesNothing() async throws {
        let mac = device()
        mac.source.ownerFailure = ICloudPhoneLinkOwnerFailure.declined
        mac.link.open()
        mac.link.createCode()
        await wait("the prompt should have come") { mac.source.prompts == 1 }
        await wait(for: .explain(.ready(hasSecureSnippets: false)), mac)
        XCTAssertEqual(mac.mailbox.calls, [])
        XCTAssertTrue(mac.notes.accounts.isEmpty)
        XCTAssertEqual(mac.outcomes, [.ownerDeclined])
    }

    func testOwnerCheckFailuresHaveTheirOwnStates() async throws {
        let cases: [(any Error, ICloudPhoneLinkState)] = [
            (ICloudPhoneLinkOwnerFailure.unavailable, .failed(.ownerCheckUnavailable)),
            (ICloudPhoneLinkOwnerFailure.keys, .failed(.keys)),
            (ICloudPhoneLinkOwnerFailure.blocked(.vaultKeyMissing), .explain(.blocked(.vaultKeyMissing))),
            (CKError(.internalError), .failed(.keys)),
        ]
        for (error, state) in cases {
            let mac = device()
            mac.source.ownerFailure = error
            mac.link.open()
            mac.link.createCode()
            await wait(for: state, mac)
            XCTAssertEqual(mac.mailbox.calls, [])
        }
    }

    func testWithoutAConfirmedKeyThereIsNoFile() async throws {
        // The engine's key is not the stored one, or no round has bound an account.
        let mac = device()
        mac.source.keys = nil
        mac.link.open()
        mac.link.createCode()
        await wait(for: .explain(.blocked(.syncUnfinished)), mac)
        XCTAssertEqual(mac.mailbox.calls, [])
    }

    func testAnotherICloudAccountGetsNoFile() async throws {
        let mac = device()
        mac.mailbox.account = SyncAccountIdentity(Data(repeating: 8, count: 32))
        mac.link.open()
        mac.link.createCode()
        await wait(for: .failed(.account), mac)
        XCTAssertFalse(mac.mailbox.calls.contains(.saveZone))
        XCTAssertFalse(cloud.hasZone)
    }

    func testAnAccountThatChangesDuringTheSaveGetsNoCodeAndTheNoteStays() async throws {
        let mac = device()
        mac.mailbox.before[.save] = { mac.mailbox.account = SyncAccountIdentity(Data(repeating: 8, count: 32)) }
        mac.link.open()
        mac.link.createCode()
        await wait(for: .failed(.account), mac)
        XCTAssertEqual(mac.notes.accounts, [account], "it can only be cleaned when that account is back")
        XCTAssertFalse(mac.mailbox.calls.contains(.deleteZone), "that would be the other account's zone")

        mac.mailbox.account = account
        mac.link.cleanUp()
        await settle(mac)
        assertNothingLeft(mac)
    }

    func testAVaultThatComesOrGoesDuringThePromptEndsTheAttempt() async throws {
        let mac = device()
        mac.source.displayReadiness = .ready(hasSecureSnippets: true)
        mac.source.vault = nil
        mac.link.open()
        mac.link.createCode()
        await wait(for: .failed(.keys), mac)
        XCTAssertEqual(mac.mailbox.calls, [])
    }

    // MARK: - Closing

    func testClosingDuringThePromptMakesNothing() async throws {
        let mac = device()
        mac.source.holdsPrompt = true
        mac.link.open()
        mac.link.createCode()
        await wait("the prompt should be up") { mac.source.isPrompting }
        mac.link.close()
        XCTAssertEqual(mac.link.state, .explain(.ready(hasSecureSnippets: false)))
        mac.source.answerPrompt()
        await settle(mac)
        XCTAssertEqual(mac.mailbox.calls, [])
        XCTAssertEqual(mac.outcomes, [.withdrawn])
    }

    func testClosingAtEveryStepOfPublishingLeavesNothing() async throws {
        for step in [LinkMailbox.Call.identity, .saveZone, .save] {
            let mac = device()
            mac.mailbox.hold(step)
            mac.link.open()
            mac.link.createCode()
            await wait("should be at \(step)") { mac.mailbox.isWaiting(at: step) }
            mac.link.close()
            XCTAssertEqual(mac.link.state, .explain(.ready(hasSecureSnippets: false)))
            mac.mailbox.release(step)
            await settle(mac)
            XCTAssertNil(mac.code)
            assertNothingLeft(mac)
        }
    }

    func testClosingWhileTheCodeShowsRemovesTheFile() async throws {
        let mac = device()
        _ = try await showCode(mac)
        mac.link.close()
        XCTAssertFalse(mac.clock.isTicking)
        await settle(mac)
        assertNothingLeft(mac)
        XCTAssertEqual(mac.outcomes, [.withdrawn])
    }

    func testQuittingWaitsForTheRemoval() async throws {
        let mac = device()
        _ = try await showCode(mac)
        XCTAssertTrue(mac.link.hasCodeToWithdraw)
        await mac.link.closeAndWait()
        assertNothingLeft(mac)
        XCTAssertFalse(mac.link.hasCodeToWithdraw)
    }

    // MARK: - The end of the ten minutes

    func testTheCodeExpiresAfterTenMinutesAndTheZoneGoes() async throws {
        let mac = device()
        var countdown: [Int] = []
        mac.link.onCountdown = { countdown.append($0) }
        _ = try await showCode(mac)
        mac.link.setVisible(false)
        mac.clock.advance(599)
        XCTAssertNotNil(mac.code)
        XCTAssertEqual(countdown, [1])
        mac.clock.advance(1)
        await wait(for: .expired, mac)
        XCTAssertEqual(countdown, [1, 0])
        await settle(mac)
        assertNothingLeft(mac)
        XCTAssertEqual(mac.outcomes, [.expired])
    }

    func testTheTimeCountsFromBeforeTheSave() async throws {
        let mac = device()
        mac.mailbox.hold(.save)
        mac.link.open()
        mac.link.createCode()
        await wait("saving") { mac.mailbox.isWaiting(at: .save) }
        mac.clock.now += 20
        mac.mailbox.release(.save)
        await wait("a code") { mac.code != nil }
        XCTAssertEqual(mac.link.remainingSeconds, 580)
    }

    func testAFileTakenAtTheLastMomentIsLinkedNotExpired() async throws {
        let mac = device()
        _ = try await showCode(mac)
        mac.link.setVisible(false)
        cloud.phoneTakesTheFile()
        mac.clock.advance(601)
        await wait(for: .linked, mac)
        await settle(mac)
        assertNothingLeft(mac)
    }

    func testAnAnswerThatNeverComesDoesNotKeepAnOldCodeOnScreen() async throws {
        let mac = device()
        _ = try await showCode(mac)
        mac.link.setVisible(false)
        mac.mailbox.hold(.look)
        mac.clock.advance(600)
        await wait("asking") { mac.mailbox.isWaiting(at: .look) }
        XCTAssertNotNil(mac.code)
        mac.clock.advance(5)
        XCTAssertEqual(mac.link.state, .expired)
        mac.mailbox.release(.look)
        await settle(mac)
        XCTAssertEqual(mac.link.state, .expired)
        assertNothingLeft(mac)
    }

    func testAHiddenSheetAsksNothingAndSettlesWhenItIsBack() async throws {
        let phone = device()
        _ = try await showCode(phone)
        let calls = phone.mailbox.calls.count
        phone.link.setVisible(false)
        for _ in 0..<10 { phone.clock.advance(3) }
        await settle(phone)
        XCTAssertEqual(phone.mailbox.calls.count, calls)
        // Asleep: time passes and no timer fires.
        phone.clock.now += 1_000
        phone.link.setVisible(true)
        await wait(for: .expired, phone)
    }

    // MARK: - Sync changes while the code shows

    func testTheCodeGoesWhenSyncStopsHaltsOrChangesProvider() async throws {
        let mac = device()
        _ = try await showCode(mac)
        mac.source.isSyncing = false
        mac.source.displayReadiness = .blocked(.syncUnfinished)
        mac.source.onChange?()
        await wait(for: .failed(.syncChanged), mac)
        await settle(mac)
        assertNothingLeft(mac)
    }

    func testSyncThatChangesDuringTheSaveShowsNoCode() async throws {
        let mac = device()
        mac.mailbox.before[.save] = { mac.source.isSyncing = false }
        mac.link.open()
        mac.link.createCode()
        await wait(for: .failed(.syncChanged), mac)
        XCTAssertFalse(mac.states.contains { if case .showing = $0 { true } else { false } })
        await settle(mac)
        assertNothingLeft(mac)
    }

    func testARoundOrANetworkErrorDoesNotEndTheCode() async throws {
        let mac = device()
        _ = try await showCode(mac)
        mac.source.displayReadiness = .blocked(.syncUnfinished) // the last round did not end well
        mac.source.onChange?()
        mac.mailbox.fails[.look] = CKError(.networkFailure)
        mac.clock.advance(3)
        await settle(mac)
        XCTAssertNotNil(mac.code)
        mac.mailbox.fails = [:]
        cloud.phoneTakesTheFile()
        mac.clock.advance(3)
        await wait(for: .linked, mac)
    }

    // MARK: - "Linked" is only said when it is certain

    func testARemovedZoneOrAnotherAccountIsNotLinked() async throws {
        let mac = device()
        _ = try await showCode(mac)
        mac.mailbox.account = SyncAccountIdentity(Data(repeating: 8, count: 32))
        cloud.phoneTakesTheFile() // what an empty database of another account looks like
        mac.clock.advance(3)
        await settle(mac)
        XCTAssertNotNil(mac.code)

        mac.mailbox.account = account
        cloud.hasZone = false
        mac.clock.advance(3)
        await wait(for: .failed(.replaced), mac)
    }

    // MARK: - Two codes

    func testASecondCodeOnTheSameDeviceReplacesTheFirst() async throws {
        let mac = device()
        let first = try await showCode(mac)
        mac.link.close()
        let second = try await showCode(mac)
        XCTAssertNotEqual(first, second)
        await settle(mac)
        let file = try XCTUnwrap(cloud.record?.file, "removing the first must not remove the second")
        XCTAssertNoThrow(try ICloudLinkFile.open(file, code: second, signedIn: account))
        XCTAssertThrowsError(try ICloudLinkFile.open(file, code: first, signedIn: account))
    }

    func testAnotherDevicesNewerCodeStaysAndThisOneSaysSo() async throws {
        let mac = device()
        let phone = device()
        _ = try await showCode(mac)
        _ = try await showCode(phone)
        let newer = cloud.linkID
        mac.clock.advance(3)
        await wait(for: .failed(.replaced), mac)
        await settle(mac)
        XCTAssertEqual(cloud.linkID, newer)
        phone.clock.advance(3)
        await settle(phone)
        XCTAssertNotNil(phone.code, "the newer code still works")

        // And closing, too, leaves it.
        mac.link.close()
        await settle(mac)
        XCTAssertEqual(cloud.linkID, newer)
    }

    // MARK: - Our file never stays, theirs always does

    func testAFileWrittenBetweenLookingAndEmptyingStays() async throws {
        let mac = device()
        let other = device()
        _ = try await showCode(mac)
        let theirs = try ICloudLinkFile.seal(
            .init(account: account, material: SnippetCrypto.randomBytes(64), vault: nil), kit: .init())
        mac.mailbox.before[.empty] = { self.cloud.put(theirs) }
        mac.link.close()
        await settle(mac)
        XCTAssertEqual(cloud.record?.file, theirs)
        XCTAssertFalse(mac.mailbox.calls.contains(.deleteZone))
        _ = other
    }

    func testAFileWrittenBetweenEmptyingAndRemovingTheZoneStays() async throws {
        let mac = device()
        _ = try await showCode(mac)
        let theirs = try ICloudLinkFile.seal(
            .init(account: account, material: SnippetCrypto.randomBytes(64), vault: nil), kit: .init())
        mac.mailbox.before[.empty] = {
            // The next look, the one before the zone would go, finds it.
            mac.mailbox.before[.look] = { self.cloud.put(theirs) }
        }
        mac.link.close()
        await settle(mac)
        XCTAssertEqual(cloud.record?.file, theirs)
        XCTAssertFalse(mac.mailbox.calls.contains(.deleteZone))
    }

    func testAPhoneThatTakesTheFileWhileItIsBeingRemovedIsLinked() async throws {
        let mac = device()
        _ = try await showCode(mac)
        mac.link.setVisible(false)
        mac.mailbox.before[.empty] = { self.cloud.phoneTakesTheFile() }
        mac.clock.advance(600)
        await wait(for: .linked, mac)
        await settle(mac)
        assertNothingLeft(mac)
    }

    func testAnyFailedStepOfTheRemovalIsRepeatedLater() async throws {
        for step in [LinkMailbox.Call.identity, .look, .empty, .deleteZone] {
            let mac = device()
            _ = try await showCode(mac)
            mac.mailbox.fails[step] = CKError(.networkFailure)
            mac.link.close()
            await settle(mac)
            XCTAssertEqual(mac.notes.accounts, [account], "\(step)")
            XCTAssertTrue(cloud.hasZone, "\(step)")
            // With the record emptied, only an empty zone is left.
            XCTAssertEqual(mac.outcomes, step == .deleteZone ? [.withdrawn] : [.withdrawn, .notRemoved])

            mac.mailbox.fails = [:]
            mac.source.onChange?() // the next round
            await settle(mac)
            assertNothingLeft(mac)
        }
    }

    func testLostAnswersLeaveNothingEither() async throws {
        for step in [LinkMailbox.Call.saveZone, .save] {
            let mac = device()
            mac.mailbox.losesAnswer = [step]
            mac.link.open()
            mac.link.createCode()
            await wait(for: .failed(.offline), mac)
            await settle(mac)
            assertNothingLeft(mac)
        }
        for step in [LinkMailbox.Call.empty, .deleteZone] {
            let mac = device()
            _ = try await showCode(mac)
            mac.mailbox.losesAnswer = [step]
            mac.link.close()
            await settle(mac)
            XCTAssertFalse(cloud.holdsKeys)
            XCTAssertEqual(mac.notes.accounts, [account])
            mac.mailbox.losesAnswer = []
            mac.link.cleanUp()
            await settle(mac)
            assertNothingLeft(mac)
        }
    }

    func testAnOldFileIsStillOursAfterALaterAttemptFailed() async throws {
        let mac = device()
        _ = try await showCode(mac)
        // Neither removing the first nor making a second gets through.
        mac.mailbox.fails = [.look: CKError(.networkFailure), .saveZone: CKError(.networkFailure)]
        mac.link.close()
        mac.link.open()
        mac.link.createCode()
        await wait(for: .failed(.offline), mac)
        await settle(mac)
        XCTAssertTrue(cloud.holdsKeys)

        mac.mailbox.fails = [:]
        mac.link.cleanUp()
        await settle(mac)
        assertNothingLeft(mac)
    }

    func testANoteStaysBesideAnotherDevicesFileUntilTheZoneIsEmpty() async throws {
        let mac = device()
        let phone = device()
        _ = try await showCode(mac)
        _ = try await showCode(phone)
        mac.link.close()
        await settle(mac)
        XCTAssertEqual(mac.notes.accounts, [account], "a save that lost its answer could still land")
        phone.link.close()
        await settle(phone)
        mac.link.cleanUp()
        await settle(mac)
        assertNothingLeft(mac)
    }

    // MARK: - Crashes

    func testTheNoteIsWrittenBeforeTheZone() async throws {
        let mac = device()
        mac.mailbox.hold(.saveZone)
        mac.link.open()
        mac.link.createCode()
        await wait("making the zone") { mac.mailbox.isWaiting(at: .saveZone) }
        XCTAssertFalse(cloud.hasZone)
        XCTAssertEqual(mac.notes.accounts, [account])
        mac.mailbox.release(.saveZone)
        await settle(mac)
    }

    func testTheNextLaunchRemovesWhatACrashLeft() async throws {
        for step in [LinkMailbox.Call.save, .look] {
            cloud = LinkCloud()
            let defaults = newDefaults()
            let crashed = device(defaults)
            if step == .save {
                // Zone there, record not. The dead process never gets any further.
                crashed.mailbox.hold(.save)
                crashed.link.open()
                crashed.link.createCode()
                await wait("saving") { crashed.mailbox.isWaiting(at: .save) }
                XCTAssertTrue(cloud.hasZone)
            } else {
                _ = try await showCode(crashed)
                XCTAssertTrue(cloud.holdsKeys)
            }

            let relaunched = device(defaults)
            relaunched.link.cleanUp()
            await settle(relaunched)
            assertNothingLeft(relaunched)
            XCTAssertEqual(relaunched.outcomes.contains(.cleanedUp), step == .look)

            crashed.mailbox.release(.save)
            crashed.link.close()
            await settle(crashed)
        }
    }

    func testWithoutANoteICloudIsNeverAsked() async throws {
        let mac = device()
        mac.link.cleanUp()
        mac.source.onChange?()
        await settle(mac)
        XCTAssertEqual(mac.mailbox.calls, [])
    }

    func testCleaningUpLeavesAShowingCodeAlone() async throws {
        let mac = device()
        _ = try await showCode(mac)
        mac.link.cleanUp()
        mac.source.onChange?()
        await settle(mac)
        XCTAssertNotNil(mac.code)
        XCTAssertTrue(cloud.holdsKeys)
    }
}
