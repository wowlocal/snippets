import Foundation
import Testing

@testable import SnippetsCore

/// `SyncTransport` has async defaults. A type that implements such a requirement without
/// `async` satisfies the protocol, but a call on the type itself from async code reaches
/// the default instead, and the compiler says nothing. CloudKit's inbox was therefore
/// never told what Core had stored.
@Suite struct SyncTransportWitnessTests {
    @Test func everyTransportImplementsAsyncRequirementsAsAsync() throws {
        let repository = try #require(Self.repository)
        let protocolSource = try String(
            contentsOf: repository.appendingPathComponent("snippets/Core/SyncTransport.swift"),
            encoding: .utf8)
        let requirements = Self.functions(in: Self.body(
            after: "protocol SyncTransport: Sendable {", in: protocolSource))
            .filter(\.isAsync).map(\.name)
        #expect(requirements.contains("acknowledgeFetched"))
        #expect(requirements.contains("shutdown"))

        var transports = 0
        for folder in ["snippets", "snippets-ios", "snippets-ios-tests",
                       "snippets-cross-platform-tests", "Tests"] {
            let files = try #require(FileManager.default.enumerator(
                at: repository.appendingPathComponent(folder), includingPropertiesForKeys: nil))
            for case let file as URL in files where file.pathExtension == "swift" {
                let source = try String(contentsOf: file, encoding: .utf8)
                for match in source.matches(
                    of: #/(?:class|struct|actor|extension) (\w+)\s*:[^{]*\bSyncTransport\b[^{]*\{/#) {
                    transports += 1
                    let body = Self.body(after: String(match.output.0), in: source)
                    for function in Self.functions(in: body)
                    where requirements.contains(function.name) && !function.isAsync {
                        Issue.record("\(match.output.1).\(function.name) must be async")
                    }
                }
            }
        }
        #expect(transports > 20)
    }

    @Test func aSynchronousImplementationIsRecognised() {
        let functions = Self.functions(in: """
            func acknowledgeFetched(through cursor: SyncCursor?) throws { work() }
            func shutdown() async {}
            """)
        #expect(functions.map(\.name) == ["acknowledgeFetched", "shutdown"])
        #expect(functions.map(\.isAsync) == [false, true])
    }

    private static func functions(in source: String) -> [(name: String, isAsync: Bool)] {
        source.matches(of: #/func (\w+)\s*\([^()]*\)([^{}\n]*)/#).map {
            (String($0.output.1), $0.output.2.contains("async"))
        }
    }

    /// Up to the brace that closes the one at the end of `opening`.
    private static func body(after opening: String, in source: String) -> String {
        guard let start = source.range(of: opening)?.upperBound else { return "" }
        var depth = 1
        var end = start
        while end < source.endIndex, depth > 0 {
            if source[end] == "{" { depth += 1 }
            if source[end] == "}" { depth -= 1 }
            end = source.index(after: end)
        }
        return String(source[start..<end])
    }

    private static var repository: URL? {
        var directory = URL(fileURLWithPath: #filePath)
            .resolvingSymlinksInPath().deletingLastPathComponent()
        while directory.path != "/" {
            if FileManager.default.fileExists(
                atPath: directory.appendingPathComponent("Snippets.xcodeproj").path) {
                return directory
            }
            directory.deleteLastPathComponent()
        }
        return nil
    }
}
