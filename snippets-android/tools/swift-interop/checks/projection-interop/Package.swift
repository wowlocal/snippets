// swift-tools-version: 6.2
import PackageDescription

// The shipping Swift side of secure-snippet sync, driven by the Kotlin tests
// (`ProjectionInteropTest`; see run.sh).
//
// `SnippetsCore` is a symlink overlay, as in the vector tool two folders up: the whole
// shared core plus the app-layer files that move synced records in and out of the two
// library files, unmodified: `SnippetLibraryBridge`, `SnippetStore`, `SecureSnippetStore`
// and the vault session. Only `Shims/` is written here. The app builds these files with
// `SWIFT_DEFAULT_ACTOR_ISOLATION = MainActor`, and so does this target.
//
// `@testable import` needs `-enable-testing`: debug builds only.
let package = Package(
    name: "projection-interop",
    platforms: [.macOS(.v14)],
    targets: [
        .target(
            name: "SnippetsCore",
            swiftSettings: [.swiftLanguageMode(.v5), .defaultIsolation(MainActor.self)]
        ),
        .executableTarget(
            name: "projection-interop",
            dependencies: ["SnippetsCore"],
            swiftSettings: [.swiftLanguageMode(.v5), .defaultIsolation(MainActor.self)]
        ),
    ]
)
