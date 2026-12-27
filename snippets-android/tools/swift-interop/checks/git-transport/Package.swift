// swift-tools-version: 6.2
import PackageDescription

// The shipping Swift Git transport as a program the Kotlin tests talk to
// (`GitSwiftInteropTest`, `GitCodecDifferentialTest`), one JSON object per line.
//
// Links the Swift core through the repository's `CorePackage` overlay (symlinks over
// `snippets/Core`, nothing copied). `@testable import` needs `-enable-testing`: debug
// builds only.
let package = Package(
    name: "git-transport",
    platforms: [.macOS(.v14)],
    dependencies: [
        .package(path: "../../../../../CorePackage"),
    ],
    targets: [
        .executableTarget(
            name: "git-transport",
            dependencies: [.product(name: "SnippetsCore", package: "CorePackage")],
            swiftSettings: [.swiftLanguageMode(.v5)]
        ),
    ]
)
