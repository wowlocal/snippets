import Foundation
@testable import SnippetsCore

// Values on the pipe. Whole files travel as the hex of their bytes and envelopes as the
// hex of their canonical bytes, so neither side's JSON reader can normalise anything.

struct ToolFailure: Error {
    let message: String
}

typealias Object = [String: Any]

extension Data {
    var hex: String {
        var out = [UInt8]()
        out.reserveCapacity(count * 2)
        let digits = Array("0123456789abcdef".utf8)
        for byte in self {
            out.append(digits[Int(byte >> 4)])
            out.append(digits[Int(byte & 15)])
        }
        return String(decoding: out, as: UTF8.self)
    }

    init?(hex: String) {
        let digits = Array(hex.utf8)
        guard digits.count % 2 == 0 else { return nil }
        var bytes = [UInt8]()
        bytes.reserveCapacity(digits.count / 2)
        for index in stride(from: 0, to: digits.count, by: 2) {
            guard let high = UInt8(String(decoding: digits[index...index], as: UTF8.self), radix: 16),
                  let low = UInt8(String(decoding: digits[(index + 1)...(index + 1)], as: UTF8.self), radix: 16)
            else { return nil }
            bytes.append(high << 4 | low)
        }
        self.init(bytes)
    }
}

extension Dictionary where Key == String, Value == Any {
    func string(_ key: String) throws -> String {
        guard let value = self[key] as? String else { throw ToolFailure(message: "missing \(key)") }
        return value
    }

    func optionalString(_ key: String) -> String? { self[key] as? String }

    func bytes(_ key: String) throws -> Data {
        guard let data = Data(hex: try string(key)) else { throw ToolFailure(message: "\(key) is not hex") }
        return data
    }

    func optionalBytes(_ key: String) throws -> Data? {
        optionalString(key) == nil ? nil : try bytes(key)
    }

    func text(_ key: String) throws -> String { String(decoding: try bytes(key), as: UTF8.self) }

    func id(_ key: String) throws -> UUID {
        guard let id = UUID(uuidString: try string(key)) else { throw ToolFailure(message: "\(key) is not a UUID") }
        return id
    }

    func objects(_ key: String) throws -> [Object] {
        guard let values = self[key] as? [Object] else { throw ToolFailure(message: "missing \(key)") }
        return values
    }

    func envelopes(_ key: String) throws -> [SyncEnvelope] {
        guard let values = self[key] as? [String] else { throw ToolFailure(message: "missing \(key)") }
        return try values.map(parseEnvelope)
    }

    /// A map of envelopes as `SyncBase`, which is what Swift passes metadata and base as.
    func base(_ key: String) throws -> SyncBase {
        var base = SyncBase()
        for envelope in try envelopes(key) { base.record(envelope) }
        return base
    }

    func snippets(_ key: String) throws -> [Snippet] { try SnippetLibraryCodec.decode(try bytes(key)) }

    func vault(_ key: String) throws -> VaultDocument? { try optionalBytes(key).map(VaultFile.decode) }
}

func parseEnvelope(_ hex: String) throws -> SyncEnvelope {
    guard let data = Data(hex: hex) else { throw ToolFailure(message: "envelope is not hex") }
    return try SyncEnvelope.parse(data)
}

func hexes(_ envelopes: some Sequence<SyncEnvelope>) throws -> [String] {
    try envelopes.sorted { $0.id.uuidString < $1.id.uuidString }.map { try $0.canonicalData().hex }
}

func ids(_ values: some Sequence<UUID>) -> [String] { values.map { $0.uuidString.lowercased() } }

/// `Type.case`, and the halt reason of an engine failure. Never a payload.
func errorName(_ error: Error) -> String {
    if let failure = error as? SyncEngineFailure { return "SyncEngineFailure.\(failure.reason.rawValue)" }
    if let failure = error as? ToolFailure { return "tool: \(failure.message)" }
    let type = String(reflecting: type(of: error)).replacingOccurrences(of: "SnippetsCore.", with: "")
    var name = String(describing: error)
    // `SyncLibraryProjection.Failure` describes itself in a sentence.
    if let failure = error as? SyncLibraryProjection.Failure {
        switch failure {
        case .invalidSecureBody: name = "invalidSecureBody"
        case .incompatibleSecureConflictVault: name = "incompatibleSecureConflictVault"
        case .invalidSecureConflictCarrier: name = "invalidSecureConflictCarrier"
        }
    }
    if let parenthesis = name.firstIndex(of: "(") { name = String(name[..<parenthesis]) }
    return "\(type).\(name)"
}
