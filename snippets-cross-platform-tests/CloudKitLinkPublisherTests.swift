import CloudKit
import XCTest
#if os(macOS)
@testable import Snippets_Debug
#else
@testable import Snippets
#endif

/// Every call `CloudKitLinkPublisher` can make goes through `CloudKitLinkOperations`; what
/// these tests see is what CloudKit would get.
final class CloudKitLinkPublisherTests: XCTestCase {
    private final class Log: @unchecked Sendable {
        private let lock = NSLock()
        private var _zones: [CKRecordZone.ID] = []
        private var _saves: [(CKRecord, CKModifyRecordsOperation.RecordSavePolicy)] = []
        func zone(_ ids: [CKRecordZone.ID]) { lock.withLock { _zones += ids } }
        func save(_ record: CKRecord, _ policy: CKModifyRecordsOperation.RecordSavePolicy) {
            lock.withLock { _saves.append((record, policy)) }
            zone([record.recordID.zoneID])
        }
        var zones: [CKRecordZone.ID] { lock.withLock { _zones } }
        var saves: [(CKRecord, CKModifyRecordsOperation.RecordSavePolicy)] { lock.withLock { _saves } }
    }

    private let log = Log()

    private func operations(
        status: CKAccountStatus = .available,
        fetch: @escaping @Sendable (CKRecord.ID) throws -> CKRecord = { _ in throw CKError(.unknownItem) },
        saveError: CKError? = nil, zoneError: CKError? = nil
    ) -> CloudKitLinkOperations {
        let log = log
        return CloudKitLinkOperations(
            accountStatus: { status },
            userRecordID: { CKRecord.ID(recordName: "_user") },
            modifyZones: { saving, deleting in
                log.zone(saving.map(\.zoneID) + deleting)
                return (
                    Dictionary(uniqueKeysWithValues: saving.map { zone in
                        (zone.zoneID, zoneError.map { .failure($0) } ?? .success(zone))
                    }),
                    Dictionary(uniqueKeysWithValues: deleting.map { id in
                        (id, zoneError.map { .failure($0) } ?? .success(()))
                    }))
            },
            saveRecord: { record, policy in
                log.save(record, policy)
                return [record.recordID: saveError.map { .failure($0) } ?? .success(record)]
            },
            fetchRecord: { id in
                log.zone([id.zoneID])
                return try fetch(id)
            })
    }

    @available(macOS 15.0, *)
    private func publisher(
        _ operations: CloudKitLinkOperations, environment: CloudKitContainerEnvironment = .development
    ) -> CloudKitLinkPublisher {
        CloudKitLinkPublisher(operations: operations, environment: { environment })
    }

    private static func record(_ file: Data, deleted: Bool = false) -> CKRecord {
        let record = CKRecord(recordType: CloudKitSchema.recordType, recordID: CloudKitLinkSchema.recordID)
        record["rev"] = "link-v1"
        record["deleted"] = deleted as CKRecordValue
        record["blob"] = file as CKRecordValue
        return record
    }

    func testOnlyTheLinkZoneIsEverNamed() async throws {
        guard #available(macOS 15.0, *) else { throw XCTSkip("iCloud needs macOS 15") }
        let publisher = publisher(operations(fetch: { _ in Self.record(Data("sealed".utf8)) }))
        try await publisher.saveZone()
        try await publisher.save(Data("sealed".utf8))
        guard case .letter(let letter) = try await publisher.look() else { return XCTFail("no letter") }
        XCTAssertEqual(letter.file, Data("sealed".utf8))
        let emptied = try await publisher.empty(letter)
        XCTAssertTrue(emptied)
        try await publisher.deleteZone()
        XCTAssertEqual(Set(log.zones.map(\.zoneName)), ["SnippetLink"])
        XCTAssertEqual(log.zones.count, 5)
        XCTAssertNotEqual(CloudKitLinkSchema.zoneName, CloudKitSchema.zoneName)
    }

    func testTheRecordIsWhatThePhoneReads() async throws {
        guard #available(macOS 15.0, *) else { throw XCTSkip("iCloud needs macOS 15") }
        let publisher = publisher(operations(fetch: { _ in Self.record(Data("sealed".utf8)) }))
        try await publisher.save(Data("sealed".utf8))
        guard case .letter(let letter) = try await publisher.look() else { return XCTFail("no letter") }
        _ = try await publisher.empty(letter)

        let (saved, overwrite) = log.saves[0]
        XCTAssertEqual(saved.recordType, "SnippetRecord")
        XCTAssertEqual(saved.recordID.recordName, "link")
        XCTAssertEqual(Set(saved.allKeys()), ["rev", "deleted", "blob"])
        XCTAssertEqual(saved["rev"] as? String, "link-v1")
        XCTAssertEqual((saved["deleted"] as? NSNumber)?.intValue, 0)
        XCTAssertEqual(saved["blob"] as? Data, Data("sealed".utf8))
        XCTAssertEqual(overwrite, .allKeys)

        // Emptying must never win over a version we have not seen.
        let (emptied, conditional) = log.saves[1]
        XCTAssertEqual(conditional, .ifServerRecordUnchanged)
        XCTAssertEqual((emptied["deleted"] as? NSNumber)?.intValue, 1)
        XCTAssertEqual(emptied["blob"] as? Data, Data())
    }

    func testWhatIsMissingIsToldApartFromWhatIsUnknown() async throws {
        guard #available(macOS 15.0, *) else { throw XCTSkip("iCloud needs macOS 15") }
        for (code, content) in [
            (CKError.Code.unknownItem, ICloudLinkZoneContent.noRecord), (.zoneNotFound, .noZone), (.userDeletedZone, .noZone),
        ] {
            let found = try await publisher(operations(fetch: { _ in throw CKError(code) })).look()
            XCTAssertEqual(found, content)
        }
        let emptied = try await publisher(operations(fetch: { _ in Self.record(Data(), deleted: true) })).look()
        XCTAssertEqual(emptied, .emptied)
        for code in [CKError.Code.networkFailure, .notAuthenticated, .requestRateLimited] {
            do {
                _ = try await publisher(operations(fetch: { _ in throw CKError(code) })).look()
                XCTFail("\(code) is not an answer")
            } catch { XCTAssertEqual((error as? CKError)?.code, code) }
        }
    }

    func testAChangedRecordIsNotEmptied() async throws {
        guard #available(macOS 15.0, *) else { throw XCTSkip("iCloud needs macOS 15") }
        let fetch: @Sendable (CKRecord.ID) throws -> CKRecord = { _ in Self.record(Data("sealed".utf8)) }
        for code in [CKError.Code.serverRecordChanged, .unknownItem, .zoneNotFound] {
            let publisher = publisher(operations(fetch: fetch, saveError: CKError(code)))
            guard case .letter(let letter) = try await publisher.look() else { return XCTFail("no letter") }
            let emptied = try await publisher.empty(letter)
            XCTAssertFalse(emptied)
        }
        let offline = publisher(operations(fetch: fetch, saveError: CKError(.networkFailure)))
        guard case .letter(let letter) = try await offline.look() else { return XCTFail("no letter") }
        do {
            _ = try await offline.empty(letter)
            XCTFail("unknown is not an answer")
        } catch {}
    }

    func testErrorsForOneZoneAreNotSwallowed() async throws {
        guard #available(macOS 15.0, *) else { throw XCTSkip("iCloud needs macOS 15") }
        let failing = publisher(operations(zoneError: CKError(.networkFailure)))
        do {
            try await failing.saveZone()
            XCTFail("the per-zone result holds the error")
        } catch {}
        do {
            try await failing.deleteZone()
            XCTFail("the per-zone result holds the error")
        } catch {}
        try await publisher(operations(zoneError: CKError(.zoneNotFound))).deleteZone()
    }

    func testTheIdentityIsTheOneSyncUsesAndDoubtIsAnError() async throws {
        guard #available(macOS 15.0, *) else { throw XCTSkip("iCloud needs macOS 15") }
        let identity = try await publisher(operations(), environment: .production).accountIdentity()
        XCTAssertEqual(identity, CloudKitAccountIdentity.derive(
            containerIdentifier: "iCloud.com.khm.snippets", databaseScope: .private, environment: .production,
            userRecordID: CKRecord.ID(recordName: "_user")))
        for status in [CKAccountStatus.noAccount, .restricted, .couldNotDetermine, .temporarilyUnavailable] {
            do {
                _ = try await publisher(operations(status: status)).accountIdentity()
                XCTFail("\(status) has no identity")
            } catch {}
        }
        do {
            _ = try await publisher(operations(), environment: .unrecognized).accountIdentity()
            XCTFail("an unrecognized environment fails closed")
        } catch {}
    }

    func testErrorsBecomeTheReasonsTheUserSees() {
        for (code, failure) in [
            (CKError.Code.networkUnavailable, ICloudPhoneLinkFailure.offline), (.networkFailure, .offline),
            (.serviceUnavailable, .offline), (.notAuthenticated, .account), (.quotaExceeded, .storageFull),
            (.accountTemporarilyUnavailable, .account), (.serverRejectedRequest, .refused), (.internalError, .refused),
        ] {
            XCTAssertEqual(CloudKitLinkErrors.failure(for: CKError(code)), failure)
        }
        let wrapped = CKError(.partialFailure, userInfo: [
            CKPartialErrorsByItemIDKey: [CloudKitLinkSchema.recordID: CKError(.quotaExceeded)],
        ])
        XCTAssertEqual(CloudKitLinkErrors.failure(for: wrapped), .storageFull)
        XCTAssertEqual(CloudKitLinkErrors.failure(for: URLError(.notConnectedToInternet)), .offline)
    }
}
