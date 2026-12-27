import Foundation

// App targets only (macOS and iOS).

/// Placeholder until the state machine lands: never offered, does nothing.
@MainActor
final class ICloudPhoneLink: ICloudPhoneLinking {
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
