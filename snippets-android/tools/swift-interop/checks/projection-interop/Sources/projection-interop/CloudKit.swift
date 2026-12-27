import CloudKit
import Foundation
import ObjectiveC.runtime
@testable import SnippetsCore

// An Apple device on the Kotlin tests' fake CloudKit (`FakeCloudKit.kt`), for
// `ICloudInteropTest`. Everything of the shipping iCloud provider runs except Apple's part:
//
//   SyncEngine → CloudKitTransport → CloudKitSyncTransportAdapter → [CKSyncEngine]
//
// `CloudKitSyncDriving` is the seam the app's own tests use. This driver stands where
// `CloudKitSyncEngineDriver` drives CKSyncEngine: it moves records over HTTP, makes real
// `CKRecord`s of them, and maps those with the shipping `CloudKitRecordMapping`,
// `CloudKitErrorMapping` and the static helpers of `CloudKitSyncEngineDriver`. No container
// is ever created, so nothing here needs an entitlement or reaches Apple.

/// The fake's web endpoints, called as an Apple device: its `DEVICE_TOKEN` needs no sign-in.
nonisolated struct FakeCloudKitService: Sendable {
    let origin: URL
    let user: String

    struct Refusal: Error {
        let code: String
    }

    func call(_ path: String, _ body: [String: Any]) async throws -> [String: Any] {
        let base = "/database/1/\(CloudKitSchema.containerIdentifier)/production/private/"
        guard let url = URL(string: origin.absoluteString + base + path + "?ckAPIToken=an-apple-device") else {
            throw ToolFailure(message: "bad origin")
        }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        let (data, _) = try await URLSession.shared.data(for: request)
        guard let answer = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw ToolFailure(message: "not an object")
        }
        if let code = answer["serverErrorCode"] as? String { throw Refusal(code: code) }
        return answer
    }
}

@available(macOS 15.0, *)
nonisolated final class FakeCloudKitDriver: CloudKitSyncDriving, @unchecked Sendable {
    typealias BatchProvider = @Sendable (CloudKitSyncSendScope, Int) async -> CloudKitRecordZoneChangeBatch?
    typealias EventHandler = @Sendable (CloudKitSyncDriverEvent) async -> Void

    let automaticallySync = false
    let events: AsyncStream<CloudKitSyncDriverEvent>
    var hasPendingUntrackedChanges = false

    private let service: FakeCloudKitService
    private let zoneID = CKRecordZone.ID(zoneName: CloudKitSchema.zoneName, ownerName: CKCurrentUserDefaultName)
    private let createsZone: Bool
    /// What CKSyncEngine keeps in its serialization: here, the zone's sync token.
    private var state: Data?
    private var isRunning = false
    private var batchProvider: BatchProvider?
    private var eventHandler: EventHandler?

    init(service: FakeCloudKitService, state: Data?, createsZone: Bool) {
        self.service = service
        self.state = state
        self.createsZone = createsZone && state == nil
        events = AsyncStream { $0.finish() }
    }

    func start() { isRunning = true }
    func restart(from stateSerialization: Data?) { state = stateSerialization; isRunning = true }
    func invalidate() { isRunning = false }
    func cancelOperations() async {}

    func installBatchProvider(
        _ provider: nonisolated(nonsending) @escaping @Sendable (CloudKitSyncSendScope, Int) async -> CloudKitRecordZoneChangeBatch?
    ) { batchProvider = provider }
    func installEventHandler(
        _ handler: nonisolated(nonsending) @escaping @Sendable (CloudKitSyncDriverEvent) async -> Void
    ) { eventHandler = handler }

    func prepareForFirstFetch() async throws {
        guard createsZone else { return }
        _ = try await service.call("zones/modify", ["operations": [
            ["operationType": "create", "zone": ["zoneID": ["zoneName": CloudKitSchema.zoneName]]],
        ]])
    }

    private func deliver(_ event: CloudKitSyncDriverEvent) async { await eventHandler?(event) }

    // MARK: Records

    /// A record as the server returns it. CloudKit has no public way to make one: the tag is
    /// set as the app's own `CloudKitCASTests` set it.
    private func serverRecord(_ json: [String: Any]) throws -> CKRecord {
        guard let name = json["recordName"] as? String, let type = json["recordType"] as? String,
              let tag = json["recordChangeTag"] as? String, let fields = json["fields"] as? [String: [String: Any]]
        else { throw ToolFailure(message: "malformed record") }
        let record = CKRecord(recordType: type, recordID: CKRecord.ID(recordName: name, zoneID: zoneID))
        for (key, field) in fields {
            switch field["type"] as? String {
            case "STRING": record[key] = field["value"] as? String
            // What the native client reads for an INT64 that a web client wrote.
            case "INT64": record[key] = (field["value"] as? NSNumber).map { NSNumber(value: $0.int64Value) }
            case "BYTES": record[key] = (field["value"] as? String).flatMap { Data(base64Encoded: $0) }
            default: throw ToolFailure(message: "unknown field type")
            }
        }
        guard let ivar = class_getInstanceVariable(CKRecord.self, "_etag") else { throw ToolFailure(message: "no tag hook") }
        object_setIvar(record, ivar, tag as NSString)
        guard record.recordChangeTag == tag else { throw ToolFailure(message: "the tag did not stay") }
        return record
    }

    /// Save policy `.ifServerRecordUnchanged`: conditional on the tag that the record carries.
    private func operation(_ record: CKRecord) throws -> [String: Any] {
        guard let rev = record[CloudKitSchema.Field.rev] as? String,
              let deleted = record[CloudKitSchema.Field.deleted] as? NSNumber,
              let blob = record[CloudKitSchema.Field.blob] as? Data
        else { throw ToolFailure(message: "the mapper left out a field") }
        var json: [String: Any] = [
            "recordName": record.recordID.recordName, "recordType": record.recordType,
            "fields": [
                CloudKitSchema.Field.rev: ["value": rev, "type": "STRING"],
                CloudKitSchema.Field.deleted: ["value": deleted.int64Value, "type": "INT64"],
                CloudKitSchema.Field.blob: ["value": blob.base64EncodedString(), "type": "BYTES"],
            ],
        ]
        json["recordChangeTag"] = record.recordChangeTag
        return ["operationType": record.recordChangeTag == nil ? "create" : "update", "record": json]
    }

    // MARK: Operations

    func fetchChanges() async throws {
        guard isRunning else { throw SyncTransportFailure.unreachable(detail: "the driver does not run") }
        await deliver(.willFetch)
        var more = true
        while more {
            var request: [String: Any] = ["zoneID": ["zoneName": CloudKitSchema.zoneName], "resultsLimit": 200]
            if let state { request["syncToken"] = String(decoding: state, as: UTF8.self) }
            let answer = try await service.call("changes/zone", ["zones": [request]])
            guard let zone = (answer["zones"] as? [[String: Any]])?.first else { throw ToolFailure(message: "no zone") }
            if let code = zone["serverErrorCode"] as? String {
                guard code == "ZONE_NOT_FOUND" else { throw SyncTransportFailure.unreachable(detail: code) }
                await deliver(.remoteDataLoss(.zoneDeleted))
                return
            }
            let entries = zone["records"] as? [[String: Any]] ?? []
            // As `CloudKitSyncEngineDriver.handleEvent` answers `.fetchedRecordZoneChanges`.
            if entries.contains(where: { $0["deleted"] as? Bool == true }) {
                await deliver(.remoteDataLoss(.physicalRecordDeletion))
                return
            }
            do {
                let records = try entries.map {
                    try CloudKitRecordMapping.makeWireRecord(from: try serverRecord($0), expectedZoneID: zoneID)
                }
                await deliver(.fetchedRecords(records, physicalDeletionCount: 0))
            } catch {
                await deliver(.operationFailed(.rejected(.permanent(
                    detail: "CloudKit returned a snippet record this build cannot map"))))
                return
            }
            guard let token = zone["syncToken"] as? String else { throw ToolFailure(message: "no sync token") }
            state = Data(token.utf8)
            await deliver(.stateUpdate(Data(token.utf8)))
            more = zone["moreComing"] as? Bool ?? false
        }
        await deliver(.didFetch)
    }

    func sendChanges() async throws {
        guard isRunning else { throw SyncTransportFailure.unreachable(detail: "the driver does not run") }
        while let proposed = await batchProvider?(.all, Int.max) {
            guard let chunk = CloudKitTransport.chunk(proposed.recordsToSave).first, !chunk.isEmpty else { break }
            let issued = Dictionary(uniqueKeysWithValues: chunk.map { ($0.id, $0) })
            let sent = try chunk.map { try CloudKitRecordMapping.makeRecord(from: $0, in: zoneID) }
            let answer: [String: Any]
            do {
                answer = try await service.call("records/modify", [
                    "zoneID": ["zoneName": CloudKitSchema.zoneName], "atomic": false, "operations": try sent.map(operation),
                ])
            } catch let refusal as FakeCloudKitService.Refusal {
                guard refusal.code == "ZONE_NOT_FOUND" else { throw SyncTransportFailure.unreachable(detail: refusal.code) }
                await deliver(.remoteDataLoss(.zoneDeleted))
                return
            }
            var results: [CloudKitSentResult] = []
            for (record, entry) in zip(sent, answer["records"] as? [[String: Any]] ?? []) {
                let result: CloudKitSentResult?
                if let code = entry["serverErrorCode"] as? String {
                    result = CloudKitSyncEngineDriver.failedSentResult(
                        failedRecord: record, error: try await nativeError(code, for: record), issued: issued, zoneID: zoneID)
                } else {
                    result = CloudKitSyncEngineDriver.savedSentResult(savedRecord: try serverRecord(entry), issued: issued, zoneID: zoneID)
                }
                if let result { results.append(result) }
            }
            guard results.count == chunk.count else { throw ToolFailure(message: "an unanswered record") }
            await deliver(.sentRecords(results, submissionID: proposed.submissionID))
        }
        await deliver(.didSend)
    }

    /// The `CKError` the native client raises for it. A conflict carries the server's record.
    private func nativeError(_ code: String, for record: CKRecord) async throws -> CKError {
        switch code {
        case "CONFLICT", "EXISTS":
            let answer = try await service.call("records/lookup", [
                "zoneID": ["zoneName": CloudKitSchema.zoneName], "records": [["recordName": record.recordID.recordName]],
            ])
            guard let held = (answer["records"] as? [[String: Any]])?.first else { throw ToolFailure(message: "no record") }
            return CKError(.serverRecordChanged, userInfo: [CKRecordChangedErrorServerRecordKey: try serverRecord(held)])
        case "NOT_FOUND": return CKError(.unknownItem)
        case "QUOTA_EXCEEDED": return CKError(.quotaExceeded)
        case "THROTTLED", "TRY_AGAIN_LATER", "ZONE_BUSY": return CKError(.zoneBusy)
        default: throw ToolFailure(message: "no native error for \(code)")
        }
    }
}

/// Seals nothing: the checkpoint lies in the test's own folder, and its key would be a Keychain item.
private nonisolated struct PlainCheckpoint: CloudKitSyncCheckpointCrypting {
    func seal(_ plaintext: Data) throws -> Data { plaintext }
    func open(_ sealed: Data) throws -> Data { sealed }
}

/// The shipping iCloud transport for the device whose support folder is selected.
func iCloudTransport(origin: String, user: String) throws -> any SyncTransport {
    guard #available(macOS 15.0, *) else { throw ToolFailure(message: "iCloud sync needs macOS 15") }
    guard let url = URL(string: origin), url.host == "127.0.0.1" else { throw ToolFailure(message: "loopback only") }
    let service = FakeCloudKitService(origin: url, user: user)
    return CloudKitTransport(
        accountStatusProvider: { .available },
        userRecordIDProvider: { CKRecord.ID(recordName: user) },
        environmentProvider: { .production },
        checkpointStore: CloudKitSyncCheckpointStore(
            url: SnippetStorageLocations.cloudKitSyncCheckpointFileURL,
            temporaryDirectory: SnippetStorageLocations.tmpFolderURL, cryptor: PlainCheckpoint()),
        driverProvider: { state, createsZone in FakeCloudKitDriver(service: service, state: state, createsZone: createsZone) })
}
