import CryptoKit
import Foundation
@testable import SnippetsCore

/// Vectors for Snippets Cloud: what one device writes and another one or the server reads.
/// All of it is `snippets/Core/LibraryKeyBootstrap.swift` and `SnippetsCloudAccountKey.swift`,
/// unmodified. Keys, codes and ids are fictional.
enum CloudVectors {
    private typealias Bootstrap = LibraryKeyBootstrap

    static let server = URL(string: "https://sync.example")!
    static let space = UUID(uuidString: "01234567-89AB-CDEF-0123-456789ABCDEF")!
    static let pairing = UUID(uuidString: "30000000-0000-4000-8000-00000000000A")!
    static let instance = UUID(uuidString: "10000000-0000-4000-8000-000000000001")!
    static let material = Data.counting(from: 0, 64)
    static let now: Int64 = 1_800_000_000

    static func privateKey(_ first: UInt8) throws -> P256.KeyAgreement.PrivateKey {
        try .init(rawRepresentation: Data.counting(from: first, 32))
    }

    private static func draft(_ first: UInt8, nonce: UInt8) throws -> Bootstrap.PairingDraft {
        let key = try privateKey(first)
        let json = J.obj([
            ("recipientPublicKey", .str(key.publicKey.x963Representation.base64EncodedString())),
            ("nonce", .str(Data.counting(from: nonce, 32).base64EncodedString())),
            ("privateKey", .str(key.rawRepresentation.base64EncodedString())),
        ])
        return try .init(jsonData: json.serialized())
    }

    private static func invitation(
        _ draft: Bootstrap.PairingDraft, expiresAt: Int64 = now + 300, now: Int64 = now,
        server: URL = server
    ) throws -> Bootstrap.PairingInvitation {
        try .init(
            serverURL: server, spaceID: space, pairingID: pairing, nonce: draft.nonce,
            recipientPublicKey: draft.recipientPublicKey, expiresAtEpochSeconds: expiresAt, nowEpochSeconds: now)
    }

    private static func request(
        _ draft: Bootstrap.PairingDraft, expiresAt: Int64 = now + 600, now: Int64 = now
    ) throws -> Bootstrap.DeviceSignInRequest {
        try .init(
            serverURL: server, requestID: pairing, nonce: draft.nonce,
            recipientPublicKey: draft.recipientPublicKey, expiresAtEpochSeconds: expiresAt, nowEpochSeconds: now)
    }

    /// `seal(_:for:)` with a given sender key and nonce, from the same public pieces. The real
    /// `open` is asked whether it is what `seal` would have written.
    private static func pairingEnvelope(
        _ bundle: Bootstrap.PortableKeyBundle, _ draft: Bootstrap.PairingDraft,
        sender: P256.KeyAgreement.PrivateKey, nonce: Data
    ) throws -> (envelope: Data, aad: Data) {
        let value = try invitation(draft)
        let aad = Data([
            "snippets-pairing-v2", server.absoluteString, lower(space), lower(pairing),
            SnippetCrypto.base64URL(draft.nonce), SnippetCrypto.base64URL(draft.recipientPublicKey),
        ].joined(separator: "\0").utf8)
        let shared = try sender.sharedSecretFromKeyAgreement(
            with: .init(x963Representation: value.recipientPublicKey))
        let key = shared.hkdfDerivedSymmetricKey(
            using: SHA256.self, salt: value.nonce, sharedInfo: aad, outputByteCount: 32)
        let box = try AES.GCM.seal(
            try bundle.jsonData, using: key, nonce: .init(data: nonce), authenticating: aad)
        struct Envelope: Encodable { let nonce, sealed, senderPublicKey: String; let schemaVersion = 1 }
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        let envelope = try encoder.encode(Envelope(
            nonce: SnippetCrypto.base64URL(nonce), sealed: SnippetCrypto.base64URL(box.ciphertext + box.tag),
            senderPublicKey: SnippetCrypto.base64URL(sender.publicKey.x963Representation)))
        // `open` reads the clock; the time of expiry is not part of what is authenticated.
        let clock = Int64(Date().timeIntervalSince1970)
        let current = try Bootstrap.PendingPairing(
            draft: draft, invitation: invitation(draft, expiresAt: clock + 300, now: clock))
        try require(Bootstrap.open(envelope, pending: current) == bundle, "C01: Swift opens the assembled pairing envelope")
        return (envelope, aad)
    }

    private static func parsed(_ body: () throws -> String) -> [(String, J)] {
        outcome { .str(try body()) }
    }

    static func c1() throws -> [VectorFile] {
        var cases: [J] = []
        let bundle = try Bootstrap.PortableKeyBundle(material: material)
        let first = try draft(0x11, nonce: 0x80)

        // Account keys.
        let typed = [
            "7KQF9M2XR4TDH8WBZN3CP6YE1AQ7", " 7kqf 9m2x-r4td-h8wb-zn3c-p6ye-1aq7 ",
            "7KQF-9M2X-R4TD-H8WB-ZN3C-P6YE-IAQ7", "7KQF-9M2X-R4TD-H8WB-ZN3C-P6YE-LAQ7",
            "7kqf\t9m2x\nr4td\rh8wb\u{0B}zn3c\u{0C}p6ye-1aq7", "OOOO-OOOO-OOOO-OOOO-OOOO-OOOO-OOHF",
            "ZZZZ-ZZZZ-ZZZZ-ZZZZ-ZZZZ-ZZZZ-ZZ8R", "0123-4567-89AB-CDEF-GHJK-MNPQ-RS45",
            "7KQF9M2XR4TDH8WBZN3CP6YE1AQ8", "7KQF9M2XR4TDH8WBZN3CP6YE1AQU", "7KQF9M2XR4TDH8WBZN3CP6YE1AQ",
            "7KQF9M2XR4TDH8WBZN3CP6YE1AQ70", "", "7KQF_9M2X_R4TD_H8WB_ZN3C_P6YE_1AQ7",
            "7KQF—9M2X—R4TD—H8WB—ZN3C—P6YE—1AQ7", "７KQF9M2XR4TDH8WBZN3CP6YE1AQ7",
            "7KQF9M2XR4TDH8WBZN3CP6YE1AQ7\u{A0}", "7KQF9M2XR4TDH8WBZN3CP6YE1AQ7" + String(repeating: " ", count: 36),
            "7KQF9M2XR4TDH8WBZN3CP6YE1AQ7" + String(repeating: " ", count: 37),
        ]
        for (index, input) in typed.enumerated() {
            let key = SnippetsCloudAccountKey(normalizing: input)
            cases.append(vcase("account-key-\(index)", [
                ("kind", .str("account-key")), ("input", .text(input)),
                ("canonical", .opt(key?.canonical)), ("display", .opt(key?.displayForm)),
                ("isCanonicalForm", .bool(SnippetsCloudAccountKey(canonical: input) != nil)),
            ]))
        }
        cases.append(vcase("account-id", [
            ("kind", .str("account-id")), ("accountID", .str(lower(Fixture.uuidB))),
            ("display", .str(SnippetsCloudAccountIdentifier.displayForm(Fixture.uuidB))),
        ]))

        // Payloads.
        let value = try invitation(first)
        let signIn = try request(first)
        let pollToken = "sn_d_" + SnippetCrypto.base64URL(Data.filled(0xfb, 32))
        cases.append(vcase("payloads", [
            ("kind", .str("payloads")), ("now", .int(now)), ("server", .str(server.absoluteString)),
            ("spaceID", .str(lower(space))), ("pairingID", .str(lower(pairing))),
            ("privateKeyHex", .hex(first.privateKey)), ("publicKeyHex", .hex(first.recipientPublicKey)),
            ("nonceHex", .hex(first.nonce)), ("confirmationCode", .str(value.confirmationCode)),
            ("recipientKeyHashHex", .hex(Bootstrap.recipientKeyHash(first.recipientPublicKey))),
            ("pairingPayload", .str(try value.qrPayload())), ("deviceSignInPayload", .str(try signIn.qrPayload())),
            ("pollToken", .str(pollToken)),
            ("pendingPairing", utf8Text(try Bootstrap.PendingPairing(draft: first, invitation: value).jsonData)),
            ("pendingDeviceSignIn", utf8Text(
                try Bootstrap.PendingDeviceSignIn(draft: first, request: signIn, pollToken: pollToken).jsonData)),
            ("pendingApproval", utf8Text(try Bootstrap.PendingDeviceApproval(request: signIn, pairing: nil).jsonData)),
            ("pendingApprovalWithPairing", utf8Text(
                try Bootstrap.PendingDeviceApproval(request: signIn, pairing: value).jsonData)),
        ]))

        let goodPairing = try value.qrPayload()
        let goodRequest = try signIn.qrPayload()
        func edit(_ payload: String, _ from: String, _ to: String) throws -> String {
            try require(payload.contains(from), "C01: an edit applies")
            return payload.replacingOccurrences(of: from, with: to)
        }
        let nonceText = SnippetCrypto.base64URL(first.nonce)
        let keyText = SnippetCrypto.base64URL(first.recipientPublicKey)
        let offCurve = SnippetCrypto.base64URL(Data([4]) + Data.filled(1, 64))
        let edits: [(String, String, String)] = [
            ("extra-key", "{", "{\"extra\":1,"), ("http", "https://", "http://"),
            ("trailing-slash", "sync.example", "sync.example/"), ("query", "sync.example", "sync.example?x=1"),
            ("user", "https://", "https://a@"), ("fragment", "sync.example", "sync.example#a"),
            ("port", "sync.example", "sync.example:8443"), ("upper-host", "sync.example", "SYNC.example"),
            ("nonce-short", nonceText, SnippetCrypto.base64URL(first.nonce.prefix(31))),
            ("nonce-padded", nonceText, nonceText + "="), ("key-off-curve", keyText, offCurve),
            ("key-short", keyText, String(keyText.dropLast(4))), ("escaped-slash", "https://", "https:\\/\\/"),
            ("spaces", ",", ", "), ("expiry-text", "\"expiresAt\":", "\"expiresAt\":\"1\",\"x\":"),
            ("not-json", "{", "["),
        ]
        for (name, from, to) in edits {
            for (kind, payload) in [("pairing", goodPairing), ("device", goodRequest)] {
                let changed = try edit(payload, from, to)
                let result = kind == "pairing"
                    ? parsed { try Bootstrap.PairingInvitation(qrPayload: changed, nowEpochSeconds: now).qrPayload() }
                    : parsed { try Bootstrap.DeviceSignInRequest(qrPayload: changed, nowEpochSeconds: now).qrPayload() }
                cases.append(vcase("parse-\(kind)-\(name)", [
                    ("kind", .str("parse-\(kind)")), ("payload", .str(changed)), ("now", .int(now)),
                ] + result))
            }
        }
        for (name, from, to) in [
            ("schema", "\"schemaVersion\":2", "\"schemaVersion\":1"), ("kind", "snippets-pairing", "snippets-recovery"),
            ("upper-space", lower(space), space.uuidString), ("bad-space", lower(space), "01234567"),
        ] {
            let changed = try edit(goodPairing, from, to)
            cases.append(vcase("parse-pairing-\(name)", [
                ("kind", .str("parse-pairing")), ("payload", .str(changed)), ("now", .int(now)),
            ] + parsed { try Bootstrap.PairingInvitation(qrPayload: changed, nowEpochSeconds: now).qrPayload() }))
        }
        for (name, from, to) in [
            ("schema", "\"schemaVersion\":1", "\"schemaVersion\":2"), ("kind", "snippets-device-sign-in", "snippets-pairing"),
            ("upper-id", lower(pairing), pairing.uuidString),
        ] {
            let changed = try edit(goodRequest, from, to)
            cases.append(vcase("parse-device-\(name)", [
                ("kind", .str("parse-device")), ("payload", .str(changed)), ("now", .int(now)),
            ] + parsed { try Bootstrap.DeviceSignInRequest(qrPayload: changed, nowEpochSeconds: now).qrPayload() }))
        }
        for offset: Int64 in [-331, -330, -329, 0, 329, 330, 331] {
            let at = now + offset
            cases.append(vcase("expiry-\(offset)", [
                ("kind", .str("parse-pairing")), ("payload", .str(goodPairing)), ("now", .int(at)),
            ] + parsed { try Bootstrap.PairingInvitation(qrPayload: goodPairing, nowEpochSeconds: at).qrPayload() }))
        }
        for seconds: Int64 in [-100, 30, 65, 66, 300, 600, 605, 606, 900] {
            cases.append(vcase("pairing-seconds-\(seconds)", [
                ("kind", .str("pairing-seconds")), ("left", .int(seconds)),
                ("seconds", .n(Bootstrap.deviceSignInPairingSeconds(
                    requestExpiresAtEpochSeconds: now + seconds, nowEpochSeconds: now))),
            ]))
        }
        for (index, token) in [
            pollToken, String(pollToken.dropLast()), "sn_x_" + pollToken.dropFirst(5),
            "sn_d_" + String(repeating: "A", count: 43), "sn_d_" + String(repeating: "A", count: 42) + "B",
            "sn_d_" + String(repeating: "+", count: 43),
        ].enumerated() {
            cases.append(vcase("poll-token-\(index)", [
                ("kind", .str("poll-token")), ("token", .str(token)), ("isValid", .bool(Bootstrap.isDevicePollToken(token))),
            ]))
        }

        // Pairing envelopes.
        let sender = try privateKey(0x41)
        let (envelope, aad) = try pairingEnvelope(bundle, first, sender: sender, nonce: Data.counting(from: 0xc0, 12))
        cases.append(vcase("pairing-envelope", [
            ("kind", .str("pairing-envelope")), ("pairingPayload", .str(goodPairing)), ("now", .int(now)),
            ("privateKeyHex", .hex(first.privateKey)), ("senderPrivateKeyHex", .hex(sender.rawRepresentation)),
            ("senderPublicKeyHex", .hex(sender.publicKey.x963Representation)),
            ("sealNonceHex", .hex(Data.counting(from: 0xc0, 12))), ("aadHex", .hex(aad)),
            ("materialHex", .hex(material)), ("envelope", utf8Text(envelope)),
        ]))

        // Recovery kits.
        let secret = Data.counting(from: 160, 32)
        let kit = try Bootstrap.RecoveryKit(serverURL: server, spaceID: space, keyEpoch: 7, secret: secret)
        let recoveryAAD = Data(["snippets-recovery-v1", server.absoluteString, lower(space), "7"].joined(separator: "\0").utf8)
        let recoveryKey = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: secret), salt: Data("snippets-recovery-salt-v1".utf8),
            info: recoveryAAD, outputByteCount: 32)
        let recoveryNonce = Data.counting(from: 0xe0, 12)
        let recovery = try AES.GCM.seal(
            try bundle.jsonData, using: recoveryKey, nonce: .init(data: recoveryNonce), authenticating: recoveryAAD).combined!
        try require(Bootstrap.openRecoveryEnvelope(recovery, kit: kit) == bundle, "C01: Swift opens the recovery envelope")
        cases.append(vcase("recovery-kit", [
            ("kind", .str("recovery-kit")), ("server", .str(server.absoluteString)), ("spaceID", .str(lower(space))),
            ("keyEpoch", .n(7)), ("secretHex", .hex(secret)), ("payload", .str(try kit.qrPayload())),
            ("code", .str(kit.longCode)), ("sealNonceHex", .hex(recoveryNonce)), ("aadHex", .hex(recoveryAAD)),
            ("materialHex", .hex(material)), ("envelopeHex", .hex(recovery)),
        ]))
        let code = kit.longCode
        for (name, input) in [
            ("lower", code.lowercased()), ("plain", code.replacingOccurrences(of: "-", with: "")),
            ("white-space", " " + code.replacingOccurrences(of: "-", with: " \n") + "\u{A0}"),
            ("short", String(code.dropLast())), ("zero", "0" + code.dropFirst()),
            // The last symbol carries four spare bits.
            ("spare-bits", String(code.dropLast()) + "T"), ("empty", ""),
        ] {
            cases.append(vcase("recovery-code-\(name)", [
                ("kind", .str("recovery-code")), ("input", .text(input)),
            ] + outcome { .hex(try Bootstrap.RecoveryKit(
                longCode: input, serverURL: server, spaceID: space, keyEpoch: 1).secret) }))
        }

        // Library actions.
        cases.append(vcase("action-authority", [
            ("kind", .str("action-authority")), ("server", .str(server.absoluteString)),
            ("serverInstanceID", .str(lower(instance))), ("spaceID", .str(lower(space))), ("materialHex", .hex(material)),
            ("publicKeyHex", .hex(try LibraryActionAuthorization.publicKey(
                material: material, serverURL: server, serverInstanceID: instance, spaceID: space))),
            ("recoveryHashFirstHex", .hex(LibraryActionAuthorization.recoveryHash(
                keyEpoch: 7, expectedVersion: nil, ciphertext: recovery))),
            ("recoveryHashReplaceHex", .hex(LibraryActionAuthorization.recoveryHash(
                keyEpoch: 7, expectedVersion: 3, ciphertext: recovery))),
            ("pairingHashHex", .hex(LibraryActionAuthorization.pairingHash(
                pairingID: pairing, recipientKeyHash: Bootstrap.recipientKeyHash(first.recipientPublicKey), ciphertext: envelope))),
            ("ciphertextHex", .hex(recovery)), ("pairingCiphertextHex", .hex(envelope)),
            ("pairingID", .str(lower(pairing))),
            ("recipientKeyHashHex", .hex(Bootstrap.recipientKeyHash(first.recipientPublicKey))),
        ]))

        // Which account and which data set the engine's state belongs to.
        for (name, url, id, binding) in [
            ("plain", "https://sync.example", space, String(repeating: "b", count: 32)),
            ("port-and-case", "https://Sync.example:8443", pairing, "m\u{E9}mbership." + String(repeating: "0", count: 246)),
        ] {
            let url = URL(string: url)!
            cases.append(vcase("scope-identity-\(name)", [
                ("kind", .str("scope-identity")), ("server", .str(url.absoluteString)),
                ("serverInstanceID", .str(lower(instance))), ("spaceID", .str(lower(id))), ("scopeBinding", .str(binding)),
                ("datasetGeneration", .str(lower(Fixture.uuidB))),
                ("accountHex", .hex(SnippetsCloudTransport.accountIdentity(
                    baseURL: url, protocolMajor: 2, serverInstanceID: instance, spaceID: id, scopeBinding: binding).data)),
                ("datasetHex", .hex(SnippetsCloudTransport.datasetIdentity(
                    baseURL: url, protocolMajor: 2, serverInstanceID: instance, spaceID: id, scopeBinding: binding,
                    datasetGeneration: Fixture.uuidB).data)),
            ]))
        }

        // The shipping functions, with their own randomness.
        let nonce = Data.filled(7, 32)
        let proof = try LibraryActionAuthorization.sign(
            nonce: nonce, challengeID: pairing, material: material, serverURL: server, serverInstanceID: instance, spaceID: space)
        let sealed = try Bootstrap.seal(bundle, for: value)
        let made = try Bootstrap.createRecoveryEnvelope(for: bundle, serverURL: server, spaceID: space, keyEpoch: 2)
        return [
            VectorFile(
                name: "C01-cloud-codecs",
                pins: "SnippetsCloudAccountKey, LibraryKeyBootstrap, LibraryActionAuthorization and the identities of SnippetsCloudTransport (shipping code)",
                notes: [
                    "`seal(_:for:)` and `createRecoveryEnvelope` have no seam for their randomness: the two envelopes here are assembled from the same public pieces and were opened by the shipping readers.",
                    "The associated data is private in Swift and transcribed; the shipping readers authenticate it.",
                ],
                cases: cases),
            VectorFile(
                name: "C01-cloud-codecs", direction: .open,
                pins: "LibraryKeyBootstrap.seal, createRecoveryEnvelope and LibraryActionAuthorization.sign, with their own randomness",
                cases: [
                    vcase("pairing-envelope", [
                        ("kind", .str("pairing-envelope")), ("pairingPayload", .str(goodPairing)), ("now", .int(now)),
                        ("privateKeyHex", .hex(first.privateKey)), ("materialHex", .hex(material)), ("envelope", utf8Text(sealed)),
                    ]),
                    vcase("recovery-kit", [
                        ("kind", .str("recovery-kit")), ("payload", .str(try made.kit.qrPayload())),
                        ("code", .str(made.kit.longCode)), ("materialHex", .hex(material)), ("envelopeHex", .hex(made.ciphertext)),
                    ]),
                    vcase("action-proof", [
                        ("kind", .str("action-proof")), ("nonceHex", .hex(nonce)), ("signatureHex", .hex(proof.signature)),
                        ("publicKeyHex", .hex(try LibraryActionAuthorization.publicKey(
                            material: material, serverURL: server, serverInstanceID: instance, spaceID: space))),
                    ]),
                ]),
        ]
    }

    // MARK: - What Kotlin wrote

    /// One JSON object of texts, all of it written by the Kotlin code a moment ago: pairings expire.
    static func check(_ data: Data) throws -> [(String, J)] {
        guard let file = try JSONSerialization.jsonObject(with: data) as? [String: String] else {
            throw InteropFailure("an object of texts is expected")
        }
        func text(_ key: String) throws -> String {
            guard let value = file[key] else { throw InteropFailure("\(key) is missing") }
            return value
        }
        func bytes(_ key: String) throws -> Data {
            guard let value = Data(hex: try text(key)) else { throw InteropFailure("\(key) is not hex") }
            return value
        }
        let expected = try bytes("materialHex")
        let pending = try Bootstrap.PendingPairing(jsonData: Data(text("pendingPairing").utf8))
        try require(try pending.invitation.qrPayload() == text("pairingPayload"), "the pairing payload is byte-exact")
        try require(try Bootstrap.open(Data(text("pairingEnvelope").utf8), pending: pending).material == expected, "the pairing envelope opens")
        let request = try Bootstrap.DeviceSignInRequest(qrPayload: text("deviceSignInPayload"))
        try require(try request.qrPayload() == text("deviceSignInPayload"), "the device payload is byte-exact")
        try require(try request.confirmationCode == text("confirmationCode"), "the confirmation code agrees")
        let signIn = try Bootstrap.PendingDeviceSignIn(jsonData: Data(text("pendingDeviceSignIn").utf8))
        try require(try signIn.jsonData == Data(text("pendingDeviceSignIn").utf8), "the pending sign-in is byte-exact")
        let kit = try Bootstrap.RecoveryKit(qrPayload: text("recoveryPayload"))
        try require(try kit.qrPayload() == text("recoveryPayload"), "the kit is byte-exact")
        let typed = try Bootstrap.RecoveryKit(
            longCode: text("recoveryCode"), serverURL: kit.serverURL, spaceID: kit.spaceID, keyEpoch: kit.keyEpoch)
        try require(typed == kit, "the code names the kit")
        try require(try Bootstrap.openRecoveryEnvelope(bytes("recoveryEnvelopeHex"), kit: typed).material == expected, "the recovery envelope opens")
        guard let instance = UUID(uuidString: try text("serverInstanceID")) else { throw InteropFailure("serverInstanceID") }
        let key = try LibraryActionAuthorization.publicKey(
            material: expected, serverURL: kit.serverURL, serverInstanceID: instance, spaceID: kit.spaceID)
        try require(try key == bytes("publicKeyHex"), "the public key agrees")
        let message = Data("snippets-library-action-proof-v1\n".utf8) + (try bytes("challengeHex"))
        try require(
            try Curve25519.Signing.PublicKey(rawRepresentation: key).isValidSignature(bytes("signatureHex"), for: message),
            "the signature verifies")
        return [("checked", .n(9))]
    }
}
