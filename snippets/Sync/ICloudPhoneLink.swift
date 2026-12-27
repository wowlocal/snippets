import CryptoKit
import Foundation
import LocalAuthentication

// App targets only (macOS and iOS).

// MARK: - What it needs from the app

/// The library side of linking a phone: what sync and the vault look like, the owner check,
/// and the keys. `ICloudPhoneLinkLibrary` is the real one.
///
/// Nothing here may create a key or a vault. What this device does not have is a reason to
/// refuse, or "no vault"; a key minted for the phone's sake would split the library.
@MainActor
protocol ICloudPhoneLinkSource: AnyObject {
    var isOffered: Bool { get }
    /// From state already in memory, for drawing.
    var displayReadiness: ICloudPhoneLinkReadiness { get }
    /// False as soon as a code that shows has to go: iCloud is no longer the provider, or
    /// sync is off, halted or restarting under another key.
    var isSyncing: Bool { get }
    /// Called when any of the above may have changed.
    var onChange: (() -> Void)? { get set }

    /// Asks the Keychain as well. Decides whether a code may be made.
    func readiness() async -> ICloudPhoneLinkReadiness

    /// Asks the device owner, always, and returns the vault with its key wrapped under
    /// `secret`, or nil when there is no vault. Throws `ICloudPhoneLinkOwnerFailure`.
    func authorize(wrappingUnder secret: Data, reason: String) async throws -> ICloudLinkFile.Vault?

    /// The wire key the running engine uses, if it is the stored one, and the account the
    /// last synced round belongs to.
    func confirmedLibrary() async -> ICloudPhoneLinkKeys?
}

struct ICloudPhoneLinkKeys {
    let wireKey: Data
    let account: SyncAccountIdentity
}

enum ICloudPhoneLinkOwnerFailure: Error, Equatable {
    /// Cancelled, or not recognized. Silent.
    case declined
    /// This device has nothing to ask for.
    case unavailable
    case blocked(ICloudPhoneLinkBlocker)
    /// The vault's key could not be wrapped.
    case keys
}

/// The codes this device has put in iCloud and does not yet know to be gone, by account.
/// Written before the zone is made, so that a crash at any later point leaves a note.
///
/// Every link id stays until the zone has been seen without it. If only the newest were
/// kept, an older file that could not be removed would pass for another device's after the
/// next failed attempt, and stay.
///
/// An account is stored as the opaque hash `Sync/base.json` holds too, and is never logged.
/// Its notes outlive a switch to another account: only when it is back can its zone be
/// cleaned.
@MainActor
final class ICloudPhoneLinkNotes {
    static let defaultsKey = "SnippetsICloudLinkLeftBehind"
    private let defaults: UserDefaults

    /// No default: a hosted Mac test must not read, act on or remove the notes of the
    /// Debug app a person uses, which has the same bundle identifier.
    init(defaults: UserDefaults) { self.defaults = defaults }

    private var stored: [String: [String]] {
        get { defaults.dictionary(forKey: Self.defaultsKey) as? [String: [String]] ?? [:] }
        set {
            if newValue.isEmpty {
                defaults.removeObject(forKey: Self.defaultsKey)
            } else {
                defaults.set(newValue, forKey: Self.defaultsKey)
            }
            _ = defaults.synchronize()
        }
    }

    var accounts: [SyncAccountIdentity] {
        stored.keys.sorted().compactMap { key in
            guard let account = Data(base64Encoded: key), account.count == 32 else { return nil }
            return SyncAccountIdentity(account)
        }
    }

    func add(_ linkID: UUID, account: SyncAccountIdentity) {
        stored[account.data.base64EncodedString(), default: []].append(linkID.uuidString)
    }

    func contains(_ linkID: UUID?, account: SyncAccountIdentity) -> Bool {
        guard let linkID else { return false }
        return stored[account.data.base64EncodedString()]?.contains(linkID.uuidString) == true
    }

    func removeAll(account: SyncAccountIdentity) {
        stored[account.data.base64EncodedString()] = nil
    }
}

/// How an attempt ended, for diagnostics. Holds nothing of the code, the account or the keys.
struct ICloudPhoneLinkReport {
    enum Outcome: Equatable {
        case linked, expired, withdrawn, ownerDeclined
        case blocked(ICloudPhoneLinkBlocker)
        case failed(ICloudPhoneLinkFailure)
        /// The file could not be removed. A later `cleanUp` tries again.
        case notRemoved
        /// A file left by an earlier attempt was removed.
        case cleanedUp
    }

    let outcome: Outcome
    var codeShown = false
    var hasVault: Bool?
    var duration: TimeInterval = 0
    var error: (any Error)?

    var event: DiagnosticEvent {
        let (outcome, reason): (DiagnosticPhoneLinkOutcome, DiagnosticPhoneLinkReason?) = switch outcome {
        case .linked: (.linked, nil)
        case .expired: (.expired, nil)
        case .withdrawn: (.withdrawn, nil)
        case .ownerDeclined: (.ownerDeclined, nil)
        case .notRemoved: (.notRemoved, nil)
        case .cleanedUp: (.cleanedUp, nil)
        case .blocked(.syncUnfinished): (.failed, .syncUnfinished)
        case .blocked(.vaultKeyMissing): (.failed, .vaultKeyMissing)
        case .blocked(.vaultUnreadable): (.failed, .vaultUnreadable)
        case .failed(.offline): (.failed, .offline)
        case .failed(.account): (.failed, .account)
        case .failed(.storageFull): (.failed, .storageFull)
        case .failed(.refused): (.failed, .refused)
        case .failed(.keys): (.failed, .keys)
        case .failed(.ownerCheckUnavailable): (.failed, .ownerCheckUnavailable)
        case .failed(.replaced): (.failed, .replaced)
        case .failed(.syncChanged): (.failed, .syncChanged)
        }
        return .phoneLink(DiagnosticPhoneLink(
            outcome: outcome, reason: reason, codeShown: codeShown, hasVault: hasVault,
            durationMilliseconds: Int64((duration * 1_000).rounded()),
            failure: error.map { DiagnosticFailure(CloudKitLinkErrors.cause(of: $0) ?? $0) }))
    }
}

struct ICloudPhoneLinkClock {
    /// Seconds that go on while the device sleeps.
    var now: @MainActor () -> TimeInterval
    /// Calls back about once a second until the returned closure is called.
    var everySecond: @MainActor (_ tick: @escaping @MainActor () -> Void) -> @MainActor () -> Void

    static var live: ICloudPhoneLinkClock {
        let clock = ContinuousClock()
        let start = clock.now
        return ICloudPhoneLinkClock(
            now: { (clock.now - start) / .seconds(1) },
            everySecond: { tick in
                let timer = Timer(timeInterval: 1, repeats: true) { _ in MainActor.assumeIsolated { tick() } }
                // `.common`: the countdown goes on while a menu is open or a list scrolls.
                RunLoop.main.add(timer, forMode: .common)
                return { timer.invalidate() }
            })
    }
}

// MARK: - The state machine

/// Makes a code, waits for the phone, and takes everything back.
///
/// The rules the order of the steps enforces:
///
/// - The code is not in `state`, nor anywhere else a screen could find it, before iCloud has
///   confirmed the file.
/// - The note for cleaning up is stored before the zone is made, and goes only when the zone
///   is known to be gone or to hold somebody else's file.
/// - Whatever ends an attempt also empties the zone: the phone took the file, ten minutes
///   passed, the sheet closed, sync changed, or a step failed halfway.
/// - Work on the zone runs one piece after the other, so removing an old code can never
///   remove the one made after it.
/// - Another device's newer file is recognized by its link id and left alone. Ours is
///   emptied only in the version we saw, and the zone goes only after it was seen empty.
///   CloudKit has no conditional zone deletion; a code another device saves in that last
///   moment is lost, which that device shows as "no longer works", never as linked.
@MainActor
final class ICloudPhoneLink: ICloudPhoneLinking {
    /// The phone refuses a file older than this by the server's clocks.
    static let lifetime: TimeInterval = 600
    static let lookupInterval: TimeInterval = 3
    /// The longest a code that is over stays on screen while iCloud is asked whether the
    /// phone took it at the last moment.
    static let endingLimit: TimeInterval = 5

    private(set) var state: ICloudPhoneLinkState
    var onStateChange: ((ICloudPhoneLinkState) -> Void)?
    private(set) var remainingSeconds: Int?
    var onCountdown: ((Int) -> Void)?
    var isOffered: Bool { source.isOffered }

    /// Runs a removal while the system would let the app sleep (iOS). The argument is to be
    /// called when it is done.
    var keepAwake: (_ work: (@escaping () -> Void) -> Void) -> Void = { $0({}) }

    private let source: any ICloudPhoneLinkSource
    private let publisher: any ICloudLinkPublishing
    private let notes: ICloudPhoneLinkNotes
    private let clock: ICloudPhoneLinkClock
    private let report: (ICloudPhoneLinkReport) -> Void

    /// One press of Create Code…, until something ends it.
    private struct Attempt {
        let number: Int
        let kit: ICloudLinkFile.Kit
        let started: TimeInterval
        var hasVault: Bool?
        /// Set once the file is in iCloud.
        var account: SyncAccountIdentity?
        var validUntil: TimeInterval = 0
        var lastLookup: TimeInterval = 0
        var isLooking = false
        var isShown = false
        /// The code is over and will be replaced by this state.
        var ending: (state: ICloudPhoneLinkState, since: TimeInterval)?
        var isReported = false
    }

    private var attempt: Attempt?
    private var attempts = 0
    private var isOpen = false
    private var isVisible = true
    private var stopTicking: (() -> Void)?
    private var refresh: Task<Void, Never>?
    /// The last piece of work on the zone, and how many have not ended.
    private var zoneWork: Task<Void, Never>?
    private var zoneWorkCount = 0
    private var isCleaningUp = false
    /// Said once until a removal succeeds, not at every round that tries again.
    private var saidNotRemoved = false

    init(
        source: any ICloudPhoneLinkSource,
        publisher: any ICloudLinkPublishing,
        notes: ICloudPhoneLinkNotes,
        clock: ICloudPhoneLinkClock = .live,
        report: @escaping (ICloudPhoneLinkReport) -> Void = { Diagnostics.record($0.event) }
    ) {
        self.source = source
        self.publisher = publisher
        self.notes = notes
        self.clock = clock
        self.report = report
        state = .explain(source.displayReadiness)
        source.onChange = { [weak self] in self?.sourceChanged() }
    }

    // MARK: - ICloudPhoneLinking

    func open() {
        isOpen = true
        isVisible = true
        guard attempt == nil else { return }
        set(.explain(source.displayReadiness))
        refreshReadiness()
    }

    func createCode() {
        switch state {
        case .explain(.ready), .expired, .failed: break
        default: return
        }
        attempts += 1
        let kit = ICloudLinkFile.Kit()
        let attempt = Attempt(number: attempts, kit: kit, started: clock.now())
        self.attempt = attempt
        refresh?.cancel()
        set(.authenticating)
        Task { await run(attempt.number, kit) }
    }

    func close() {
        isOpen = false
        refresh?.cancel()
        if let attempt {
            conclude(.withdrawn)
            self.attempt = nil
            // Before the file is there, `publish` sees that its attempt is gone and cleans up.
            if let account = attempt.account { withdrawLater(account) }
        }
        set(.explain(source.displayReadiness))
    }

    func setVisible(_ visible: Bool) {
        isVisible = visible
        // The timers slept with the app: settle at once what is over by now.
        if visible, stopTicking != nil { tick() }
    }

    // MARK: - Leaving nothing behind

    /// Removes what a crash, a quit or a failed removal left in iCloud. Called at launch, and
    /// while sync is well. Does not touch CloudKit unless there is a note.
    func cleanUp() {
        // An attempt under way ends in a removal that covers all notes.
        switch state {
        case .authenticating, .publishing, .showing: return
        default: break
        }
        let accounts = notes.accounts
        guard !isCleaningUp, !accounts.isEmpty else { return }
        isCleaningUp = true
        stayAwake(for: onZone {
            for account in accounts where await self.withdraw(account) == .removed {
                self.report(ICloudPhoneLinkReport(outcome: .cleanedUp))
            }
            self.isCleaningUp = false
        })
    }

    /// Whether quitting now would leave a file in iCloud.
    var hasCodeToWithdraw: Bool { attempt?.account != nil || zoneWorkCount > 0 }

    /// Closes and returns when the removal has ended, one way or the other.
    func closeAndWait() async {
        close()
        await zoneWork?.value
    }

    // MARK: - Creating a code

    private func isCurrent(_ number: Int) -> Bool { attempt?.number == number }

    private func run(_ number: Int, _ kit: ICloudLinkFile.Kit) async {
        let readiness = await source.readiness()
        guard isCurrent(number) else { return }
        guard case .ready(let hasVault) = readiness else { return giveUp(readiness) }
        attempt?.hasVault = hasVault

        let vault: ICloudLinkFile.Vault?
        do {
            vault = try await source.authorize(
                wrappingUnder: kit.secret, reason: ICloudPhoneLinkText.ownerReason)
        } catch {
            guard isCurrent(number) else { return }
            switch error as? ICloudPhoneLinkOwnerFailure {
            case .declined:
                conclude(.ownerDeclined)
                attempt = nil
                set(.explain(readiness))
                refreshReadiness()
            case .blocked(let blocker): giveUp(.blocked(blocker))
            case .unavailable: finish(.failed(.ownerCheckUnavailable))
            case .keys, nil: finish(.failed(.keys))
            }
            return
        }
        guard isCurrent(number) else { return }
        // A vault that came or went during the prompt is not the one the user was told about.
        guard (vault != nil) == hasVault else { return finish(.failed(.keys)) }
        set(.publishing)

        let result = await onZone { await self.publish(number, kit, vault) }.value
        guard isCurrent(number) else { return }
        switch result {
        case .success(let account):
            guard source.isSyncing else {
                withdrawLater(account)
                return finish(.failed(.syncChanged))
            }
            attempt?.isShown = true
            attempt?.lastLookup = clock.now()
            remainingSeconds = secondsLeft(until: attempt?.validUntil ?? 0)
            startTicking()
            set(.showing(ICloudPhoneLinkCode(text: kit.code)))
        case .failure(.blocked):
            giveUp(.blocked(.syncUnfinished))
        case .failure(.failed(let failure, let error)):
            finish(.failed(failure), error: error)
        }
    }

    private enum PublishFailure: Error {
        /// The conditions no longer hold.
        case blocked
        case failed(ICloudPhoneLinkFailure, (any Error)? = nil)
    }

    /// Everything between the owner's consent and a file in iCloud. Leaves nothing behind
    /// unless it succeeds for an attempt that still counts.
    private func publish(
        _ number: Int, _ kit: ICloudLinkFile.Kit, _ vault: ICloudLinkFile.Vault?
    ) async -> Result<SyncAccountIdentity, PublishFailure> {
        guard let library = await source.confirmedLibrary() else { return .failure(.blocked) }
        let account = library.account
        let file: Data
        do {
            // Another account's database is no place for these keys, sealed or not.
            guard try await publisher.accountIdentity() == account else { return .failure(.failed(.account)) }
            file = try ICloudLinkFile.seal(
                .init(account: account, material: library.wireKey, vault: vault), kit: kit)
        } catch let error as ICloudLinkFile.Failure {
            return .failure(.failed(.keys, error))
        } catch {
            return .failure(.failed(CloudKitLinkErrors.failure(for: error), error))
        }
        guard isCurrent(number) else { return .failure(.blocked) }

        notes.add(kit.linkID, account: account)
        var failure: PublishFailure?
        var validUntil: TimeInterval = 0
        do {
            try await publisher.saveZone()
            if isCurrent(number) {
                // Counted from before the save, so that this device never shows a code the
                // phone already refuses.
                validUntil = clock.now() + Self.lifetime
                try await publisher.save(file)
                // The account may have changed under the calls.
                if try await publisher.accountIdentity() != account { failure = .failed(.account) }
            }
        } catch {
            failure = .failed(CloudKitLinkErrors.failure(for: error), error)
        }
        if failure == nil, isCurrent(number) {
            // Here and not in `run`: from this moment on it is `close` that has to remove it.
            attempt?.account = account
            attempt?.validUntil = validUntil
            return .success(account)
        }
        // A save whose answer got lost may have landed: remove it whatever was reported.
        _ = await withdraw(account)
        return .failure(failure ?? .blocked)
    }

    // MARK: - While the code shows

    private func startTicking() {
        stopTicking?()
        stopTicking = clock.everySecond { [weak self] in self?.tick() }
    }

    private func secondsLeft(until end: TimeInterval) -> Int {
        max(0, Int((end - clock.now()).rounded(.up)))
    }

    private func tick() {
        guard case .showing = state, let attempt else { return }
        let left = secondsLeft(until: attempt.validUntil)
        if left != remainingSeconds {
            remainingSeconds = left
            onCountdown?(left)
        }
        if let ending = attempt.ending {
            if clock.now() - ending.since >= Self.endingLimit { finish(ending.state) }
            return
        }
        if left == 0 { return end(with: .expired) }
        if !source.isSyncing { return end(with: .failed(.syncChanged)) }
        if isVisible, !attempt.isLooking, clock.now() - attempt.lastLookup >= Self.lookupInterval {
            look(attempt)
        }
    }

    private func look(_ looking: Attempt) {
        guard let account = looking.account else { return }
        attempt?.isLooking = true
        attempt?.lastLookup = clock.now()
        Task {
            let found = await look(account)
            guard isCurrent(looking.number), case .showing = state else { return }
            attempt?.isLooking = false
            guard attempt?.ending == nil else { return }
            switch found {
            case nil: break
            case .letter(let letter) where notes.contains(ICloudLinkFile.linkID(of: letter.file), account: account):
                break
            case .noRecord:
                withdrawLater(account)
                finish(.linked)
            case .noZone, .emptied, .letter:
                withdrawLater(account)
                finish(.failed(.replaced))
            }
        }
    }

    /// The code is over. iCloud is asked once more, because "nothing was shared" must not be
    /// said of a file the phone took a second ago.
    private func end(with state: ICloudPhoneLinkState) {
        guard let ended = attempt, let account = ended.account else { return }
        attempt?.ending = (state, clock.now())
        let removal = onZone { await self.withdraw(account) }
        stayAwake(for: removal)
        Task {
            let outcome = await removal.value
            guard isCurrent(ended.number) else { return }
            // Later than `endingLimit`, `state` shows already and only this corrects it.
            finish(outcome == .taken ? .linked : state)
        }
    }

    private func sourceChanged() {
        if case .showing = state, attempt?.ending == nil, !source.isSyncing {
            end(with: .failed(.syncChanged))
        }
        if case .explain = state {
            set(.explain(source.displayReadiness))
            if isOpen { refreshReadiness() }
        }
        if source.isSyncing, source.displayReadiness != .blocked(.syncUnfinished) { cleanUp() }
    }

    private func refreshReadiness() {
        refresh?.cancel()
        refresh = Task {
            let readiness = await source.readiness()
            guard !Task.isCancelled, attempt == nil, case .explain = state else { return }
            set(.explain(readiness))
        }
    }

    // MARK: - Work on the zone

    private enum Withdrawal: Sendable {
        /// Our file was there and is gone now.
        case removed
        /// The zone was there without the file: the phone took it, or it was never saved.
        case taken
        /// Another device made a newer code, which stays, or removed the zone.
        case replaced
        /// iCloud could not be asked or did not do it. The note stays for `cleanUp`.
        case unknown
    }

    /// What lies in `account`'s zone, or nil when that is not certain. In another account's
    /// database there is no file either, hence the check after looking.
    private func look(_ account: SyncAccountIdentity) async -> ICloudLinkZoneContent? {
        guard let content = try? await publisher.look(),
              (try? await publisher.accountIdentity()) == account else { return nil }
        return content
    }

    private func withdraw(_ account: SyncAccountIdentity) async -> Withdrawal {
        let outcome = await removeFile(account)
        if outcome != .unknown {
            saidNotRemoved = false
        } else if !saidNotRemoved {
            saidNotRemoved = true
            report(ICloudPhoneLinkReport(outcome: .notRemoved))
        }
        return outcome
    }

    private func removeFile(_ account: SyncAccountIdentity) async -> Withdrawal {
        var removedOurs = false
        // Again when a file changed between looking and emptying. A phone and a few devices
        // do not change it more often than this; if they do, the note stays.
        for _ in 0..<4 {
            switch await look(account) {
            case nil:
                return .unknown
            case .noZone?:
                notes.removeAll(account: account)
                return removedOurs ? .removed : .replaced
            case let content? where content == .noRecord || content == .emptied:
                do {
                    try await publisher.deleteZone()
                    notes.removeAll(account: account)
                } catch {
                    // Nothing of ours is in it any more. The note gets the zone removed later.
                }
                // Emptied by an earlier try whose answer got lost is not taken by a phone.
                return content == .noRecord && !removedOurs ? .taken : .removed
            case .letter(let letter)?:
                guard notes.contains(ICloudLinkFile.linkID(of: letter.file), account: account) else {
                    // One record, one file: ours is not there. The note stays until the zone
                    // is seen without a file, as a save that lost its answer may land late.
                    return removedOurs ? .removed : .replaced
                }
                guard let emptied = try? await publisher.empty(letter) else { return .unknown }
                if emptied { removedOurs = true }
            default:
                return .unknown
            }
        }
        return .unknown
    }

    private func withdrawLater(_ account: SyncAccountIdentity) {
        stayAwake(for: onZone { await self.withdraw(account) })
    }

    private func stayAwake<T: Sendable>(for work: Task<T, Never>) {
        keepAwake { finished in
            Task {
                _ = await work.value
                finished()
            }
        }
    }

    /// Runs `work` after all earlier work on the zone. In line before this returns, so that
    /// what is asked for first also happens first.
    private func onZone<T: Sendable>(_ work: @escaping @MainActor () async -> T) -> Task<T, Never> {
        let before = zoneWork
        zoneWorkCount += 1
        let task = Task { @MainActor in
            await before?.value
            let result = await work()
            self.zoneWorkCount -= 1
            return result
        }
        zoneWork = Task { @MainActor in _ = await task.value }
        return task
    }

    // MARK: - State

    /// Back to the start, which says what is missing.
    private func giveUp(_ readiness: ICloudPhoneLinkReadiness) {
        if case .blocked(let blocker) = readiness { conclude(.blocked(blocker)) }
        attempt = nil
        set(.explain(readiness))
    }

    private func finish(_ state: ICloudPhoneLinkState, error: (any Error)? = nil) {
        switch state {
        case .linked: conclude(.linked)
        case .expired: conclude(.expired)
        case .failed(let failure): conclude(.failed(failure), error: error)
        default: break
        }
        // Its removal is under way.
        attempt?.account = nil
        set(state)
    }

    private func conclude(_ outcome: ICloudPhoneLinkReport.Outcome, error: (any Error)? = nil) {
        guard let attempt, !attempt.isReported else { return }
        self.attempt?.isReported = true
        report(ICloudPhoneLinkReport(
            outcome: outcome, codeShown: attempt.isShown, hasVault: attempt.hasVault,
            duration: clock.now() - attempt.started, error: error))
    }

    private func set(_ new: ICloudPhoneLinkState) {
        if case .showing = new {} else {
            stopTicking?()
            stopTicking = nil
            remainingSeconds = nil
        }
        guard new != state else { return }
        state = new
        onStateChange?(new)
    }
}

/// macOS 14, which has no iCloud sync: the button is absent.
@MainActor
final class ICloudPhoneLinkUnavailable: ICloudPhoneLinking {
    let isOffered = false
    let state = ICloudPhoneLinkState.explain(.blocked(.syncUnfinished))
    var onStateChange: ((ICloudPhoneLinkState) -> Void)?
    let remainingSeconds: Int? = nil
    var onCountdown: ((Int) -> Void)?

    func open() {}
    func createCode() {}
    func close() {}
    func setVisible(_ visible: Bool) {}
}

// MARK: - The library of this app

@MainActor
final class ICloudPhoneLinkLibrary: ICloudPhoneLinkSource {
    var onChange: (() -> Void)?

    private let coordinator: SyncCoordinator
    private let selection: SyncBackendSelectionStore
    private let vault: SecureSnippetStore
    private let authenticateOwner: (String) async throws -> Void
    private let canAuthenticateOwner: () -> Bool
    /// How the last round that ended left things. A round that runs right now does not
    /// unmake the one before it.
    private var hasSynced = false
    private var observer: UUID?

    /// - Parameter authenticateOwner: the platform's prompt, as New Recovery Code uses it.
    init(
        coordinator: SyncCoordinator,
        selection: SyncBackendSelectionStore,
        vault: SecureSnippetStore,
        authenticateOwner: @escaping (String) async throws -> Void,
        canAuthenticateOwner: @escaping () -> Bool = {
            LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: nil)
        }
    ) {
        self.coordinator = coordinator
        self.selection = selection
        self.vault = vault
        self.authenticateOwner = authenticateOwner
        self.canAuthenticateOwner = canAuthenticateOwner
        observer = coordinator.addStateObserver { [weak self] state in
            guard let self else { return }
            switch state {
            case .syncing: break
            case .idle(let lastSync): self.hasSynced = lastSync != nil
            default: self.hasSynced = false
            }
            self.onChange?()
        }
    }

    var isOffered: Bool {
        SyncBackendSelectionStore.iCloudSyncAvailable && selection.provider == .iCloud && SyncCoordinator.isEnabled
    }

    var isSyncing: Bool {
        guard isOffered, coordinator.engine != nil else { return false }
        switch coordinator.state {
        case .disabled, .halted: return false
        default: return true
        }
    }

    var displayReadiness: ICloudPhoneLinkReadiness {
        readiness(vault.libraryVaultDisplayAvailability)
    }

    func readiness() async -> ICloudPhoneLinkReadiness {
        // A vault this account's other devices share is this device's vault too. Joining it
        // is not making one.
        if isOffered, vault.document == nil { await vault.joinSharedVault() }
        let readiness = readiness(vault.libraryVaultAvailability)
        guard readiness != .blocked(.syncUnfinished) else { return readiness }
        return await confirmedLibrary() == nil ? .blocked(.syncUnfinished) : readiness
    }

    private func readiness(_ availability: SecureSnippetStore.LibraryVaultAvailability) -> ICloudPhoneLinkReadiness {
        guard isSyncing, hasSynced else { return .blocked(.syncUnfinished) }
        guard !vault.isUnreadable else { return .blocked(.vaultUnreadable) }
        return switch availability {
        case .none: .ready(hasSecureSnippets: false)
        case .ready: .ready(hasSecureSnippets: true)
        case .keyMissing: .blocked(.vaultKeyMissing)
        }
    }

    func confirmedLibrary() async -> ICloudPhoneLinkKeys? {
        guard isSyncing, hasSynced, let library = await coordinator.confirmedICloudLibrary(),
              isSyncing, hasSynced else { return nil }
        return ICloudPhoneLinkKeys(wireKey: library.wireKey, account: library.account)
    }

    func authorize(wrappingUnder secret: Data, reason: String) async throws -> ICloudLinkFile.Vault? {
        guard !vault.isUnreadable else { throw ICloudPhoneLinkOwnerFailure.blocked(.vaultUnreadable) }
        guard vault.document != nil else {
            do {
                try await authenticateOwner(reason)
            } catch {
                throw canAuthenticateOwner() ? ICloudPhoneLinkOwnerFailure.declined : .unavailable
            }
            return nil
        }
        let identity: GitSyncVault.Identity
        do {
            // Asks the owner and wraps the key in one step.
            identity = try await vault.libraryVaultIdentity(wrappingUnder: secret, reason: reason)
        } catch SecureSnippetStore.LibraryVaultFailure.authentication {
            throw canAuthenticateOwner() ? ICloudPhoneLinkOwnerFailure.declined : .unavailable
        } catch SecureSnippetStore.LibraryVaultFailure.keyUnavailable {
            throw ICloudPhoneLinkOwnerFailure.blocked(.vaultKeyMissing)
        } catch {
            throw ICloudPhoneLinkOwnerFailure.keys
        }
        guard let document = vault.document, document.kid == identity.kid,
              document.vaultSalt == identity.vaultSalt else { throw ICloudPhoneLinkOwnerFailure.keys }
        return ICloudLinkFile.Vault(
            kid: identity.kid, vaultSalt: identity.vaultSalt, kdf: identity.kdf,
            // `identity.wrapRecovery` is under the one-time code. The phone keeps the user's.
            keyWrap: identity.wrapRecovery, wrapRecovery: document.wrapRecovery)
    }
}
