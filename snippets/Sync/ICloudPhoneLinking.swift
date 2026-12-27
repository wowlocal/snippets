import Foundation

// App targets only (macOS and iOS). The interface both "Add an Android Phone" sheets are
// built on. `ICloudPhoneLink` implements it; `ICloudPhoneLinkFake` plays it for UI work.

/// Gives an Android phone that is signed in to the user's iCloud account the keys of this
/// library, through a sealed file in the account and a code the user types on the phone.
///
/// The sheet calls `open()` when it appears, `close()` when it goes away for whatever
/// reason, and `createCode()` for Create Code…, New Code… and Try Again. Everything else
/// follows from `state`.
@MainActor
protocol ICloudPhoneLinking: AnyObject {
    /// Whether Settings shows the row or button at all: iCloud is the provider, sync is
    /// on, and this system can sync with iCloud. Read it whenever the sync status is drawn.
    var isOffered: Bool { get }

    var state: ICloudPhoneLinkState { get }

    /// Called after every change of `state`, never for the countdown.
    var onStateChange: ((ICloudPhoneLinkState) -> Void)? { get set }

    /// Whole seconds until the code is withdrawn, 600 at most. Nil unless a code shows.
    var remainingSeconds: Int? { get }

    /// Called once a second while a code shows.
    var onCountdown: ((Int) -> Void)? { get set }

    /// The sheet is on screen. Starts at `.explain` and keeps its readiness current.
    func open()

    /// From `.explain(.ready)`, `.expired` or `.failed`; ignored in every other state. Asks
    /// the owner, then publishes. A cancelled owner check returns to `.explain`.
    func createCode()

    /// Cancel, Close, Done, or the sheet is gone. Withdraws a code that shows, stops one
    /// that is being made, and returns to `.explain`. Safe in every state, more than once.
    func close()

    /// The sheet is covered or back (iOS: the scene left the foreground). The phone is only
    /// looked for while visible; the ten minutes go on. `open()` makes it visible.
    func setVisible(_ visible: Bool)
}

enum ICloudPhoneLinkState: Equatable {
    /// What this does, with Create Code… enabled only when `.ready`.
    case explain(ICloudPhoneLinkReadiness)
    /// The system's owner prompt is up.
    case authenticating
    /// "Creating a code…" There is no code to show yet.
    case publishing
    /// The code is in iCloud and works until `remainingSeconds` is 0.
    case showing(ICloudPhoneLinkCode)
    /// The phone took the file.
    case linked
    /// Ten minutes passed and the phone did not take it.
    case expired
    case failed(ICloudPhoneLinkFailure)
}

enum ICloudPhoneLinkReadiness: Equatable {
    /// Without secure snippets the phone gets no vault, and the sheet says so
    /// (`ICloudPhoneLinkText.noSecureSnippets`).
    case ready(hasSecureSnippets: Bool)
    case blocked(ICloudPhoneLinkBlocker)
}

/// Why Create Code… is disabled.
enum ICloudPhoneLinkBlocker: Equatable, CaseIterable {
    /// Sync has not finished once since it started, stopped, or is moving to another key.
    case syncUnfinished
    /// Secure snippets are set up here, but their key is not on this device.
    case vaultKeyMissing
    /// This device cannot read its own secure snippets file.
    case vaultUnreadable
}

/// A code that works. Never log or store it, and copy it only as the Git recovery code is
/// copied: concealed on the Mac, local-only and expiring on iOS.
struct ICloudPhoneLinkCode: Equatable, CustomStringConvertible, CustomDebugStringConvertible,
    CustomReflectable {
    /// `XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXX`.
    let text: String

    /// What the QR code holds. Opens Snippets on the phone with the code filled in.
    var qrPayload: String { "snippets://icloud-link?code=\(text)" }

    var description: String { "ICloudPhoneLinkCode(hidden)" }
    var debugDescription: String { description }
    var customMirror: Mirror { Mirror(self, children: [:]) }
}

enum ICloudPhoneLinkFailure: Error, Equatable, CaseIterable {
    /// iCloud could not be reached.
    case offline
    /// This device is signed out of iCloud, or the account is not the library's.
    case account
    case storageFull
    /// iCloud refused, for a reason the user cannot act on.
    case refused
    /// The keys on this device could not be prepared.
    case keys
    /// This device has no passcode, password or biometrics to ask for.
    case ownerCheckUnavailable
    /// The code showed and was withdrawn: another device of the user made a newer one.
    case replaced
    /// The code showed and was withdrawn: sync was turned off, stopped, moved to another
    /// provider, or changed its key.
    case syncChanged
}

/// The words of both sheets, so the Mac, iPhone and iPad cannot drift apart.
enum ICloudPhoneLinkText {
    static let rowTitle = "Add an Android Phone…"
    static let title = "Add an Android Phone"
    static let intro = "Snippets on Android can use this iCloud library, secure snippets included."
    static let steps = [
        "On the phone, open Settings › Sync › iCloud and sign in with this Apple Account.",
        "Come back here and create a code.",
    ]
    static let dataProtection = "It doesn’t work with Advanced Data Protection."
    static let noSecureSnippets = "You have no secure snippets. If you add some later, link the phone again."
    static let create = "Create Code…"
    static let cancel = "Cancel"
    static let close = "Close"
    static let done = "Done"
    static let newCode = "New Code…"
    static let tryAgain = "Try Again"

    /// The system prompt completes "Snippets is trying to …" with this.
    static let ownerReason = "create a link code that opens your library on an Android phone"

    static let publishing = "Creating a code…"
    static let enterCode = "In Snippets on the phone, scan this QR code or enter the code."
    static let copyCode = "Copy Code"
    static let warning = "Anyone who has this code and can open your iCloud account can read your library, "
        + "secure snippets included. Don’t send it to anyone."
    static let waiting = "Waiting for the phone…"

    static let linkedTitle = "Phone Linked"
    static let linkedMessage = "The phone has your library’s keys. The code no longer works."
    static let linkedFooter = "To stop a phone, choose Unlink This Device on it. If you lost it, change your "
        + "Apple Account password."
    static let expiredTitle = "Code Expired"
    static let expiredMessage = "The phone didn’t use the code in time. Nothing was shared."

    /// "Expires in 9:41"
    static func expires(in seconds: Int) -> String {
        let seconds = max(0, seconds)
        return "Expires in \(seconds / 60):" + (seconds % 60 < 10 ? "0" : "") + "\(seconds % 60)"
    }

    static func message(for blocker: ICloudPhoneLinkBlocker) -> String {
        switch blocker {
        case .syncUnfinished:
            "Let iCloud sync finish on this device first."
        case .vaultKeyMissing:
            "The key for your secure snippets hasn’t reached this device yet. Check that iCloud Keychain "
                + "is on, or use a device that can open them."
        case .vaultUnreadable:
            "This device can’t read its secure snippets. Update Snippets, or use a device that can open them."
        }
    }

    static func title(for failure: ICloudPhoneLinkFailure) -> String {
        switch failure {
        case .replaced, .syncChanged: "This Code No Longer Works"
        case .offline, .account, .storageFull, .refused, .keys, .ownerCheckUnavailable: "Couldn’t Create a Code"
        }
    }

    static func message(for failure: ICloudPhoneLinkFailure) -> String {
        let reason = switch failure {
        case .offline: "iCloud can’t be reached. Check your connection."
        case .account: "This device isn’t signed in to the iCloud account your library syncs with."
        case .storageFull: "Your iCloud storage is full."
        case .refused: "iCloud didn’t accept the code. Try again in a moment."
        case .keys: "Snippets couldn’t prepare your library’s keys on this device."
        case .ownerCheckUnavailable: "Set a passcode or password on this device first."
        case .replaced: "Another of your devices created a newer code."
        case .syncChanged: "iCloud sync stopped or changed on this device."
        }
        return reason + " Nothing was shared."
    }
}
