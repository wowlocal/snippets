import CloudKit
import Foundation

// App targets only: CloudKit stays outside CorePackage and snippets-cli.

/// Where the file for an Android phone lies while its code shows.
///
/// A zone of its own, never `SnippetLibrary`: there, one record that is not a snippet stops
/// sync on every device, and so does removing one. Every shipped version limits its fetches
/// to `SnippetLibrary`, so it does not see this zone. The record type and its three fields
/// are those the Production schema already has; zones are not part of a schema.
nonisolated enum CloudKitLinkSchema {
    static let zoneName = "SnippetLink"
    static let recordName = "link"
    /// In the field `rev`. The phone reads any other value as "update Snippets".
    static let revision = "link-v1"

    static var zoneID: CKRecordZone.ID {
        CKRecordZone.ID(zoneName: zoneName, ownerName: CKCurrentUserDefaultName)
    }

    static var recordID: CKRecord.ID { CKRecord.ID(recordName: recordName, zoneID: zoneID) }
}

/// The mailbox in the user's iCloud. `CloudKitLinkPublisher` is the real one; tests use a
/// fake.
nonisolated protocol ICloudLinkPublishing: Sendable {
    /// The signed-in account, derived exactly as the sync transport derives it.
    func accountIdentity() async throws -> SyncAccountIdentity
    func saveZone() async throws
    /// Puts `file` in the zone in the place of whatever lies there.
    func save(_ file: Data) async throws
    /// What lies there now. Throws when that could not be found out, which is never the
    /// same as "nothing".
    func look() async throws -> ICloudLinkZoneContent
    /// Takes the sealed keys out of iCloud if `letter` is still the version that lies there,
    /// and returns false, changing nothing, if it is not.
    func empty(_ letter: ICloudLinkLetter) async throws -> Bool
    /// Unconditional: look first. Succeeds when the zone is not there.
    func deleteZone() async throws
}

/// A file as it was found, with what it takes to replace exactly this version.
nonisolated struct ICloudLinkLetter: Sendable, Equatable {
    let file: Data
    /// CloudKit's own fields of the record, the change tag among them.
    let version: Data
}

nonisolated enum ICloudLinkZoneContent: Sendable, Equatable {
    /// Some device removed it. The phone never does: it deletes the record only.
    case noZone
    case noRecord
    /// A record that `empty` has been over.
    case emptied
    case letter(ICloudLinkLetter)
}

/// The calls `CloudKitLinkPublisher` makes, so that tests can see every one of them. The
/// live value is `live(containerIdentifier:)`.
nonisolated struct CloudKitLinkOperations: Sendable {
    var accountStatus: @Sendable () async throws -> CKAccountStatus
    var userRecordID: @Sendable () async throws -> CKRecord.ID
    var modifyZones: @Sendable (
        _ saving: [CKRecordZone], _ deleting: [CKRecordZone.ID]
    ) async throws -> (saved: [CKRecordZone.ID: Result<CKRecordZone, any Error>],
                       deleted: [CKRecordZone.ID: Result<Void, any Error>])
    var saveRecord: @Sendable (
        CKRecord, CKModifyRecordsOperation.RecordSavePolicy
    ) async throws -> [CKRecord.ID: Result<CKRecord, any Error>]
    var fetchRecord: @Sendable (CKRecord.ID) async throws -> CKRecord
}

/// Talks to the private database directly. It has no part in sync: it makes no
/// CKSyncEngine, reads no change feed, and names no zone but `SnippetLink`.
@available(macOS 15.0, *)
nonisolated final class CloudKitLinkPublisher: ICloudLinkPublishing {
    private let operations: CloudKitLinkOperations
    private let containerIdentifier: String
    private let environment: @Sendable () -> CloudKitContainerEnvironment

    init(
        containerIdentifier: String = CloudKitSchema.containerIdentifier,
        operations: CloudKitLinkOperations? = nil,
        environment: (@Sendable () -> CloudKitContainerEnvironment)? = nil
    ) {
        self.containerIdentifier = containerIdentifier
        self.operations = operations ?? .live(containerIdentifier: containerIdentifier)
        self.environment = environment ?? {
            CloudKitRuntimeEnvironment.current(containerIdentifier: containerIdentifier)
        }
    }

    // `@concurrent`: container creation and, on iOS, reading the signed entitlements must
    // not run on the caller's actor, which is the main one.
    @concurrent
    func accountIdentity() async throws -> SyncAccountIdentity {
        let environment = environment()
        guard environment != .unrecognized else { throw CKError(.badContainer) }
        switch try await operations.accountStatus() {
        case .available: break
        case .noAccount, .restricted: throw CKError(.notAuthenticated)
        case .temporarilyUnavailable: throw CKError(.accountTemporarilyUnavailable)
        case .couldNotDetermine: throw CKError(.serviceUnavailable)
        @unknown default: throw CKError(.serviceUnavailable)
        }
        return CloudKitAccountIdentity.derive(
            containerIdentifier: containerIdentifier,
            databaseScope: .private,
            environment: environment,
            userRecordID: try await operations.userRecordID())
    }

    @concurrent
    func saveZone() async throws {
        let zoneID = CloudKitLinkSchema.zoneID
        guard let result = try await operations.modifyZones([CKRecordZone(zoneID: zoneID)], []).saved[zoneID] else {
            throw CKError(.internalError)
        }
        _ = try result.get()
    }

    @concurrent
    func save(_ file: Data) async throws {
        let record = CKRecord(recordType: CloudKitSchema.recordType, recordID: CloudKitLinkSchema.recordID)
        // `.allKeys`: a newer code takes the place of an older one, whoever made it.
        try await save(record, blob: file, deleted: false, policy: .allKeys)
    }

    @concurrent
    func look() async throws -> ICloudLinkZoneContent {
        let record: CKRecord
        do {
            record = try await operations.fetchRecord(CloudKitLinkSchema.recordID)
        } catch {
            switch CloudKitLinkErrors.cause(of: error)?.code {
            case .unknownItem: return .noRecord
            case .zoneNotFound, .userDeletedZone: return .noZone
            default: throw error
            }
        }
        if (record[CloudKitSchema.Field.deleted] as? NSNumber)?.boolValue == true { return .emptied }
        let coder = NSKeyedArchiver(requiringSecureCoding: true)
        record.encodeSystemFields(with: coder)
        // Something without a file is still something that lies there.
        return .letter(ICloudLinkLetter(
            file: record[CloudKitSchema.Field.blob] as? Data ?? Data(), version: coder.encodedData))
    }

    /// CloudKit compares change tags when a record is saved, but `CKModifyRecordsOperation`
    /// deletes by name alone, and a zone the same. Deleting would thus also hit a newer code
    /// that another device saved since we looked. So the version we saw is overwritten with
    /// an empty record, or nothing happens. `deleted` makes it "no file" to the phone.
    @concurrent
    func empty(_ letter: ICloudLinkLetter) async throws -> Bool {
        let coder = try NSKeyedUnarchiver(forReadingFrom: letter.version)
        coder.requiresSecureCoding = true
        defer { coder.finishDecoding() }
        guard let record = CKRecord(coder: coder), record.recordID == CloudKitLinkSchema.recordID else {
            throw CKError(.internalError)
        }
        do {
            try await save(record, blob: Data(), deleted: true, policy: .ifServerRecordUnchanged)
            return true
        } catch {
            guard CloudKitLinkErrors.cause(of: error)?.code == .serverRecordChanged
                || CloudKitLinkErrors.isGone(error) else { throw error }
            return false
        }
    }

    private func save(
        _ record: CKRecord, blob: Data, deleted: Bool, policy: CKModifyRecordsOperation.RecordSavePolicy
    ) async throws {
        record[CloudKitSchema.Field.rev] = CloudKitLinkSchema.revision as CKRecordValue
        record[CloudKitSchema.Field.deleted] = deleted as CKRecordValue
        record[CloudKitSchema.Field.blob] = blob as CKRecordValue
        guard let result = try await operations.saveRecord(record, policy)[record.recordID] else {
            throw CKError(.internalError)
        }
        _ = try result.get()
    }

    @concurrent
    func deleteZone() async throws {
        let zoneID = CloudKitLinkSchema.zoneID
        do {
            guard let result = try await operations.modifyZones([], [zoneID]).deleted[zoneID] else {
                throw CKError(.internalError)
            }
            try result.get()
        } catch let error where CloudKitLinkErrors.isGone(error) {
            return
        }
    }
}

nonisolated enum CloudKitLinkErrors {
    /// The record or its zone is certainly not there.
    static func isGone(_ error: any Error) -> Bool {
        switch cause(of: error)?.code {
        case .unknownItem, .zoneNotFound, .userDeletedZone: true
        default: false
        }
    }

    static func failure(for error: any Error) -> ICloudPhoneLinkFailure {
        guard let code = cause(of: error)?.code else {
            return (error as NSError).domain == NSURLErrorDomain ? .offline : .refused
        }
        return switch code {
        case .networkUnavailable, .networkFailure, .serviceUnavailable: .offline
        case .notAuthenticated, .accountTemporarilyUnavailable, .managedAccountRestricted: .account
        case .quotaExceeded: .storageFull
        default: .refused
        }
    }

    /// CloudKit wraps the answer for one record or zone in a partial failure. Every call
    /// here is about exactly one, so the first inner error is the answer.
    static func cause(of error: any Error) -> CKError? {
        guard let error = error as? CKError else { return nil }
        guard error.code == .partialFailure else { return error }
        return error.partialErrorsByItemID?.values.lazy.compactMap { $0 as? CKError }.first ?? error
    }
}

@available(macOS 15.0, *)
extension CloudKitLinkOperations {
    static func live(containerIdentifier: String) -> CloudKitLinkOperations {
        // Made on the first call: `CKContainer` traps in a process without the entitlement,
        // and the tests that inject operations never get here. The container is always named;
        // the default one follows the bundle identifier and is not this app's.
        @Sendable func container() -> CKContainer { CKContainer(identifier: containerIdentifier) }
        // A person is waiting, and a code that comes a minute late is of no use. CloudKit's
        // own limit for a whole operation is seven days.
        @Sendable func configuration() -> CKOperation.Configuration {
            let configuration = CKOperation.Configuration()
            configuration.qualityOfService = .userInitiated
            configuration.timeoutIntervalForRequest = 20
            configuration.timeoutIntervalForResource = 30
            return configuration
        }
        return CloudKitLinkOperations(
            accountStatus: { try await container().accountStatus() },
            userRecordID: { try await container().userRecordID() },
            modifyZones: { saving, deleting in
                try await container().privateCloudDatabase.configuredWith(configuration: configuration()) {
                    let results = try await $0.modifyRecordZones(saving: saving, deleting: deleting)
                    return (results.saveResults, results.deleteResults)
                }
            },
            saveRecord: { record, policy in
                try await container().privateCloudDatabase.configuredWith(configuration: configuration()) {
                    try await $0.modifyRecords(
                        saving: [record], deleting: [], savePolicy: policy, atomically: true).saveResults
                }
            },
            fetchRecord: { recordID in
                try await container().privateCloudDatabase.configuredWith(configuration: configuration()) {
                    try await $0.record(for: recordID)
                }
            })
    }
}
