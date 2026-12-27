#if DEBUG
import Foundation

// App targets only, Debug builds only. Never touches CloudKit, the Keychain or the library.

/// Plays `ICloudPhoneLinking` from a script, for building and testing the sheets.
///
/// In a running app, launch with `-fake-android-link <scenario>`, for example
/// `-fake-android-link success`; `androidPhoneLink` of the app is then this fake. In a test,
/// make one directly and drive it by hand:
///
///     let link = ICloudPhoneLinkFake(.manual)
///     link.set(.showing(ICloudPhoneLinkFake.code))
///     link.setRemaining(59)
@MainActor
final class ICloudPhoneLinkFake: ICloudPhoneLinking {
    static let launchArgument = "-fake-android-link"

    /// The code of the test vectors. It opens nothing.
    static let code = ICloudPhoneLinkCode(text: "M2GT-58X4-MPKA-FA59-NANT-SBDE-NWJ")

    enum Scenario: String, CaseIterable {
        /// Nothing moves by itself: `set(_:)` and `setRemaining(_:)` do it all.
        case manual
        /// The phone takes the code after eight seconds.
        case success
        /// As `success`, on a device without secure snippets.
        case successWithoutVault = "no-vault"
        /// The code shows and nobody comes. Expires after ten real minutes.
        case waiting
        /// The countdown starts at 0:15.
        case expiring
        /// The first owner check is cancelled, the next one passes.
        case cancelled
        /// Creating fails once, then works.
        case offline
        case storageFull = "storage-full"
        /// The code shows for five seconds, then another device replaces it.
        case replaced
        /// The code shows for five seconds, then sync changes.
        case syncChanged = "sync-changed"
        case syncUnfinished = "sync-unfinished"
        case vaultKeyMissing = "vault-key-missing"
        case vaultUnreadable = "vault-unreadable"
        /// The row or button is absent.
        case notOffered = "not-offered"
    }

    /// The fake the launch arguments ask for, or nil. An unknown name plays `success`.
    static func fromLaunchArguments(_ arguments: [String] = CommandLine.arguments) -> ICloudPhoneLinkFake? {
        guard let index = arguments.firstIndex(of: launchArgument) else { return nil }
        let name = arguments.indices.contains(index + 1) ? arguments[index + 1] : ""
        return ICloudPhoneLinkFake(Scenario(rawValue: name) ?? .success)
    }

    var isOffered: Bool
    private(set) var state: ICloudPhoneLinkState
    var onStateChange: ((ICloudPhoneLinkState) -> Void)?
    private(set) var remainingSeconds: Int?
    var onCountdown: ((Int) -> Void)?

    /// What the sheet called, in order, for tests: `open`, `createCode`, `close`,
    /// `visible`, `hidden`.
    private(set) var calls: [String] = []

    private let scenario: Scenario
    private let step: Duration
    private var attempts = 0
    private var script: Task<Void, Never>?

    /// - Parameter step: how long the owner check and creating a code take, each.
    init(_ scenario: Scenario = .success, step: Duration = .milliseconds(900)) {
        self.scenario = scenario
        self.step = step
        isOffered = scenario != .notOffered
        state = .explain(Self.readiness(of: scenario))
    }

    deinit { script?.cancel() }

    // MARK: - By hand

    func set(_ state: ICloudPhoneLinkState) {
        if case .showing = state {
            if remainingSeconds == nil { remainingSeconds = 600 }
        } else {
            remainingSeconds = nil
        }
        guard state != self.state else { return }
        self.state = state
        onStateChange?(state)
    }

    func setRemaining(_ seconds: Int) {
        remainingSeconds = seconds
        onCountdown?(seconds)
    }

    // MARK: - ICloudPhoneLinking

    func open() {
        calls.append("open")
        attempts = 0
        set(.explain(Self.readiness(of: scenario)))
    }

    func createCode() {
        calls.append("createCode")
        switch state {
        case .explain(.ready), .expired, .failed: break
        default: return
        }
        attempts += 1
        guard scenario != .manual else { return set(.authenticating) }
        script?.cancel()
        script = Task { [weak self] in await self?.play() }
    }

    func close() {
        calls.append("close")
        script?.cancel()
        script = nil
        set(.explain(Self.readiness(of: scenario)))
    }

    func setVisible(_ visible: Bool) { calls.append(visible ? "visible" : "hidden") }

    // MARK: - The script

    private static func readiness(of scenario: Scenario) -> ICloudPhoneLinkReadiness {
        switch scenario {
        case .syncUnfinished: .blocked(.syncUnfinished)
        case .vaultKeyMissing: .blocked(.vaultKeyMissing)
        case .vaultUnreadable: .blocked(.vaultUnreadable)
        case .successWithoutVault: .ready(hasSecureSnippets: false)
        default: .ready(hasSecureSnippets: true)
        }
    }

    private func play() async {
        set(.authenticating)
        guard await pause(step) else { return }
        if scenario == .cancelled, attempts == 1 {
            return set(.explain(Self.readiness(of: scenario)))
        }
        set(.publishing)
        guard await pause(step) else { return }
        if attempts == 1 {
            if scenario == .offline { return set(.failed(.offline)) }
            if scenario == .storageFull { return set(.failed(.storageFull)) }
        }

        let clock = ContinuousClock()
        let end = clock.now.advanced(by: .seconds(scenario == .expiring ? 15 : 600))
        remainingSeconds = scenario == .expiring ? 15 : 600
        set(.showing(Self.code))
        var shown = 0
        while true {
            guard await pause(.seconds(1)) else { return }
            shown += 1
            let left = Int(clock.now.duration(to: end).components.seconds)
            guard left > 0 else { return set(.expired) }
            setRemaining(left)
            switch scenario {
            case .replaced where shown == 5: return set(.failed(.replaced))
            case .syncChanged where shown == 5: return set(.failed(.syncChanged))
            case .success, .successWithoutVault, .cancelled, .offline, .storageFull:
                if shown == 8 { return set(.linked) }
            default: break
            }
        }
    }

    private func pause(_ duration: Duration) async -> Bool {
        try? await Task.sleep(for: duration)
        return !Task.isCancelled
    }
}
#endif
