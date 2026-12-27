import CloudKit
import Foundation
import Synchronization

// App target only. This adapter lets CKSyncEngine own CloudKit scheduling while the
// durable SyncJournal remains the sole source of outbound user intent.

nonisolated enum CloudKitSyncSendScope: Equatable, Sendable {
    case all
    case recordIDs(Set<UUID>)

    func contains(_ id: UUID) -> Bool {
        switch self {
        case .all: true
        case .recordIDs(let ids): ids.contains(id)
        }
    }
}

nonisolated struct CloudKitRecordZoneChangeBatch: Equatable, Sendable {
    var recordsToSave: [WireRecord]
    var recordIDsToDelete: [UUID]
    /// The submit lease these records belong to. Every batch of one submission carries
    /// the same value, however many CKSyncEngine sends ask for it.
    var submissionID: UInt64 = 0
}

/// Which records of the current submission were already handed to CKSyncEngine.
///
/// The scope is the submission, not one CKSyncEngine send: an automatic send can overlap
/// the manual one. Forgetting at `willSendChanges` dropped the first send's acceptance
/// (its saved record no longer matched anything issued) and uploaded the same record a
/// second time, which then conflicted with this device's own write.
nonisolated struct CloudKitIssuedRecords: Sendable {
    private(set) var submissionID: UInt64?
    private(set) var records: [UUID: WireRecord] = [:]

    /// Atomically selects and marks the records one send may carry. `select` narrows the
    /// not-yet-issued records to the send's scope and size.
    mutating func claim(
        from batch: CloudKitRecordZoneChangeBatch,
        select: ([WireRecord]) -> [WireRecord]
    ) -> [WireRecord] {
        if let submissionID, batch.submissionID < submissionID { return [] }
        if submissionID != batch.submissionID {
            submissionID = batch.submissionID
            records.removeAll(keepingCapacity: true)
        }
        let remaining = batch.recordsToSave.filter { records[$0.id] == nil }
        guard !remaining.isEmpty else { return [] }
        let claimed = select(remaining)
        for record in claimed { records[record.id] = record }
        return claimed
    }

    mutating func removeAll() {
        submissionID = nil
        records.removeAll(keepingCapacity: false)
    }
}

nonisolated enum CloudKitSentResult: Equatable, Sendable {
    case accepted(id: UUID, rev: String, recordVersion: SyncRecordVersion)
    case rejected(id: UUID, rejection: SyncRejection)

    var id: UUID {
        switch self {
        case .accepted(let id, _, _), .rejected(let id, _): id
        }
    }
}

private nonisolated extension SyncTransportFailure {
    /// The server could not be asked now, but nothing speaks against applying records
    /// this device already holds.
    var leavesInboxUsable: Bool {
        switch self {
        case .unreachable, .rejected(.rateLimited): true
        default: false
        }
    }
}

private nonisolated extension SyncSubmitResult {
    /// The server stored this write, or answered with the value it holds instead.
    var provesServerMovedOn: Bool {
        switch outcome {
        case .accepted: true
        case .rejected(.conflict(let remote)): remote?.id == id
        case .rejected: false
        }
    }
}

nonisolated enum CloudKitSyncAccountChange: Equatable, Sendable {
    case signIn
    case signOut
    case switchAccounts
}

nonisolated enum CloudKitRemoteDataLoss: Equatable, Sendable {
    case physicalRecordDeletion
    case zoneDeleted
    case zonePurged
    case encryptedDataReset

    var failureDetail: String {
        switch self {
        case .physicalRecordDeletion:
            return "CloudKit physically deleted a snippet record"
        case .zoneDeleted:
            return "the CloudKit record zone was deleted"
        case .zonePurged:
            return "CloudKit purged the record zone"
        case .encryptedDataReset:
            return "CloudKit reset encrypted data in the record zone"
        }
    }
}

nonisolated enum CloudKitSyncDriverEvent: Sendable {
    case stateUpdate(Data)
    case accountChange(CloudKitSyncAccountChange)
    case willFetch
    case fetchedRecords([WireRecord], physicalDeletionCount: Int)
    case didFetch
    /// `submissionID` names the submission the records were issued for, so that a late
    /// result is never credited to the next one. `nil` is the simple test-driver form.
    case sentRecords([CloudKitSentResult], submissionID: UInt64? = nil)
    case didSend
    case operationFailed(SyncTransportFailure)
    case remoteDataLoss(CloudKitRemoteDataLoss)
}

nonisolated protocol CloudKitSyncDriving: AnyObject, Sendable {
    var automaticallySync: Bool { get }
    var events: AsyncStream<CloudKitSyncDriverEvent> { get }
    var hasPendingUntrackedChanges: Bool { get set }

    func prepareForFirstFetch() async throws
    /// Starts the scheduler only after fresh-zone creation has been recorded in the
    /// encrypted checkpoint. Established/repaired scopes may already be running.
    func completeFirstFetchPreparation() throws
    func restart(from stateSerialization: Data?) throws
    func invalidate()
    /// Returns only after an awaited delegate event handler has fully returned to the
    /// driver. Fakes use it to model the same reentrancy fence deterministically.
    func waitForEventHandlerReturn() async
    func sendChanges() async throws
    /// Lets CKSyncEngine fetch what it already believes has changed. It learns that only
    /// from a push, so this alone does not ask the server; `requestZoneChanges` does.
    func fetchChanges() async throws
    /// One page of the zone's change feed straight from the server. It must not create
    /// a missing zone. Throws only mapped transient or policy failures.
    func requestZoneChanges(since token: Data?) async throws -> CloudKitZoneChangesReply
    /// Deterministic concurrency seam after the adapter freezes a fetch reply snapshot.
    /// Production drivers use the no-op default; strict fakes can deliver an automatic
    /// callback here to prove that a later generation cannot leak into the frozen reply.
    func fetchReplySnapshotValidated() async
    func cancelOperations() async
    func installBatchProvider(
        _ provider: nonisolated(nonsending) @escaping @Sendable (
            CloudKitSyncSendScope, Int
        ) async -> CloudKitRecordZoneChangeBatch?
    )
    func installEventHandler(
        _ handler: nonisolated(nonsending) @escaping @Sendable (
            CloudKitSyncDriverEvent
        ) async -> Void
    )
    func start() throws
}

nonisolated extension CloudKitSyncDriving {
    /// Stream-only test drivers have no awaited callback to unwind. Production and the
    /// strict orchestration fake override this with an explicit callback-return fence.
    func waitForEventHandlerReturn() async {}
    func completeFirstFetchPreparation() throws {}
    func fetchReplySnapshotValidated() async {}
}

/// Bridges the project transport contract to CKSyncEngine without creating a second
/// outbox. A submit is an immutable in-memory lease over the exact `WireRecord`s already
/// frozen in SyncJournal; `hasPendingUntrackedChanges` is only CKSyncEngine's wake hint.
// iCloud sync needs macOS 15 (Synchronization's Atomic); on macOS 14 the app offers
// Git instead (`SyncBackendSelectionStore.iCloudSyncAvailable`).
@available(macOS 15.0, *)
nonisolated final class CloudKitSyncTransportAdapter: SyncTransport, @unchecked Sendable {
    static let antiEntropyInterval: TimeInterval = 24 * 60 * 60
    /// A CKSyncEngine fetch or send that overlaps a direct request makes their order
    /// unknown, so the request is repeated this often before the round is retried later.
    private static let maximumFetchAttempts = 3

    let identifier = "icloud"
    let supportsPush = true
    let pollInterval: TimeInterval = 6 * 60 * 60
    let changeCheckInterval: TimeInterval? = 5 * 60
    let events: AsyncStream<SyncTransportEvent>

    private let accountIdentity: SyncAccountIdentity
    private let checkpointStore: CloudKitSyncCheckpointStore
    private let driver: any CloudKitSyncDriving
    private let retrySleeper: @Sendable (TimeInterval) async throws -> Void
    private let now: @Sendable () -> Date
    private let fullResyncInterval: TimeInterval
    private let verifyScope: @Sendable () async throws -> Void
    private let state: State
    private let eventReceiver: CloudKitSyncAdapterEventReceiver
    private let eventContinuation: AsyncStream<SyncTransportEvent>.Continuation
    private let wakeLock = NSLock()
    private var wakeGeneration: UInt64 = 0
    private var eventTask: Task<Void, Never>?
    private let retryLock = NSLock()
    private var retryTask: Task<Void, Never>?
    private var retryGeneration: UInt64 = 0
    private let preparation = CloudKitSyncDriverPreparation()
    private let maintenance = CloudKitAdapterMaintenanceQueue()
    private let terminalInvalidationLock = NSLock()
    private var terminalDriverInvalidated = false
    private let lifecycle = CloudKitAdapterLifecycleGate()

    init(
        accountIdentity: SyncAccountIdentity,
        checkpointStore: CloudKitSyncCheckpointStore,
        driver: any CloudKitSyncDriving,
        now: @escaping @Sendable () -> Date = Date.init,
        fullResyncInterval: TimeInterval = CloudKitSyncTransportAdapter.antiEntropyInterval,
        verifyScope: @escaping @Sendable () async throws -> Void = {},
        retrySleeper: @escaping @Sendable (TimeInterval) async throws -> Void = { delay in
            let bounded = min(max(delay.isFinite ? delay : 5, 0.1), 6 * 60 * 60)
            try await Task.sleep(nanoseconds: UInt64(bounded * 1_000_000_000))
        }
    ) throws {
        self.accountIdentity = accountIdentity
        self.checkpointStore = checkpointStore
        self.driver = driver
        self.now = now
        self.fullResyncInterval = fullResyncInterval
        self.verifyScope = verifyScope
        self.retrySleeper = retrySleeper
        let eventReceiver = CloudKitSyncAdapterEventReceiver()
        self.eventReceiver = eventReceiver

        switch checkpointStore.load(for: accountIdentity) {
        case .missing:
            // Direct adapter construction is a test seam and the transport's genuinely
            // fresh path. Reviewed/local resets always create their own checkpoint
            // before reaching this initializer and can therefore disable bootstrap.
            try checkpointStore.reset(
                for: accountIdentity,
                allowsZoneBootstrap: true)
        case .loaded:
            break
        case .scopeMismatch:
            throw SyncTransportFailure.accountChanged
        case .unreadable:
            throw SyncTransportFailure.checkpointUnreadable(
                detail: "the encrypted CloudKit scheduler checkpoint is unreadable")
        }
        guard case .loaded(let initialCheckpoint) = checkpointStore.load(
            for: accountIdentity) else {
            throw SyncTransportFailure.checkpointUnreadable(
                detail: "the encrypted CloudKit scheduler checkpoint disappeared")
        }
        state = State(
            accountIdentity: accountIdentity,
            checkpointStore: checkpointStore,
            durableSerialization: initialCheckpoint.serialization,
            schedulerFetchIsFullResync: initialCheckpoint.fullResyncInProgress,
            now: now)

        var continuation: AsyncStream<SyncTransportEvent>.Continuation!
        events = AsyncStream(bufferingPolicy: .unbounded) { continuation = $0 }
        eventContinuation = continuation
        eventTask = nil

        driver.installBatchProvider { [weak self] scope, limit in
            guard let self else { return nil }
            return self.nextRecordZoneChangeBatch(scope: scope, limit: limit)
        }
        // Production callbacks are awaited by CKSyncEngine's serial delegate. Handling
        // them inline makes `sendChanges()`/`fetchChanges()` return only after the
        // corresponding durable checkpoint transition. The stream remains as a fallback
        // seam for simple test drivers and non-CKSyncEngine implementations.
        driver.installEventHandler { [weak eventReceiver] event in
            await eventReceiver?.consume(event)
        }
        let stream = driver.events
        eventTask = Task { [weak eventReceiver] in
            for await event in stream {
                guard let eventReceiver else { return }
                await eventReceiver.consume(event)
            }
        }
        // Capturing `self` weakly in a closure formed before an initializer returns can
        // permanently produce nil. Install it into a separately initialized weak box
        // only after every stored property is valid, and before CKSyncEngine can emit.
        eventReceiver.install(self)
        Diagnostics.record(.cloudKitSchedulerTransition(
            action: .initialized,
            reason: initialCheckpoint.fullResyncInProgress ? .initial : nil,
            fullResync: initialCheckpoint.fullResyncInProgress,
            pendingGenerationCount: initialCheckpoint.generations.count,
            unreadyGenerationCount: initialCheckpoint.unreadyGenerationCount))
        try driver.start()
    }

    deinit {
        eventTask?.cancel()
        retryTask?.cancel()
        eventContinuation.finish()
    }

    /// Permanently detaches this adapter and waits until its CKSyncEngine can no longer
    /// deliver a callback or own an operation for the private database. The coordinator
    /// uses this as the replacement-engine barrier; `invalidate()` alone is deliberately
    /// fire-and-forget for callback-safe internal error paths.
    func shutdown() async {
        lifecycle.stop()
        maintenance.stopAccepting()
        preparation.stopAccepting()
        cancelRetry()
        eventTask?.cancel()
        eventTask = nil
        eventContinuation.finish()
        driver.invalidate()
        await driver.waitForEventHandlerReturn()
        // Fresh-zone preparation and callback maintenance can both outlive the call
        // that started them. Drain their synchronously registered tasks before the
        // final cancellation barrier, so no checkpoint write, restart, or late cancel
        // can begin after shutdown returns.
        await preparation.waitUntilIdle()
        await maintenance.waitUntilIdle()
        await driver.cancelOperations()
    }

    func resolveAccountIdentity() async throws -> SyncAccountIdentity? {
        try state.consumeOperationFailure()
        return accountIdentity
    }

    func acknowledgeFetched(through cursor: SyncCursor?) async throws {
        guard let cursor else { return }
        guard let acknowledged = CloudKitSyncCursor.decode(cursor) else {
            throw SyncTransportFailure.checkpointUnreadable(
                detail: "the durable CloudKit inbox cursor is incompatible")
        }
        do {
            try checkpointStore.acknowledge(
                through: acknowledged.throughSequence,
                epoch: acknowledged.epoch,
                for: accountIdentity)
        } catch CloudKitSyncCheckpointStore.Failure.wrongEpoch {
            // The inbox was replaced after this reply, so nothing in it was in the reply.
            // Core stored everything already, and the next fetch is a full one.
        }
    }

    /// Detaches a transport instance that its owner has removed from the account scope.
    /// This is deliberately synchronous: no CKSyncEngine API is entered until the
    /// asynchronously scheduled cancellation runs after the caller's current callback.
    func invalidate() {
        invalidateTerminalDriverAfterCallback()
    }

    func fetchChanges(since cursor: SyncCursor?) async throws -> SyncFetch {
        try state.requireUsable()

        var checkpoint = try checkpoint()
        var cursorRequiresFullResync = cursor == nil
        if let cursor {
            if let acknowledged = CloudKitSyncCursor.decode(cursor),
               acknowledged.epoch == checkpoint.epoch {
                try checkpointStore.acknowledge(
                    through: acknowledged.throughSequence,
                    epoch: acknowledged.epoch,
                    for: accountIdentity)
                checkpoint = try self.checkpoint()
            } else {
                guard checkpoint.serialization == nil
                        || checkpoint.fullResyncInProgress
                        || !checkpoint.generations.isEmpty else {
                    throw SyncTransportFailure.checkpointUnreadable(
                        detail: "the Core cursor is incompatible with restored CloudKit state")
                }
                cursorRequiresFullResync = true
            }
        }

        let hasDurableInbox = !checkpoint.generations.isEmpty
            && checkpoint.generations.allSatisfy(\.isReadyForCore)
        if hasDurableInbox, state.isFirstReply(from: checkpoint) {
            // Records already on this device never wait for the network. If the server
            // was not asked just now, another round does that after this one.
            if !state.engineAnsweredRecently { eventContinuation.yield(.changesAvailable) }
            return makeFetch(checkpoint, isFullResync: cursorRequiresFullResync)
        }
        if hasDurableInbox {
            // Core saw this inbox before and could not use all of it, for example while
            // a secure snippet waits for its vault. That must not hide newer changes.
            let reply: CloudKitSyncCheckpoint
            do {
                reply = try await fetchThroughDriver()
            } catch let failure as SyncTransportFailure where failure.leavesInboxUsable {
                try Task.checkCancellation()
                try state.requireUsable()
                reply = try self.checkpoint()
            }
            return makeFetch(reply, isFullResync: cursorRequiresFullResync)
        }

        // This reset repairs a suspicious standalone state update and provides a
        // bounded daily anti-entropy pass independent of pushes and change tokens. Core
        // separately fences a missing/lost base through its journal-first reset path.
        let fullResyncReason: DiagnosticCloudSchedulerReason? = if checkpoint.requiresFullResync {
            .checkpointRepair
        } else if checkpoint.needsFullResync(at: now(), interval: fullResyncInterval) {
            .antiEntropy
        } else {
            nil
        }
        if let fullResyncReason {
            checkpoint = try await resetSchedulerForFullResync(reason: fullResyncReason)
            if !checkpoint.generations.isEmpty,
               checkpoint.generations.allSatisfy(\.isReadyForCore) {
                return makeFetch(
                    checkpoint,
                    isFullResync: checkpoint.generations.contains(where: \.isFullResync))
            }
        }

        let isFullResync = checkpoint.fullResyncInProgress
        return makeFetch(try await fetchThroughDriver(), isFullResync: isFullResync)
    }

    /// Runs one explicit fetch and returns the checkpoint it verified as complete.
    private func fetchThroughDriver() async throws -> CloudKitSyncCheckpoint {
        var replyCheckpoint: CloudKitSyncCheckpoint?
        state.beginManualFetch()
        do {
            try await prepareDriver()
            try await fetchFromServer()
            try state.finishManualFetch()
            try state.consumeOperationFailure()
            let settled = try self.checkpoint()
            guard !state.hasIncompleteFetch,
                  settled.generations.allSatisfy(\.isReadyForCore) else {
                throw SyncTransportFailure.unreachable(
                    detail: "CloudKit fetch pages are durable but the fetch boundary is incomplete")
            }
            replyCheckpoint = settled
        } catch {
            // CKSyncEngine can both deliver a retryable delegate failure and make the
            // enclosing fetchChanges() throw. Complete the rollback after the callback
            // has unwound even on that throwing path.
            do {
                try await performPendingDriverRestartIfNeeded()
            } catch {
                _ = state.abortManualFetch()
                throw error
            }
            if let rollback = state.abortManualFetch() {
                driver.invalidate()
                await driver.cancelOperations()
                do {
                    _ = try restartDriverIfActive(
                        from: rollback.serialization,
                        isFullResync: rollback.isFullResync)
                } catch {
                    let failure = error as? SyncTransportFailure
                        ?? .checkpointUnreadable(
                            detail: "the durable CloudKit scheduler state is incompatible")
                    _ = state.recordCallbackFailure(failure)
                    invalidateTerminalDriverAfterCallback()
                    throw failure
                }
            }
            if state.hasTerminalFailure {
                invalidateTerminalDriverAfterCallback()
                try state.requireUsable()
            }
            throw error
        }
        try state.requireUsable()
        guard let replyCheckpoint else {
            throw SyncTransportFailure.checkpointUnreadable(
                detail: "the verified CloudKit fetch reply snapshot disappeared")
        }
        await driver.fetchReplySnapshotValidated()
        try state.requireUsable()
        // Return exactly the snapshot whose ready prefix was checked above. An
        // automatic callback may atomically append another sealed generation after
        // that check, but it belongs to the next reply and cannot advance this cursor.
        return replyCheckpoint
    }

    /// Asks the server for changes, every time.
    ///
    /// CKSyncEngine goes first: it owns the initial and the daily full scan, and it takes
    /// whatever a push told it about. It makes no request at all when it believes that
    /// nothing changed, so a missed push would stay missed. The zone is therefore also
    /// asked directly, unless CKSyncEngine has only just brought its changes.
    private func fetchFromServer() async throws {
        for _ in 0..<Self.maximumFetchAttempts {
            try await driver.fetchChanges()
            try await performPendingDriverRestartIfNeeded()
            try state.consumeOperationFailure()

            let settled = try checkpoint()
            // Until a scan from nil is complete the zone's content comes from it alone.
            // An unfinished fetch is reported by the caller.
            guard settled.serialization != nil, !settled.fullResyncInProgress,
                  settled.generations.allSatisfy(\.isReadyForCore),
                  !state.hasIncompleteFetch else { return }
            let token = checkpointStore.zoneChangeToken(for: accountIdentity)
            if token != nil, state.engineAnsweredRecently { return }
            if try await requestZoneChanges(since: token) { return }
        }
        throw SyncTransportFailure.unreachable(
            detail: "CloudKit's own sync kept overlapping the request for changes")
    }

    /// Asks the zone directly, once, without starting a fetch: no pages, no checkpoint
    /// write and no log line when nothing changed. Everything but a plain "nothing new"
    /// is left to a round, which repeats the request and draws the consequences.
    func hasRemoteChanges() async throws -> Bool {
        try state.requireUsable()
        let settled = try checkpoint()
        guard settled.serialization != nil, !settled.fullResyncInProgress,
              settled.generations.allSatisfy(\.isReadyForCore),
              let token = checkpointStore.zoneChangeToken(for: accountIdentity)
        else { return true }
        // CKSyncEngine has just answered, or is about to: its own event starts a round.
        guard !state.engineAnsweredRecently,
              let start = try state.beginZoneRequest() else { return false }
        defer { state.endZoneRequest() }

        let reply = try await driver.requestZoneChanges(since: token)
        try Task.checkCancellation()
        guard case .page(let page) = reply, !page.moreComing else { return true }
        guard !page.records.isEmpty else { return false }
        guard state.isAllKnown(page.records) else { return true }
        // A push already brought all of these. Move the token once, or every later check
        // would download them again.
        _ = try await storeZoneChanges(
            page.records, token: page.token, replacing: token,
            isFullResync: false, start: start)
        return false
    }

    /// Reads the zone's change feed from `storedToken` to its end and stores the result
    /// as one generation. Nothing is durable before the last page, so an interruption
    /// anywhere only makes the server send the same changes again.
    ///
    /// Returns false when CKSyncEngine worked at the same time. Which of the two answers
    /// is newer is then unknown, and an older copy must never follow a newer one into
    /// the inbox, so this answer is dropped and the caller asks again.
    private func requestZoneChanges(since storedToken: Data?) async throws -> Bool {
        guard let start = try state.beginZoneRequest() else { return false }
        defer { state.endZoneRequest() }

        var token = storedToken
        var isFullResync = storedToken == nil
        var restarted = false
        var latest: [UUID: WireRecord] = [:]
        while true {
            let reply: CloudKitZoneChangesReply
            do {
                reply = try await driver.requestZoneChanges(since: token)
            } catch {
                try Task.checkCancellation()
                if state.engineWorked(since: start) { return false }
                throw error
            }
            try Task.checkCancellation()

            switch reply {
            case .page(let page):
                if state.engineWorked(since: start) { return false }
                for record in page.records { latest[record.id] = record }
                guard page.moreComing else {
                    return try await storeZoneChanges(
                        latest.values.sorted { $0.id.uuidString < $1.id.uuidString },
                        token: page.token,
                        replacing: storedToken,
                        isFullResync: isFullResync,
                        start: start)
                }
                guard page.token != token else {
                    throw SyncTransportFailure.unreachable(
                        detail: "CloudKit's change feed did not advance")
                }
                token = page.token
            case .tokenExpired:
                guard token != nil, !restarted else {
                    throw SyncTransportFailure.unreachable(
                        detail: "CloudKit kept refusing its own change token")
                }
                restarted = true
                token = nil
                isFullResync = true
                latest.removeAll()
            case .remoteDataLoss(let reason):
                throw await stopped(by: .remoteDataLoss(reason))
            case .unusable(let failure):
                throw await stopped(by: .operationFailed(failure))
            }
        }
    }

    private func storeZoneChanges(
        _ records: [WireRecord],
        token: Data,
        replacing storedToken: Data?,
        isFullResync: Bool,
        start: State.ZoneRequestStart
    ) async throws -> Bool {
        var storedCount = 0
        if !records.isEmpty || token != storedToken {
            // Unlike CKSyncEngine, a direct request is not bound to an account: after a
            // switch it reads the new one. Prove the scope before keeping anything.
            try await verifyScope()
            let stored: Int??
            do {
                stored = try lifecycle.performIfActive {
                    try state.storeZoneChanges(
                        records, token: token, isFullResync: isFullResync, start: start)
                }
            } catch let failure as SyncTransportFailure {
                throw failure
            } catch {
                throw await stopped(by: .operationFailed(.rejected(.permanent(
                    detail: "the CloudKit scheduler checkpoint could not be persisted"))))
            }
            guard let stored else {
                throw SyncTransportFailure.unreachable(
                    detail: "the CloudKit transport has stopped")
            }
            guard let count = stored else { return false }
            storedCount = count
        }
        Diagnostics.record(.cloudKitSyncEvent(
            kind: .zoneRequest,
            recordCount: storedCount,
            fetchDepth: 0,
            submitActive: false,
            fullResync: isFullResync,
            generationSealed: storedCount > 0))
        return true
    }

    /// Sends a terminal answer through the path CKSyncEngine's own events take, so both
    /// end in the same halt, and returns the failure to throw.
    private func stopped(by event: CloudKitSyncDriverEvent) async -> any Error {
        await consumeDriverEvent(event)
        do {
            try state.requireUsable()
        } catch {
            return error
        }
        return SyncTransportFailure.unreachable(detail: "the CloudKit transport has stopped")
    }

    /// Retires the old scheduler epoch before clearing its watermark. A callback that
    /// completed while cancellation was draining wins atomically: its durable inbox is
    /// returned first and the repair remains sticky for the following round.
    private func resetSchedulerForFullResync(
        reason: DiagnosticCloudSchedulerReason
    ) async throws -> CloudKitSyncCheckpoint {
        driver.invalidate()
        await driver.waitForEventHandlerReturn()
        await driver.cancelOperations()
        await driver.waitForEventHandlerReturn()
        try state.retireSchedulerForFullResync()

        var settled = try checkpoint()
        if !settled.generations.isEmpty {
            try restartDriverIfActive(
                from: settled.serialization,
                isFullResync: settled.fullResyncInProgress)
            Diagnostics.record(.cloudKitSchedulerTransition(
                action: .durableInboxPreserved,
                reason: reason,
                fullResync: settled.fullResyncInProgress,
                pendingGenerationCount: settled.generations.count,
                unreadyGenerationCount: settled.unreadyGenerationCount))
            return settled
        }

        try checkpointStore.reset(
            for: accountIdentity,
            allowsZoneBootstrap: false,
            keepsZoneToken: reason == .antiEntropy)
        do {
            try restartDriverIfActive(from: nil, isFullResync: true)
        } catch {
            let failure = error as? SyncTransportFailure
                ?? .checkpointUnreadable(
                    detail: "the CloudKit scheduler could not start a full reconciliation")
            _ = state.recordCallbackFailure(failure)
            throw failure
        }
        settled = try checkpoint()
        Diagnostics.record(.cloudKitSchedulerTransition(
            action: .fullResyncStarted,
            reason: reason,
            fullResync: true,
            pendingGenerationCount: settled.generations.count,
            unreadyGenerationCount: settled.unreadyGenerationCount))
        return settled
    }

    func submit(_ records: [WireRecord], at cursor: SyncCursor?) async throws -> SyncSubmission {
        try state.requireUsable()
        guard !records.isEmpty else {
            return SyncSubmission(
                results: [], cursor: cursor, accountIdentity: accountIdentity)
        }

        // Everything already sealed was fetched before any answer to this submit exists.
        let inboxWatermark = try checkpoint().nextSequence
        try state.beginSubmit(records)
        let wakeAtStart = wakeLock.withLock { wakeGeneration }
        driver.hasPendingUntrackedChanges = true
        do {
            try await prepareDriver()
            try await driver.sendChanges()
            try state.consumeOperationFailure()
            try state.requireUsable()
            let results = try state.finishSubmit()
            try discardInboxSuperseded(
                by: results, offered: records, sealedBefore: inboxWatermark)
            settleWake(after: wakeAtStart)
            scheduleRetryIfNeeded(for: results)
            return SyncSubmission(
                results: results,
                cursor: cursor,
                accountIdentity: accountIdentity)
        } catch {
            state.abortSubmit()
            settleWake(after: wakeAtStart)
            if state.hasTerminalFailure {
                invalidateTerminalDriverAfterCallback()
                try state.requireUsable()
            }
            throw error
        }
    }

    /// Core applies a submit's answers first and the following fetch second, so whatever
    /// the fetch returns for a record is taken as the newer value. An inbox generation
    /// sealed before the submit breaks that order: the server has since accepted our
    /// write or answered with its current value. Replaying the older one rewinds Core's
    /// agreed base, which turns this device's own next edit into a conflict copy, or
    /// reverts text whose upload was just accepted.
    ///
    /// A page sealed while the submit was running may be older or newer than the answer.
    /// It is obsolete only if it holds the exact generation the write was conditioned on:
    /// an acceptance replaced that one, and a conflict proves the server had left it.
    /// A page sealed even later is checked the same way as it is sealed.
    ///
    /// This happens before Core sees the results. A crash in between leaves the offer
    /// frozen in the journal, and retrying it obtains the authoritative value again.
    private func discardInboxSuperseded(
        by results: [SyncSubmitResult],
        offered: [WireRecord],
        sealedBefore watermark: UInt64
    ) throws {
        let answered = Set(results.lazy.filter(\.provesServerMovedOn).map(\.id))
        guard !answered.isEmpty else { return }
        let replaced = Dictionary(
            offered.compactMap { record in record.recordVersion.map { (record.id, $0) } },
            uniquingKeysWith: { first, _ in first })
        try checkpointStore.discardRecords(for: accountIdentity) { sequence, record in
            guard answered.contains(record.id) else { return false }
            if sequence < watermark { return true }
            guard let version = record.recordVersion,
                  let replacedVersion = replaced[record.id] else { return false }
            return CloudKitRecordVersion.isSameGeneration(version, replacedVersion)
        }
    }

    /// Coalesced wake only. The journal, never CKSyncEngine.State, owns the records.
    func localChangesAvailable() {
        wakeLock.withLock { wakeGeneration &+= 1 }
        driver.hasPendingUntrackedChanges = true
    }

    /// User-facing Sync Now asks CKSyncEngine to push before fetching, matching the
    /// domain engine's no-lost-local-edit ordering.
    func syncNow() async throws {
        try state.requireUsable()
        try await prepareDriver()
        do {
            try await driver.sendChanges()
            try state.consumeOperationFailure()
        } catch {
            if state.hasTerminalFailure { try state.requireUsable() }
            throw error
        }

        state.beginManualFetch()
        do {
            try await fetchFromServer()
            try state.finishManualFetch()
            try state.consumeOperationFailure()
        } catch {
            do {
                try await performPendingDriverRestartIfNeeded()
            } catch {
                _ = state.abortManualFetch()
                throw error
            }
            if let rollback = state.abortManualFetch() {
                driver.invalidate()
                await driver.cancelOperations()
                _ = try restartDriverIfActive(
                    from: rollback.serialization,
                    isFullResync: rollback.isFullResync)
            }
            if state.hasTerminalFailure { try state.requireUsable() }
            throw error
        }
    }

    func nextRecordZoneChangeBatch(
        scope: CloudKitSyncSendScope,
        limit: Int
    ) -> CloudKitRecordZoneChangeBatch? {
        state.nextBatch(scope: scope, limit: limit)
    }

    func handle(_ event: CloudKitSyncDriverEvent) async throws {
        let outcome = try state.handle(event)
        if let diagnosticEvent = outcome.diagnosticEvent {
            Diagnostics.record(diagnosticEvent)
        }
        if outcome.cancelAfterCallback {
            invalidateTerminalDriverAfterCallback()
        } else if outcome.invalidateDriver {
            cancelRetry()
            driver.invalidate()
        }
        if outcome.restartAfterCallback {
            scheduleRestartAfterCallback()
        }
        if outcome.notifyCore {
            eventContinuation.yield(.changesAvailable)
        }
    }

    private func checkpoint() throws -> CloudKitSyncCheckpoint {
        switch checkpointStore.load(for: accountIdentity) {
        case .loaded(let checkpoint):
            return checkpoint
        case .missing:
            throw SyncTransportFailure.rejected(.permanent(
                detail: "the CloudKit scheduler checkpoint disappeared"))
        case .scopeMismatch:
            throw SyncTransportFailure.accountChanged
        case .unreadable:
            throw SyncTransportFailure.checkpointUnreadable(
                detail: "the encrypted CloudKit scheduler checkpoint is unreadable")
        }
    }

    fileprivate func consumeDriverEvent(_ event: CloudKitSyncDriverEvent) async {
        guard lifecycle.acceptsEvents else { return }
        do {
            try await handle(event)
        } catch {
            let failure = error as? SyncTransportFailure
                ?? .rejected(.permanent(
                    detail: "the CloudKit scheduler checkpoint could not be persisted"))
            let outcome = state.recordCallbackFailure(failure)
            if outcome.cancelAfterCallback {
                invalidateTerminalDriverAfterCallback()
            } else if outcome.invalidateDriver {
                cancelRetry()
                driver.invalidate()
            }
            if outcome.restartAfterCallback {
                scheduleRestartAfterCallback()
            }
            eventContinuation.yield(.changesAvailable)
        }
    }

    private func prepareDriver() async throws {
        try await preparation.run { [driver, checkpointStore, accountIdentity, lifecycle] in
            try await driver.prepareForFirstFetch()
            // The zone save must become durable before constructing an automatically
            // scheduling CKSyncEngine. If this write fails, no fetch can race ahead and
            // a retry may safely repeat the idempotent zone save.
            let completed = try lifecycle.restartIfActive {
                try checkpointStore.markZoneEstablished(for: accountIdentity)
                try driver.completeFirstFetchPreparation()
            }
            guard completed else { throw CancellationError() }
        }
    }

    /// A delegate callback may only detach local driver state. CKSyncEngine calls are
    /// deferred until the production driver explicitly observes that callback unwind,
    /// avoiding reentrancy into Apple's serial delegate machinery.
    private func scheduleCancellationAfterCallback() {
        maintenance.schedule { [driver] in
            await driver.waitForEventHandlerReturn()
            await driver.cancelOperations()
        }
    }

    private func scheduleRestartAfterCallback() {
        maintenance.schedule { [weak self] in
            guard let self else { return }
            await self.driver.waitForEventHandlerReturn()
            do {
                try await self.performPendingDriverRestartIfNeeded()
            } catch {
                self.recordDriverMaintenanceFailure(error)
            }
        }
    }

    private func performPendingDriverRestartIfNeeded() async throws {
        guard let request = state.takePendingRestart() else { return }
        await driver.cancelOperations()
        do {
            // `shutdown()` may have queued its own cancellation while this recovery
            // task awaited the earlier drain. The active check and synchronous restart
            // are one lifecycle critical section: either restart wins first and
            // shutdown subsequently retires it, or shutdown wins and no engine can be
            // created after retirement.
            let restarted = try restartDriverIfActive(
                from: request.serialization,
                isFullResync: request.isFullResync)
            if restarted {
                let restartedCheckpoint = try? checkpoint()
                Diagnostics.record(.cloudKitSchedulerTransition(
                    action: .retryRestarted,
                    reason: .retryableFailure,
                    fullResync: request.isFullResync,
                    pendingGenerationCount: restartedCheckpoint?.generations.count ?? 0,
                    unreadyGenerationCount: restartedCheckpoint?.unreadyGenerationCount ?? 0))
            }
        } catch {
            let failure = error as? SyncTransportFailure
                ?? .checkpointUnreadable(
                    detail: "the durable CloudKit scheduler state is incompatible")
            _ = state.recordCallbackFailure(failure)
            throw failure
        }
    }

    @discardableResult
    private func restartDriverIfActive(
        from serialization: Data?,
        isFullResync: Bool
    ) throws -> Bool {
        try lifecycle.restartIfActive {
            // Publish scheduler mode before CKSyncEngine(configuration:) can start an
            // automatic callback. A callback can therefore never inherit the old mode.
            state.prepareSchedulerRestart(
                serialization: serialization,
                isFullResync: isFullResync)
            try driver.restart(from: serialization)
        }
    }

    private func recordDriverMaintenanceFailure(_ error: any Error) {
        let failure = error as? SyncTransportFailure
            ?? .checkpointUnreadable(
                detail: "the durable CloudKit scheduler state is incompatible")
        let outcome = state.recordCallbackFailure(failure)
        if outcome.cancelAfterCallback {
            invalidateTerminalDriverAfterCallback()
        } else if outcome.invalidateDriver {
            driver.invalidate()
        }
        eventContinuation.yield(.changesAvailable)
    }

    private func invalidateTerminalDriverAfterCallback() {
        let shouldInvalidate = terminalInvalidationLock.withLock { () -> Bool in
            guard !terminalDriverInvalidated else { return false }
            terminalDriverInvalidated = true
            return true
        }
        guard shouldInvalidate else { return }
        cancelRetry()
        driver.invalidate()
        scheduleCancellationAfterCallback()
    }

    private func makeFetch(
        _ checkpoint: CloudKitSyncCheckpoint,
        isFullResync: Bool
    ) -> SyncFetch {
        state.noteReply(from: checkpoint)
        let visibleGenerations = Array(
            checkpoint.generations.prefix(while: \.isReadyForCore))
        let records = visibleGenerations.flatMap(\.records)
        let throughSequence = checkpoint.readyThroughSequence
        // Once Core durably returns an inbox cursor, retain that watermark even after
        // its generation is compacted. Returning nil on a no-change fetch would make
        // Core erase the ACK, classify every later round as a full resync, and repeatedly
        // replay the whole remote library.
        let cursor = throughSequence.map {
            CloudKitSyncCursor(
                epoch: checkpoint.epoch,
                throughSequence: $0).syncCursor
        }
        return SyncFetch(
            records: records,
            cursor: cursor,
            cursorKind: cursor == nil ? nil : .cloudKitSyncEngine,
            hasMore: false,
            isFullResync: isFullResync
                || visibleGenerations.contains(where: \.isFullResync),
            accountIdentity: accountIdentity)
    }

    private func settleWake(after generation: UInt64) {
        let stillPending = wakeLock.withLock { wakeGeneration != generation }
        driver.hasPendingUntrackedChanges = stillPending
    }

    private func scheduleRetryIfNeeded(for results: [SyncSubmitResult]) {
        let delays = results.compactMap { result -> TimeInterval? in
            guard case .rejected(let rejection) = result.outcome else { return nil }
            switch rejection {
            case .rateLimited(let retryAfter): return max(0.1, retryAfter)
            case .conflict: return 1
            case .authenticationRequired, .permanent: return nil
            }
        }
        guard let delay = delays.min() else {
            cancelRetry()
            return
        }
        scheduleRetry(after: delay)
    }

    private func scheduleRetry(after delay: TimeInterval) {
        let bounded = min(max(delay.isFinite ? delay : 5, 0.1), pollInterval)
        let generation = retryLock.withLock { () -> UInt64 in
            retryGeneration &+= 1
            retryTask?.cancel()
            retryTask = nil
            return retryGeneration
        }
        let task = Task { [weak self, retrySleeper] in
            do {
                try await retrySleeper(bounded)
                try Task.checkCancellation()
            } catch {
                return
            }
            guard let self else { return }
            self.retryLock.withLock {
                guard self.retryGeneration == generation, !Task.isCancelled else { return }
                self.eventContinuation.yield(.changesAvailable)
            }
        }
        retryLock.withLock {
            guard retryGeneration == generation else {
                task.cancel()
                return
            }
            retryTask = task
        }
    }

    private func cancelRetry() {
        retryLock.withLock {
            retryGeneration &+= 1
            retryTask?.cancel()
            retryTask = nil
        }
    }
}

/// Atomic lifecycle fence around the only driver operation that can construct a new
/// CKSyncEngine. Once stop wins the lock, every delayed recovery task becomes a no-op;
/// if restart wins, stop follows it and retires the engine before shutdown returns.
@available(macOS 15.0, *)
nonisolated final class CloudKitAdapterLifecycleGate: @unchecked Sendable {
    private let lock = NSLock()
    private let active = Atomic(true)

    // Driver construction may synchronously trigger an automatic CKSyncEngine
    // callback. That callback must be able to observe the published lifecycle state
    // without waiting on the restart critical section that is constructing its engine.
    var acceptsEvents: Bool { active.load(ordering: .acquiring) }

    func stop() {
        lock.withLock { active.store(false, ordering: .releasing) }
    }

    @discardableResult
    func restartIfActive(_ restart: () throws -> Void) rethrows -> Bool {
        try performIfActive(restart) != nil
    }

    /// Runs `body` only while the adapter is active; `stop()` waits until it returned.
    func performIfActive<T>(_ body: () throws -> T) rethrows -> T? {
        try lock.withLock {
            guard active.load(ordering: .relaxed) else { return nil }
            return try body()
        }
    }
}

/// Single-flight fresh-zone preparation with a synchronous close/register boundary.
/// Actor isolation alone is insufficient here: an old caller can be scheduled only
/// after shutdown has inspected actor state. Closing under this lock guarantees that
/// such a caller is rejected before its operation can touch CloudKit, while shutdown
/// can drain every preparation that registered first.
nonisolated final class CloudKitSyncDriverPreparation: @unchecked Sendable {
    private enum Registration {
        case completed
        case stopped
        case task(generation: UInt64, Task<Void, Error>)
    }

    private let lock = NSLock()
    private var completed = false
    private var accepting = true
    private var inFlight: Task<Void, Error>?
    private var generation: UInt64 = 0

    func run(
        _ operation: @escaping @Sendable () async throws -> Void
    ) async throws {
        let registration = lock.withLock { () -> Registration in
            guard accepting else { return .stopped }
            if completed { return .completed }
            if let inFlight { return .task(generation: generation, inFlight) }
            generation &+= 1
            let created = Task { try await operation() }
            inFlight = created
            return .task(generation: generation, created)
        }

        switch registration {
        case .completed:
            return
        case .stopped:
            throw CancellationError()
        case .task(let generation, let task):
            try await awaitTask(task, generation: generation)
        }
    }

    func stopAccepting() {
        lock.withLock { accepting = false }
    }

    func waitUntilIdle() async {
        while let snapshot = lock.withLock({ () -> (UInt64, Task<Void, Error>)? in
            inFlight.map { (generation, $0) }
        }) {
            _ = try? await awaitTask(snapshot.1, generation: snapshot.0)
        }
    }

    private func awaitTask(_ task: Task<Void, Error>, generation: UInt64) async throws {
        do {
            try await task.value
            lock.withLock {
                guard self.generation == generation else { return }
                completed = true
                inFlight = nil
            }
        } catch {
            lock.withLock {
                guard self.generation == generation else { return }
                inFlight = nil
            }
            throw error
        }
    }
}

/// Synchronously registers callback maintenance before spawning it, then provides a
/// close-and-drain barrier to shutdown. A plain fire-and-forget Task has a start race:
/// shutdown can finish its own cancellation before that Task ever begins.
nonisolated final class CloudKitAdapterMaintenanceQueue: @unchecked Sendable {
    private let lock = NSLock()
    private var tail: Task<Void, Never>?
    private var activeCount = 0
    private var accepting = true

    func schedule(_ operation: @escaping @Sendable () async -> Void) {
        lock.lock()
        guard accepting else {
            lock.unlock()
            return
        }
        let prior = tail
        activeCount += 1
        // This queue is registered from inside CKSyncEngine's delegate callback. A plain
        // Task inherits CloudKit's private callback task-local marker even if it waits for
        // the handler to return; calling back into CKSyncEngine from that task then traps.
        let task = Task.detached { [self] in
            if let prior { await prior.value }
            await operation()
            finishCurrentTask()
        }
        tail = task
        lock.unlock()
    }

    func stopAccepting() {
        lock.withLock { accepting = false }
    }

    func waitUntilIdle() async {
        while let task = lock.withLock({ tail }) {
            await task.value
        }
    }

    private func finishCurrentTask() {
        lock.withLock {
            activeCount -= 1
            if activeCount == 0 { tail = nil }
        }
    }
}

@available(macOS 15.0, *)
private nonisolated final class CloudKitSyncAdapterEventReceiver: @unchecked Sendable {
    private let lock = NSLock()
    private weak var adapter: CloudKitSyncTransportAdapter?

    func install(_ adapter: CloudKitSyncTransportAdapter) {
        lock.withLock { self.adapter = adapter }
    }

    func consume(_ event: CloudKitSyncDriverEvent) async {
        guard let adapter = lock.withLock({ self.adapter }) else { return }
        await adapter.consumeDriverEvent(event)
    }
}

private nonisolated final class State: @unchecked Sendable {
    struct HandleOutcome {
        var notifyCore = false
        var invalidateDriver = false
        var cancelAfterCallback = false
        var restartAfterCallback = false
        var diagnosticEvent: DiagnosticEvent?
    }

    struct RestartRequest {
        var serialization: Data?
        var isFullResync: Bool
    }

    /// How long a finished CKSyncEngine fetch that delivered records also counts as an
    /// answer to an explicit fetch. It covers the round that fetch itself wakes.
    static let engineAnswerLifetime: TimeInterval = 10

    /// What the scheduler had done when a direct zone request began.
    struct ZoneRequestStart: Equatable {
        var schedulerActivity: UInt64
        var submissionID: UInt64
    }

    private struct FetchStage {
        var activeFetchCount = 1
        var deliveredRecords = false
        var hasDurableStateAfterLatestRecords = false
        var isFullResync: Bool
    }

    private struct PendingInbound {
        var records: [WireRecord] = []
        var physicalDeletionCount = 0
        var isFullResync = false

        var isEmpty: Bool { records.isEmpty && physicalDeletionCount == 0 }
    }

    private struct SubmitLease {
        let id: UInt64
        var records: [WireRecord]
        var results: [UUID: CloudKitSentResult] = [:]
        /// Records a CKSyncEngine send may have carried. Without a result their fate is
        /// unknown, which is different from never having been sent.
        var handedOutIDs: Set<UUID> = []
    }

    private let accountIdentity: SyncAccountIdentity
    private let checkpointStore: CloudKitSyncCheckpointStore
    private let lock = NSRecursiveLock()
    private var terminalFailure: SyncTransportFailure?
    private var operationFailure: SyncTransportFailure?
    private var fetchStage: FetchStage?
    private var pendingInbound = PendingInbound()
    private var manualFetchDepth = 0
    private var submitLease: SubmitLease?
    private var lastSubmissionID: UInt64 = 0
    /// Per record, the generation this device's last answered write was conditioned on.
    /// The server has left it for good, so a page delivering it late is obsolete.
    ///
    /// The same holds for a write that was handed out and never answered: Core has the
    /// value it was conditioned on, and hearing it again would make Core give up the
    /// frozen offer while that write can still commit.
    private var replacedGenerations: [UUID: SyncRecordVersion] = [:]
    /// Per record, the newest generation that reached the inbox incrementally or that
    /// this device's own accepted write created. Memory only: without it records repeat.
    private var knownGenerations: [UUID: SyncRecordVersion] = [:]
    /// Counts everything that could make a concurrent direct answer older or newer than
    /// what CKSyncEngine delivers.
    private var schedulerActivity: UInt64 = 0
    private var zoneRequestActive = false
    private var engineAnsweredAt: Date?
    private var lastReply: (epoch: UUID, throughSequence: UInt64)?
    private var pendingRestart: RestartRequest?
    private var durableSerialization: Data?
    private var schedulerFetchIsFullResync: Bool
    private let now: @Sendable () -> Date

    init(
        accountIdentity: SyncAccountIdentity,
        checkpointStore: CloudKitSyncCheckpointStore,
        durableSerialization: Data?,
        schedulerFetchIsFullResync: Bool,
        now: @escaping @Sendable () -> Date
    ) {
        self.now = now
        self.accountIdentity = accountIdentity
        self.checkpointStore = checkpointStore
        self.durableSerialization = durableSerialization
        self.schedulerFetchIsFullResync = schedulerFetchIsFullResync
    }

    func requireUsable() throws {
        try lock.withLock {
            if let terminalFailure { throw terminalFailure }
        }
    }

    var hasTerminalFailure: Bool {
        lock.withLock { terminalFailure != nil }
    }

    var hasIncompleteFetch: Bool {
        lock.withLock { fetchStage != nil || !pendingInbound.isEmpty }
    }

    func takePendingRestart() -> RestartRequest? {
        lock.withLock {
            defer { pendingRestart = nil }
            return pendingRestart
        }
    }

    func consumeOperationFailure() throws {
        try lock.withLock {
            if let terminalFailure { throw terminalFailure }
            if let failure = operationFailure {
                operationFailure = nil
                throw failure
            }
        }
    }

    func recordCallbackFailure(_ failure: SyncTransportFailure) -> HandleOutcome {
        lock.withLock { recordFailureUnlocked(failure) }
    }

    /// CKSyncEngine's fetch asked the server and finished a moment ago. An empty fetch
    /// is no proof, because it also ends that way without any request.
    var engineAnsweredRecently: Bool {
        lock.withLock {
            guard let engineAnsweredAt else { return false }
            let age = now().timeIntervalSince(engineAnsweredAt)
            return age >= 0 && age <= Self.engineAnswerLifetime
        }
    }

    func noteReply(from checkpoint: CloudKitSyncCheckpoint) {
        guard let throughSequence = checkpoint.readyThroughSequence else { return }
        lock.withLock { lastReply = (checkpoint.epoch, throughSequence) }
    }

    /// False once a reply has already carried everything that is ready.
    func isFirstReply(from checkpoint: CloudKitSyncCheckpoint) -> Bool {
        lock.withLock {
            guard let lastReply, lastReply.epoch == checkpoint.epoch,
                  let throughSequence = checkpoint.readyThroughSequence else { return true }
            return throughSequence > lastReply.throughSequence
        }
    }

    /// Nil while CKSyncEngine is fetching or a submission is open.
    func beginZoneRequest() throws -> ZoneRequestStart? {
        try lock.withLock {
            try requireUsable()
            guard !zoneRequestActive else {
                throw SyncTransportFailure.unreachable(
                    detail: "a CloudKit fetch is already in progress")
            }
            guard fetchStage == nil, pendingInbound.isEmpty, submitLease == nil else {
                return nil
            }
            zoneRequestActive = true
            return ZoneRequestStart(
                schedulerActivity: schedulerActivity, submissionID: lastSubmissionID)
        }
    }

    func endZoneRequest() {
        lock.withLock { zoneRequestActive = false }
    }

    func engineWorked(since start: ZoneRequestStart) -> Bool {
        lock.withLock {
            schedulerActivity != start.schedulerActivity
                || lastSubmissionID != start.submissionID
        }
    }

    /// Returns how many records were stored, or nil when the answer may not be used.
    func storeZoneChanges(
        _ records: [WireRecord],
        token: Data,
        isFullResync: Bool,
        start: ZoneRequestStart
    ) throws -> Int? {
        try lock.withLock {
            try requireUsable()
            guard !engineWorked(since: start) else { return nil }
            let news = records.filter { !isReplaced($0) && !isKnown($0) }
            guard let stored = try checkpointStore.sealZoneChanges(
                records: news,
                token: token,
                isFullResync: isFullResync,
                for: accountIdentity,
                isSameGeneration: CloudKitRecordVersion.isSameGeneration)
            else { return nil }
            if !isFullResync { noteKnown(stored) }
            return stored.count
        }
    }

    func beginManualFetch() {
        lock.withLock { manualFetchDepth += 1 }
    }

    func finishManualFetch() throws {
        try lock.withLock {
            guard manualFetchDepth > 0 else {
                throw SyncTransportFailure.rejected(.permanent(
                    detail: "CloudKit completed an unpaired fetch transaction"))
            }
            manualFetchDepth -= 1
            // State updates are their own durability boundaries. A late update may seal
            // records after the explicit call returns; until then the old serialization
            // guarantees at-least-once redelivery after a crash.
        }
    }

    func abortManualFetch() -> RestartRequest? {
        lock.withLock {
            manualFetchDepth = max(0, manualFetchDepth - 1)
            // Another scheduler-owned fetch may still be alive even if this stage has
            // not delivered records or state yet. Retire the whole scheduler epoch so
            // its later callbacks cannot advance the durable watermark outside a stage.
            let interrupted = fetchStage != nil || !pendingInbound.isEmpty
            let rollback = interrupted ? RestartRequest(
                serialization: durableSerialization,
                isFullResync: schedulerFetchIsFullResync) : nil
            fetchStage = nil
            pendingInbound = PendingInbound()
            return rollback
        }
    }

    /// Called only after the driver has stopped accepting the retired engine's events.
    /// Any uncommitted stage is intentionally discarded so its old-epoch watermark can
    /// neither leak into nor poison the new complete snapshot.
    func retireSchedulerForFullResync() throws {
        try lock.withLock {
            try requireUsable()
            guard manualFetchDepth == 0, submitLease == nil else {
                throw SyncTransportFailure.unreachable(
                    detail: "CloudKit reconciliation overlapped another data-plane operation")
            }
            fetchStage = nil
            pendingInbound = PendingInbound()
            pendingRestart = nil
        }
    }

    /// Must run before a replacement driver constructs an automatically-syncing engine.
    /// That ordering makes the scheduler mode immutable from its first possible callback.
    func prepareSchedulerRestart(serialization: Data?, isFullResync: Bool) {
        lock.withLock {
            durableSerialization = serialization
            schedulerFetchIsFullResync = isFullResync
            fetchStage = nil
            pendingInbound = PendingInbound()
            schedulerActivity &+= 1
            engineAnsweredAt = nil
        }
    }

    func beginSubmit(_ records: [WireRecord]) throws {
        try lock.withLock {
            try requireUsable()
            guard submitLease == nil else {
                throw SyncTransportFailure.unreachable(
                    detail: "a CloudKit submission is already in progress")
            }
            lastSubmissionID &+= 1
            // The following fetch has to show what became of this submission.
            engineAnsweredAt = nil
            submitLease = SubmitLease(id: lastSubmissionID, records: records)
        }
    }

    func abortSubmit() {
        lock.withLock { submitLease = nil }
    }

    func finishSubmit() throws -> [SyncSubmitResult] {
        try lock.withLock {
            try requireUsable()
            guard let lease = submitLease else {
                throw SyncTransportFailure.unreachable(
                    detail: "the CloudKit submission lease disappeared")
            }
            submitLease = nil
            let results = lease.records.map { offered -> SyncSubmitResult in
                // A sent record without its own result may still be committed by an
                // overlapping send. Core must keep that offer frozen: a retryable
                // rejection would let an empty fetch forget it, and the write would then
                // come back looking like another device's edit.
                let unanswered: SyncRejection = lease.handedOutIDs.contains(offered.id)
                    ? .conflict(remote: nil) : .rateLimited(retryAfter: 5)
                guard let result = lease.results[offered.id] else {
                    return SyncSubmitResult(id: offered.id, outcome: .rejected(unanswered))
                }
                switch result {
                case .accepted(let id, let rev, let version)
                    where id == offered.id && rev == offered.rev:
                    return SyncSubmitResult(
                        id: offered.id,
                        outcome: .accepted(rev: rev, recordVersion: version))
                case .rejected(let id, let rejection) where id == offered.id:
                    return SyncSubmitResult(id: offered.id, outcome: .rejected(rejection))
                default:
                    return SyncSubmitResult(id: offered.id, outcome: .rejected(unanswered))
                }
            }
            for (offered, result) in zip(lease.records, results) {
                let isUnanswered = lease.handedOutIDs.contains(offered.id)
                    && lease.results[offered.id] == nil
                if result.provesServerMovedOn || isUnanswered {
                    replacedGenerations[offered.id] = offered.recordVersion
                }
                switch result.outcome {
                case .accepted(_, let version): knownGenerations[offered.id] = version
                // Core waits for exactly this value, so it has to be delivered again.
                case .rejected(.conflict(remote: nil)) where !isUnanswered:
                    knownGenerations[offered.id] = nil
                case .rejected: break
                }
            }
            return results
        }
    }

    private func isReplaced(_ record: WireRecord) -> Bool {
        guard let replaced = replacedGenerations[record.id],
              let version = record.recordVersion else { return false }
        return CloudKitRecordVersion.isSameGeneration(version, replaced)
    }

    func isAllKnown(_ records: [WireRecord]) -> Bool {
        lock.withLock { records.allSatisfy { isReplaced($0) || isKnown($0) } }
    }

    private func isKnown(_ record: WireRecord) -> Bool {
        guard let known = knownGenerations[record.id],
              let version = record.recordVersion else { return false }
        return CloudKitRecordVersion.isSameGeneration(version, known)
    }

    /// The last guard against a stale copy, should CKSyncEngine deliver one outside its
    /// documented event order. A wrong clock could drop a new record here, but only from
    /// CKSyncEngine's page: the direct request reports it again and is never judged by
    /// date.
    private func isOlderThanKnown(_ record: WireRecord) -> Bool {
        guard let known = knownGenerations[record.id],
              let version = record.recordVersion else { return false }
        return CloudKitRecordVersion.isOlder(version, than: known)
    }

    private func noteKnown(_ records: [WireRecord]) {
        for record in records { knownGenerations[record.id] = record.recordVersion }
    }

    func nextBatch(
        scope: CloudKitSyncSendScope,
        limit: Int
    ) -> CloudKitRecordZoneChangeBatch? {
        lock.withLock {
            guard terminalFailure == nil, var lease = submitLease else { return nil }
            let unresolved = lease.records.filter {
                lease.results[$0.id] == nil && scope.contains($0.id)
            }
            guard !unresolved.isEmpty else { return nil }
            let bounded = Array(unresolved.prefix(max(1, limit)))
            lease.handedOutIDs.formUnion(bounded.map(\.id))
            submitLease = lease
            return CloudKitRecordZoneChangeBatch(
                recordsToSave: bounded,
                recordIDsToDelete: [],
                submissionID: lease.id)
        }
    }

    func handle(_ event: CloudKitSyncDriverEvent) throws -> HandleOutcome {
        try lock.withLock {
            try handleUnlocked(event)
        }
    }

    private func handleUnlocked(_ event: CloudKitSyncDriverEvent) throws -> HandleOutcome {
        switch event {
        case .accountChange(.signIn):
            try requireUsable()
            return HandleOutcome()

        case .accountChange(.signOut), .accountChange(.switchAccounts):
            guard terminalFailure == nil else { return HandleOutcome() }
            terminalFailure = .accountChanged
            operationFailure = nil
            fetchStage = nil
            pendingInbound = PendingInbound()
            submitLease = nil
            pendingRestart = nil
            return HandleOutcome(
                notifyCore: true,
                invalidateDriver: true,
                cancelAfterCallback: true)

        case .remoteDataLoss(let reason):
            guard terminalFailure == nil else { return HandleOutcome() }
            terminalFailure = .remoteDataReset(detail: reason.failureDetail)
            operationFailure = nil
            fetchStage = nil
            pendingInbound = PendingInbound()
            submitLease = nil
            pendingRestart = nil
            return HandleOutcome(
                notifyCore: true,
                invalidateDriver: true,
                cancelAfterCallback: true)

        case .operationFailed(let failure):
            return recordFailureUnlocked(failure)

        default:
            try requireUsable()
        }

        switch event {
        case .willFetch:
            schedulerActivity &+= 1
            if var stage = fetchStage {
                stage.activeFetchCount += 1
                stage.isFullResync = stage.isFullResync || schedulerFetchIsFullResync
                fetchStage = stage
            } else {
                fetchStage = FetchStage(
                    hasDurableStateAfterLatestRecords: durableSerialization != nil
                        && pendingInbound.isEmpty,
                    isFullResync: schedulerFetchIsFullResync)
            }
            return observedOutcome(kind: .willFetch)

        case .fetchedRecords(let records, let deletionCount):
            guard deletionCount >= 0 else {
                throw SyncTransportFailure.rejected(.permanent(
                    detail: "CloudKit delivered an invalid physical deletion count"))
            }
            schedulerActivity &+= 1
            if !records.isEmpty { fetchStage?.deliveredRecords = true }
            pendingInbound.records.append(contentsOf: records)
            pendingInbound.physicalDeletionCount += deletionCount
            pendingInbound.isFullResync = pendingInbound.isFullResync
                || fetchStage?.isFullResync == true
                || schedulerFetchIsFullResync
            if !records.isEmpty || deletionCount > 0 {
                fetchStage?.hasDurableStateAfterLatestRecords = false
            }
            // Apple defines stateUpdate, not will/did callbacks, as the durability
            // boundary. Accepting records outside our lifecycle bookkeeping prevents a
            // lifecycle mismatch from turning into silent watermark advancement.
            return observedOutcome(
                kind: .fetchedRecords,
                recordCount: records.count)

        case .stateUpdate(let serialization):
            var sealed = pendingInbound
            let isSnapshot = sealed.isFullResync
            sealed.records.removeAll {
                isReplaced($0) || (!isSnapshot && isOlderThanKnown($0))
            }
            let fetchDepth = fetchStage?.activeFetchCount ?? 0
            let stateUpdateIsFullResync = sealed.isFullResync
                || fetchStage?.isFullResync == true
            let generation = try checkpointStore.sealStateUpdate(
                records: sealed.records,
                physicalDeletionCount: sealed.physicalDeletionCount,
                stateSerialization: serialization,
                isFullResync: sealed.isFullResync,
                for: accountIdentity)
            durableSerialization = serialization
            pendingInbound = PendingInbound()
            if !sealed.isFullResync { noteKnown(sealed.records) }
            var publishedGeneration = false
            if var stage = fetchStage {
                stage.hasDurableStateAfterLatestRecords = true
                fetchStage = stage
                publishedGeneration = try completeFetchIfPossible()
            }
            return observedOutcome(
                kind: .stateUpdate,
                recordCount: sealed.records.count,
                generationSealed: generation != nil,
                notifyCore: publishedGeneration && manualFetchDepth == 0,
                fullResyncOverride: stateUpdateIsFullResync,
                fetchDepthOverride: fetchDepth)

        case .didFetch:
            guard var stage = fetchStage else {
                return observedOutcome(kind: .didFetch)
            }
            guard stage.activeFetchCount > 0 else { return observedOutcome(kind: .didFetch) }
            stage.activeFetchCount -= 1
            let didFetchWasFullResync = stage.isFullResync
            let didFetchDepth = stage.activeFetchCount
            if stage.activeFetchCount == 0, stage.deliveredRecords {
                engineAnsweredAt = now()
            }
            if stage.activeFetchCount == 0,
               !stage.hasDurableStateAfterLatestRecords,
               pendingInbound.isEmpty {
                // CKSyncEngine can complete a genuinely empty fetch without publishing
                // new state. The old watermark remains valid; a nil-origin epoch stays
                // marked in progress and will be retried rather than falsely completed.
                fetchStage = nil
            } else {
                fetchStage = stage
            }
            let completedFullResync = try completeFetchIfPossible()
            return observedOutcome(
                kind: .didFetch,
                notifyCore: completedFullResync && manualFetchDepth == 0,
                fullResyncOverride: didFetchWasFullResync,
                fetchDepthOverride: didFetchDepth)

        case .sentRecords(let results, let submissionID):
            guard var lease = submitLease,
                  submissionID == nil || submissionID == lease.id else {
                return observedOutcome(kind: .sentRecords, recordCount: results.count)
            }
            let offeredIDs = Set(lease.records.map(\.id))
            for result in results where offeredIDs.contains(result.id) {
                lease.results[result.id] = result
            }
            submitLease = lease
            return observedOutcome(kind: .sentRecords, recordCount: results.count)

        case .didSend:
            return observedOutcome(kind: .didSend)

        case .accountChange, .operationFailed, .remoteDataLoss:
            return HandleOutcome()
        }
    }

    private func observedOutcome(
        kind: DiagnosticCloudSyncEventKind,
        recordCount: Int = 0,
        generationSealed: Bool = false,
        notifyCore: Bool = false,
        fullResyncOverride: Bool? = nil,
        fetchDepthOverride: Int? = nil
    ) -> HandleOutcome {
        HandleOutcome(
            notifyCore: notifyCore,
            diagnosticEvent: .cloudKitSyncEvent(
                kind: kind,
                recordCount: recordCount,
                fetchDepth: fetchDepthOverride ?? fetchStage?.activeFetchCount ?? 0,
                submitActive: submitLease != nil,
                fullResync: fullResyncOverride
                    ?? fetchStage?.isFullResync
                    ?? schedulerFetchIsFullResync,
                generationSealed: generationSealed))
    }

    /// Returns true when this boundary published records or completed a full scan.
    private func completeFetchIfPossible() throws -> Bool {
        guard let stage = fetchStage,
              stage.activeFetchCount == 0,
              stage.hasDurableStateAfterLatestRecords,
              pendingInbound.isEmpty else { return false }
        fetchStage = nil
        let completion = try checkpointStore.completeFetch(
            isFullResync: stage.isFullResync,
            for: accountIdentity)
        if completion.completedFullResync {
            schedulerFetchIsFullResync = false
            let generationCounts: (pending: Int, unready: Int)
            switch checkpointStore.load(for: accountIdentity) {
            case .loaded(let checkpoint):
                generationCounts = (
                    checkpoint.generations.count,
                    checkpoint.unreadyGenerationCount)
            default:
                generationCounts = (0, 0)
            }
            Diagnostics.record(.cloudKitSchedulerTransition(
                action: .fullResyncCompleted,
                reason: nil,
                fullResync: true,
                pendingGenerationCount: generationCounts.pending,
                unreadyGenerationCount: generationCounts.unready))
        }
        return completion.readiedGenerationCount > 0
            || completion.completedFullResync
    }

    private func recordFailureUnlocked(_ failure: SyncTransportFailure) -> HandleOutcome {
        guard terminalFailure == nil else { return HandleOutcome() }
        let interruptedFetch = fetchStage != nil || !pendingInbound.isEmpty
        fetchStage = nil
        pendingInbound = PendingInbound()
        switch failure {
        case .accountChanged, .checkpointUnreadable, .remoteDataReset,
             .rejected(.permanent):
            terminalFailure = failure
            operationFailure = nil
            submitLease = nil
            pendingRestart = nil
            return HandleOutcome(
                notifyCore: true,
                invalidateDriver: true,
                cancelAfterCallback: true)
        case .unreachable, .pushUnsupported, .rejected:
            operationFailure = failure
            if interruptedFetch {
                pendingRestart = RestartRequest(
                    serialization: durableSerialization,
                    isFullResync: schedulerFetchIsFullResync)
                return HandleOutcome(
                    notifyCore: true,
                    invalidateDriver: true,
                    restartAfterCallback: manualFetchDepth == 0)
            }
            return HandleOutcome(notifyCore: true)
        }
    }

}
