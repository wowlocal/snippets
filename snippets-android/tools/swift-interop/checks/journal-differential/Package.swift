// swift-tools-version: 6.2
import PackageDescription

// Differential check for the Kotlin sync journal (`com.khm.snippets.core.sync.journal`).
//
// Reads generated operation scripts and prints what the shipping Swift `SyncJournal`
// does with them. Links the Swift core like `merge-differential`: through the
// repository's `CorePackage` overlay, nothing copied. `@testable import` needs
// `-enable-testing`, which run.sh passes to a release build (a debug build hashes
// envelopes too slowly for this many steps).
let package = Package(
    name: "journal-differential",
    platforms: [.macOS(.v14)],
    dependencies: [
        .package(path: "../../../../../CorePackage"),
    ],
    targets: [
        .executableTarget(
            name: "journal-differential",
            dependencies: [.product(name: "SnippetsCore", package: "CorePackage")],
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
    ]
)
