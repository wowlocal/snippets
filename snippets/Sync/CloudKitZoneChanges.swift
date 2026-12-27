import CloudKit
import Foundation

// App target only — CloudKit never crosses into CorePackage or snippets-cli.

/// One page of the zone's change feed, requested directly from the server.
nonisolated struct CloudKitZoneChangesPage: Equatable, Sendable {
    var records: [WireRecord]
    /// Archived `CKServerChangeToken`. It covers exactly `records` and earlier pages, so
    /// it may be stored only after they are durable. Never log it.
    var token: Data
    var moreComing: Bool
}

/// What a direct zone request answered. Transient failures are thrown instead, mapped by
/// `CloudKitErrorMapping` exactly like CKSyncEngine's own.
nonisolated enum CloudKitZoneChangesReply: Equatable, Sendable {
    case page(CloudKitZoneChangesPage)
    /// The server no longer knows the token; the caller starts again from nil.
    case tokenExpired
    case remoteDataLoss(CloudKitRemoteDataLoss)
    /// The answer violates this transport's contract and must stop sync, as the same
    /// answer through CKSyncEngine does.
    case unusable(SyncTransportFailure)
}

nonisolated enum CloudKitZoneChanges {
    /// Bounds one page. Without a limit CloudKit may wait days for a connection, and the
    /// round, which has to end before sync can stop, would wait with it.
    static func operationConfiguration() -> CKOperation.Configuration {
        let configuration = CKOperation.Configuration()
        configuration.qualityOfService = .userInitiated
        configuration.timeoutIntervalForRequest = 60
        configuration.timeoutIntervalForResource = 5 * 60
        return configuration
    }

    /// Reads one page. It never creates the zone: a missing zone is a reviewed halt.
    static func request(
        from database: CKDatabase,
        zoneID: CKRecordZone.ID,
        since token: Data?
    ) async throws -> CloudKitZoneChangesReply {
        var previous: CKServerChangeToken?
        if let token {
            guard let decoded = CloudKitCursor.unarchive(token) else { return .tokenExpired }
            previous = decoded
        }
        do {
            let result = try await database.configuredWith(
                configuration: operationConfiguration()
            ) { [previous] configured in
                try await configured.recordZoneChanges(inZoneWith: zoneID, since: previous)
            }
            guard let next = CloudKitCursor.archive(result.changeToken) else {
                throw SyncTransportFailure.unreachable(
                    detail: "CloudKit returned a change token that could not be stored")
            }
            return try reply(
                records: result.modificationResultsByID.mapValues { $0.map(\.record) },
                hasPhysicalDeletions: !result.deletions.isEmpty,
                token: next,
                moreComing: result.moreComing,
                zoneID: zoneID)
        } catch {
            return try reply(for: error, zoneID: zoneID)
        }
    }

    /// Applies the checks CKSyncEngine's delegate applies to a fetched batch. One bad
    /// record refuses the whole page, because the token covers all of it.
    static func reply(
        records: [CKRecord.ID: Result<CKRecord, any Error>],
        hasPhysicalDeletions: Bool,
        token: Data,
        moreComing: Bool,
        zoneID: CKRecordZone.ID
    ) throws -> CloudKitZoneChangesReply {
        guard records.keys.allSatisfy({ $0.zoneID == zoneID }) else {
            return .unusable(.rejected(.permanent(
                detail: "CloudKit returned records outside the snippet zone")))
        }
        if hasPhysicalDeletions { return .remoteDataLoss(.physicalRecordDeletion) }

        var mapped: [WireRecord] = []
        for result in records.values {
            // A record the server could not return is thrown to the caller's mapping.
            let record = try result.get()
            guard let wire = try? CloudKitRecordMapping.makeWireRecord(
                from: record, expectedZoneID: zoneID) else {
                return .unusable(.rejected(.permanent(
                    detail: "CloudKit returned a snippet record this build cannot map")))
            }
            mapped.append(wire)
        }
        mapped.sort { $0.id.uuidString < $1.id.uuidString }
        return .page(CloudKitZoneChangesPage(
            records: mapped, token: token, moreComing: moreComing))
    }

    static func reply(
        for error: any Error,
        zoneID: CKRecordZone.ID
    ) throws -> CloudKitZoneChangesReply {
        if let failure = error as? SyncTransportFailure { throw failure }
        let scoped = CloudKitErrorMapping.zoneError(in: error, for: zoneID) ?? error
        if CloudKitErrorMapping.isZoneInvalidated(scoped) {
            return .remoteDataLoss(remoteDataLoss(for: scoped))
        }
        if (scoped as? CKError)?.code == .changeTokenExpired { return .tokenExpired }
        Diagnostics.record(.cloudKitFailure(
            operation: .fetchChanges,
            failure: DiagnosticFailure(scoped)))
        throw CloudKitErrorMapping.failure(for: scoped)
    }

    /// The same three reasons CKSyncEngine reports for a deleted zone.
    private static func remoteDataLoss(for error: any Error) -> CloudKitRemoteDataLoss {
        guard let error = error as? CKError else { return .zoneDeleted }
        if error.code == .userDeletedZone { return .zonePurged }
        let resetEncryptedData = error.userInfo[CKErrorUserDidResetEncryptedDataKey] as? NSNumber
        return resetEncryptedData?.boolValue == true ? .encryptedDataReset : .zoneDeleted
    }
}

/// Owns the one direct request of a driver so that cancelling the driver also cancels it
/// and waits until it has left CloudKit.
nonisolated final class CloudKitZoneRequestSlot: @unchecked Sendable {
    private let lock = NSLock()
    private var running: [UUID: Task<CloudKitZoneChangesReply, any Error>] = [:]

    func run(
        _ operation: @escaping @Sendable () async throws -> CloudKitZoneChangesReply
    ) async throws -> CloudKitZoneChangesReply {
        let id = UUID()
        let task = lock.withLock {
            let created = Task { try await operation() }
            running[id] = created
            return created
        }
        defer { lock.withLock { running[id] = nil } }
        return try await withTaskCancellationHandler {
            try await task.value
        } onCancel: {
            task.cancel()
        }
    }

    func cancel() {
        for task in lock.withLock({ Array(running.values) }) { task.cancel() }
    }

    func cancelAndWait() async {
        let tasks = lock.withLock { Array(running.values) }
        for task in tasks { task.cancel() }
        for task in tasks { _ = await task.result }
    }
}
