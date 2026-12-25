import Foundation

// Compile-only stand-ins for the app-layer types the overlaid files name: in default
// arguments of `SecureSnippetStore`, which the tool always passes explicitly, and in the
// Keychain-backed half of `SyncKeyStore`, which it never calls. No user default and no
// Keychain item is read.

@MainActor
final class SyncBackendSelectionStore {
    enum Provider: String {
        case iCloud = "interop.unused.icloud"
        case git = "interop.unused.git"
    }

    struct CloudCoordinates: Equatable {
        var serverURL: URL
        var apiBaseURL: URL? = nil
        var spaceID: UUID
        var serverInstanceID: UUID? = nil
        var protocolMajor: Int? = nil
    }

    var cloudCoordinates: CloudCoordinates? { nil }

    nonisolated static let providerDefaultsKey = "interop.unused.provider"
}

@MainActor
enum SyncCoordinator {
    static var isEnabled: Bool { true }
}

nonisolated enum SnippetsCloudKeychainScope {
    enum Store: String, CaseIterable {
        case credentials = "interop.unused.sync-http"
        case bootstrap = "interop.unused.cloud-bootstrap"
        case libraryKey = "interop.unused.cloud-library-key"
    }

    static func service(for store: Store, bundleIdentifier: String? = nil) -> String {
        "\(store.rawValue).interop-unused"
    }
}
