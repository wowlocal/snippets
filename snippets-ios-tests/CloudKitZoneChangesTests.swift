import CloudKit
import XCTest

@testable import Snippets

/// An explicit fetch must reach the server even when no push told CKSyncEngine that
/// anything changed. The fakes model what was measured against real iCloud: CKSyncEngine
/// makes no request while it believes the zone is unchanged, and the zone's change feed
/// returns the current version of every record changed after a token.
@MainActor
final class CloudKitZoneChangesTests: XCTestCase {
    private var rootURL: URL!
    private let account = SyncAccountIdentity(Data(repeating: 0x42, count: 32))
    private let clock = Box(Date(timeIntervalSince1970: 1_000_000))
    private let zone = FakeZone()

    private var checkpointURL: URL { rootURL.appendingPathComponent("cksync-checkpoint.bin") }
    private var tokenURL: URL { rootURL.appendingPathComponent("cksync-zone-token.bin") }

    override func setUpWithError() throws {
        rootURL = FileManager.default.temporaryDirectory.appendingPathComponent(
            "CloudKitZoneChangesTests-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: rootURL, withIntermediateDirectories: true)
    }

    override func tearDownWithError() throws {
        if let rootURL { try? FileManager.default.removeItem(at: rootURL) }
        rootURL = nil
    }

    // MARK: - Missed pushes

    func testChangesWithoutAPushArriveOnTheNextExplicitFetch() async throws {
        let fixture = try establishedAdapter()
        let edited = zone.save(id: 1, "written elsewhere")
        let deleted = zone.save(id: 2, "deleted elsewhere", deleted: true)

        let fetched = try await fixture.adapter.fetchChanges(since: nil)

        XCTAssertEqual(Set(fetched.records.map(\.rev)), [edited.rev, deleted.rev])
        XCTAssertTrue(fetched.records.contains { $0.id == deleted.id && $0.deleted })
        XCTAssertFalse(fetched.isFullResync)
        XCTAssertEqual(fixture.driver.engineRequestCount, 0,
                       "CKSyncEngine knew nothing, so it asked nothing")

        // Only what is newer than the stored token comes next.
        let later = zone.save(id: 3, "later")
        let next = try await fixture.adapter.fetchChanges(since: fetched.cursor)
        XCTAssertEqual(next.records, [later])
    }

    func testEveryIdleFetchIsOneRequestAndWritesNothing() async throws {
        let fixture = try establishedAdapter()
        let before = try files()

        for _ in 0..<3 { _ = try await fixture.adapter.fetchChanges(since: nil) }

        XCTAssertEqual(fixture.driver.zoneRequests.count, 3)
        XCTAssertEqual(try files(), before)
    }

    func testAPushThatJustDeliveredIsNotFollowedByASecondRequest() async throws {
        let fixture = try establishedAdapter()
        let pushed = zone.save(id: 1, "pushed")
        try await fixture.driver.push()

        let fetched = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(fetched.records, [pushed])
        _ = try await fixture.adapter.fetchChanges(since: fetched.cursor)
        XCTAssertEqual(fixture.driver.zoneRequests.count, 0)

        // An empty engine fetch proves nothing, and neither does an old one.
        clock.value += 11
        let repeated = try await fixture.adapter.fetchChanges(since: fetched.cursor)
        XCTAssertEqual(fixture.driver.zoneRequests.count, 1)
        XCTAssertEqual(repeated.records, [], "the same version from both sources is one change")
    }

    func testAnEngineFetchWithoutRecordsIsNoAnswer() async throws {
        let fixture = try establishedAdapter()
        try await fixture.driver.push()
        zone.save(id: 1, "missed")
        let fetched = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(fetched.records.count, 1)
    }

    func testTheEngineMayRepeatWhatTheDirectRequestDelivered() async throws {
        let fixture = try establishedAdapter()
        let core = try makeCore(fixture)
        let id = try core.remoteEdit("one", in: zone)
        _ = await core.engine.sync()
        XCTAssertEqual(core.library.texts, ["one"])

        core.library.edit(id, "two")
        try await fixture.driver.push()
        for _ in 0..<3 { _ = await core.engine.sync(bypassingBackoff: true) }

        XCTAssertEqual(core.library.texts, ["two"], "a repeated version is not a second edit")
        XCTAssertEqual(try core.text(of: zone.current(id)), "two")
    }

    // MARK: - The check between rounds

    func testAnIdleCheckIsOneRequestAndWritesNothing() async throws {
        let fixture = try establishedAdapter()
        let before = try files()
        for _ in 0..<3 {
            let changed = try await fixture.adapter.hasRemoteChanges()
            XCTAssertFalse(changed)
        }
        XCTAssertEqual(fixture.driver.zoneRequests.count, 3)
        XCTAssertEqual(fixture.driver.engineRequestCount, 0)
        XCTAssertEqual(try files(), before)
    }

    func testACheckFindsAMissedChangeAndLeavesItToTheRound() async throws {
        let fixture = try establishedAdapter()
        zone.pageLimit = 2
        let records = (1...5).map { zone.save(id: $0, "missed \($0)") }
        let before = try files()

        let changed = try await fixture.adapter.hasRemoteChanges()
        XCTAssertTrue(changed)
        XCTAssertEqual(fixture.driver.zoneRequests.count, 1, "one page is answer enough")
        XCTAssertEqual(try files(), before)

        let fetched = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(Set(fetched.records.map(\.rev)), Set(records.map(\.rev)))
        let again = try await fixture.adapter.hasRemoteChanges()
        XCTAssertFalse(again)

        // A change that fits into the first page is no different.
        let stored = try files()
        zone.save(id: 1, "missed again")
        let changedAgain = try await fixture.adapter.hasRemoteChanges()
        XCTAssertTrue(changedAgain)
        XCTAssertEqual(try files(), stored)
    }

    /// A push does not move the direct request's token.
    func testWhatAPushBroughtIsDownloadedAtMostOnceMore() async throws {
        let fixture = try establishedAdapter()
        zone.save(id: 1, "pushed")
        try await fixture.driver.push()
        let first = try await fixture.adapter.fetchChanges(since: nil)
        _ = try await fixture.adapter.fetchChanges(since: first.cursor)

        let justAnswered = try await fixture.adapter.hasRemoteChanges()
        XCTAssertFalse(justAnswered)
        XCTAssertEqual(fixture.driver.zoneRequests.count, 0, "CKSyncEngine asked a moment ago")

        clock.value += 300
        for _ in 0..<2 {
            let changed = try await fixture.adapter.hasRemoteChanges()
            XCTAssertFalse(changed, "nothing a round could bring")
        }
        XCTAssertEqual(fixture.driver.zoneRequests.count, 2)
        XCTAssertNotEqual(fixture.driver.zoneRequests[0], fixture.driver.zoneRequests[1])
        XCTAssertTrue(try checkpoint().generations.isEmpty)
    }

    func testACheckLeavesEveryUnclearAnswerToTheRound() async throws {
        let replies: [CloudKitZoneChangesReply] = [
            .tokenExpired, .remoteDataLoss(.zoneDeleted),
            .unusable(.rejected(.permanent(detail: "unusable"))),
        ]
        for reply in replies {
            let fixture = try establishedAdapter()
            let before = try files()
            fixture.driver.scriptedReply = { _ in reply }
            let changed = try await fixture.adapter.hasRemoteChanges()
            XCTAssertTrue(changed)
            XCTAssertEqual(try files(), before)
            XCTAssertEqual(fixture.driver.invalidationCount, 0, "the round draws the consequence")
        }

        let fixture = try establishedAdapter()
        try FileManager.default.removeItem(at: tokenURL)
        let changed = try await fixture.adapter.hasRemoteChanges()
        XCTAssertTrue(changed)
        XCTAssertEqual(fixture.driver.zoneRequests.count, 0, "a check never reads the whole zone")
    }

    func testAFailedCheckKeepsTheServersDelayAndChangesNothing() async throws {
        let fixture = try establishedAdapter()
        let before = try files()
        let limited = SyncTransportFailure.rejected(.rateLimited(retryAfter: 37))
        zone.failure = limited
        await assertThrows(limited) { _ = try await fixture.adapter.hasRemoteChanges() }
        zone.failure = nil
        XCTAssertEqual(try files(), before)
        let changed = try await fixture.adapter.hasRemoteChanges()
        XCTAssertFalse(changed, "the failed request must have released its place")
    }

    func testNoCheckWhileTheEngineIsFetching() async throws {
        let fixture = try establishedAdapter()
        await fixture.driver.deliver(.willFetch)
        zone.save(id: 1, "changed")
        let changed = try await fixture.adapter.hasRemoteChanges()
        XCTAssertFalse(changed, "its own event starts the round")
        XCTAssertEqual(fixture.driver.zoneRequests.count, 0)
    }

    // MARK: - Order

    func testAnAnswerThatOverlapsTheEngineIsDroppedAndAskedAgain() async throws {
        let fixture = try establishedAdapter()
        zone.save(id: 1, "older")
        let zone = zone
        fixture.driver.afterZoneRequest = { [driver = fixture.driver] in
            // The direct answer already holds "older". CKSyncEngine now gets a newer one
            // and delivers it first.
            driver.afterZoneRequest = nil
            zone.save(id: 1, "newer")
            try await driver.push()
        }

        let fetched = try await fixture.adapter.fetchChanges(since: nil)

        XCTAssertEqual(fetched.records.last?.rev, zone.current(1)?.rev)
        XCTAssertFalse(fetched.records.contains { $0.rev.hasSuffix("older") },
                       "an older copy must never follow a newer one into the inbox")
    }

    func testNoDirectRequestWhileTheEngineIsStillFetching() async throws {
        let fixture = try establishedAdapter()
        await fixture.driver.deliver(.willFetch)
        zone.save(id: 1, "changed")

        await assertThrows(SyncTransportFailure.unreachable(
            detail: "CloudKit fetch pages are durable but the fetch boundary is incomplete")) {
            _ = try await fixture.adapter.fetchChanges(since: nil)
        }
        XCTAssertEqual(fixture.driver.zoneRequests.count, 0)
    }

    func testAnOlderEngineCopyCannotReplaceANewerDirectOne() async throws {
        let fixture = try establishedAdapter()
        let older = try serverRecord(tag: "t1", modified: 1_000)
        let newer = try serverRecord(tag: "t2", modified: 2_000)
        zone.put(newer)
        let fetched = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(fetched.records, [newer])

        await fixture.driver.deliverFetch([older], state: "stale-page")
        XCTAssertEqual(try checkpoint().generations.flatMap(\.records), [newer])

        let newest = try serverRecord(tag: "t3", modified: 3_000)
        await fixture.driver.deliverFetch([newest], state: "newer-page")
        XCTAssertEqual(try checkpoint().generations.flatMap(\.records), [newer, newest])
    }

    func testASecondConcurrentRequestIsRefused() async throws {
        let fixture = try establishedAdapter()
        let nested = Box<(any Error)?>(nil)
        fixture.driver.afterZoneRequest = { [adapter = fixture.adapter, driver = fixture.driver] in
            driver.afterZoneRequest = nil
            do { _ = try await adapter.fetchChanges(since: nil) } catch { nested.value = error }
        }
        _ = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(nested.value as? SyncTransportFailure, .unreachable(
            detail: "a CloudKit fetch is already in progress"))
        XCTAssertEqual(fixture.driver.zoneRequests.count, 2,
                       "the refused fetch woke CKSyncEngine, so only the outer one asks again")
    }

    // MARK: - This device's own writes

    func testOneDeviceTypingAloneNeverSeesItsUploadsAgain() async throws {
        let fixture = try establishedAdapter()
        let core = try makeCore(fixture)
        let id = core.library.create("0")
        for step in 0..<5 {
            core.library.edit(id, "\(step)")
            _ = await core.engine.sync()
            XCTAssertTrue(try checkpoint().generations.isEmpty)
            XCTAssertEqual(try core.base().cursor, nil, "an own upload is not a remote change")
        }
        XCTAssertEqual(core.library.texts, ["4"])
        XCTAssertEqual(try core.text(of: zone.current(id)), "4")
        XCTAssertEqual(fixture.driver.zoneRequests.count, 5)
    }

    /// A push does not advance the direct request's token, so after a relaunch the first
    /// request repeats what that push delivered. Repeating it while a write based on it
    /// has no answer yet made Core give up the frozen offer; the write then committed
    /// and the next keystroke became a conflict copy.
    func testAnUnansweredWriteStaysFrozenWhenItsBaseIsRepeated() async throws {
        let beforeRelaunch = try establishedAdapter()
        let old = try makeCore(beforeRelaunch)
        let id = try old.remoteEdit("base", in: zone)
        try await beforeRelaunch.driver.push()
        _ = await old.engine.sync()
        XCTAssertNotNil(try old.base().envelope(id))

        let fixture = try makeAdapter()
        fixture.driver.enginePosition = zone.position
        let core = try makeCore(fixture, relaunching: old)
        fixture.driver.holdsWrites = true
        core.library.edit(id, "typed")
        _ = await core.engine.sync(bypassingBackoff: true)
        XCTAssertEqual(fixture.driver.zoneRequests.count, 1)
        XCTAssertNotNil(try core.journal().entry(id)?.offered)

        fixture.driver.commitHeldWrites()
        core.library.edit(id, "typed more")
        for _ in 0..<4 { _ = await core.engine.sync(bypassingBackoff: true) }

        XCTAssertEqual(core.library.texts, ["typed more"])
        XCTAssertEqual(try core.text(of: zone.current(id)), "typed more")
    }

    func testASubmitAnswerRemovesTheRecordFromAnOlderDirectPage() async throws {
        let fixture = try establishedAdapter()
        let stored = zone.save(id: 1, "stored")
        let other = zone.save(id: 2, "other")
        _ = try await fixture.adapter.fetchChanges(since: nil)

        var offered = stored
        offered.rev = "mine"
        _ = try await fixture.adapter.submit([offered], at: nil)

        XCTAssertEqual(try checkpoint().generations.flatMap(\.records), [other])
    }

    /// Core keeps waiting until it hears the value behind a conflict that carried none.
    func testAConflictWithoutAValueLetsThatValueThroughAgain() async throws {
        let fixture = try establishedAdapter()
        let stored = zone.save(id: 1, "stored")
        try await fixture.driver.push()
        let first = try await fixture.adapter.fetchChanges(since: nil)
        try await fixture.adapter.acknowledgeFetched(through: first.cursor)

        var offered = stored
        offered.recordVersion = SyncRecordVersion(Data("older-base".utf8))
        fixture.driver.answersConflictsWithoutValue = true
        _ = try await fixture.adapter.submit([offered], at: nil)
        let next = try await fixture.adapter.fetchChanges(since: first.cursor)
        XCTAssertEqual(next.records, [stored])
    }

    // MARK: - Acknowledging what Core stored

    // These go through CloudKitTransport, as the app does. An acknowledgement removes
    // records from the encrypted inbox, and the server's token is already past them, so
    // it must come after Core has them on disk.

    func testTheTransportPassesAnAcknowledgementOn() async throws {
        let fixture = try await establishedTransport()
        let stored = zone.save(id: 1, "stored")
        let fetched = try await fixture.transport.fetchChanges(since: nil)
        XCTAssertEqual(try fixture.inbox(), [stored])

        try await fixture.transport.acknowledgeFetched(through: fetched.cursor)

        XCTAssertEqual(try fixture.inbox(), [])
        await fixture.transport.shutdown()
    }

    func testAFinishedRoundEmptiesTheInboxAndLosesNothing() async throws {
        let fixture = try await establishedTransport()
        let core = try makeCore(on: fixture.transport)
        _ = try core.remoteEdit("one", in: zone)
        _ = await core.engine.sync()
        XCTAssertEqual(core.library.texts, ["one"])
        XCTAssertEqual(try fixture.inbox(), [])
        XCTAssertNotNil(try core.base().cursor)

        await fixture.transport.shutdown()
        let relaunched = try await transport(on: fixture.checkpoints)
        let next = try makeCore(on: relaunched.transport, relaunching: core)
        _ = try next.remoteEdit("two", in: zone)
        _ = await next.engine.sync()
        XCTAssertEqual(next.library.texts, ["one", "two"])
        XCTAssertEqual(try relaunched.inbox(), [])
        await relaunched.transport.shutdown()
    }

    /// The process ends at each of the three places between fetching and acknowledging.
    func testACrashBeforeTheAcknowledgementLosesNothing() async throws {
        for place in ["before the library", "before the cursor", "before the acknowledgement"] {
            let failsSealing = Box(false)
            let fixture = try await establishedTransport(failsSealing: failsSealing)
            let core = try makeCore(on: fixture.transport)
            _ = try core.remoteEdit("one", in: zone)
            _ = await core.engine.sync()
            let cursor = try core.base().cursor
            let baseURL = core.directory.appendingPathComponent("base.json")
            let hidden = core.directory.appendingPathComponent("base-hidden.json")

            _ = try core.remoteEdit("two", in: zone)
            switch place {
            case "before the library":
                core.library.onApply = { throw CocoaError(.fileWriteOutOfSpace) }
            case "before the cursor":
                core.library.onApply = {
                    core.library.onRead = {
                        // The fetched value is confirmed, but the cursor cannot be written.
                        core.library.onRead = nil
                        try FileManager.default.moveItem(at: baseURL, to: hidden)
                        try FileManager.default.createDirectory(
                            at: baseURL.appendingPathComponent("in-the-way"),
                            withIntermediateDirectories: true)
                    }
                }
            default:
                core.library.onApply = { failsSealing.value = true }
            }
            _ = await core.engine.sync()
            XCTAssertEqual(try fixture.inbox().count, 1, place)

            core.library.onApply = nil
            core.library.onRead = nil
            failsSealing.value = false
            if FileManager.default.fileExists(atPath: hidden.path) {
                try FileManager.default.removeItem(at: baseURL)
                try FileManager.default.moveItem(at: hidden, to: baseURL)
            }
            let storedCursor = try core.base().cursor
            if place == "before the acknowledgement" {
                XCTAssertNotEqual(storedCursor, cursor, place)
            } else {
                XCTAssertEqual(storedCursor, cursor, place)
            }

            await fixture.transport.shutdown()
            // A process that died has recorded no halt.
            try? FileManager.default.removeItem(
                at: core.directory.appendingPathComponent("state.json"))
            let relaunched = try await transport(on: fixture.checkpoints)
            let next = try makeCore(on: relaunched.transport, relaunching: core)
            _ = await next.engine.sync(bypassingBackoff: true)
            XCTAssertEqual(next.library.texts, ["one", "two"], place)
            XCTAssertEqual(try relaunched.inbox(), [], place)
            await relaunched.transport.shutdown()
        }
    }

    func testACancelledRoundKeepsWhatItFetched() async throws {
        for cancelsWhileApplying in [false, true] {
            let fixture = try await establishedTransport()
            let core = try makeCore(on: fixture.transport)
            let id = try core.remoteEdit("fetched", in: zone)
            let cancel: () -> Void = { withUnsafeCurrentTask { $0?.cancel() } }
            if cancelsWhileApplying {
                core.library.onApply = cancel
            } else {
                core.library.onClassify = cancel
            }
            _ = await Task { await core.engine.sync() }.value
            XCTAssertEqual(try fixture.inbox().map(\.id), [id])
            XCTAssertNil(try? core.base().cursor)

            core.library.onApply = nil
            core.library.onClassify = nil
            _ = await core.engine.sync(bypassingBackoff: true)
            XCTAssertEqual(core.library.texts, ["fetched"])
            XCTAssertEqual(try fixture.inbox(), [])
            await fixture.transport.shutdown()
        }
    }

    /// For example a secure snippet whose vault key has not arrived yet.
    func testARecordCoreCannotUseYetStaysInTheInbox() async throws {
        let fixture = try await establishedTransport()
        let core = try makeCore(on: fixture.transport)
        let id = try core.remoteEdit("waiting", in: zone)
        core.library.defersEverything = true
        for _ in 0..<3 {
            _ = await core.engine.sync(bypassingBackoff: true)
            XCTAssertEqual(try fixture.inbox().map(\.id), [id])
            XCTAssertNil(try core.base().cursor)
        }
        core.library.defersEverything = false
        _ = await core.engine.sync(bypassingBackoff: true)
        XCTAssertEqual(core.library.texts, ["waiting"])
        XCTAssertEqual(try fixture.inbox(), [])
        await fixture.transport.shutdown()
    }

    func testAnUnresolvedConflictHoldsTheWholeInbox() async throws {
        let fixture = try await establishedTransport()
        let core = try makeCore(on: fixture.transport)
        let id = try core.remoteEdit("base", in: zone)
        _ = await core.engine.sync()
        let cursor = try core.base().cursor
        // CKSyncEngine must not bring "base" again, which would answer the conflict.
        fixture.driver.enginePosition = zone.position
        let other = try core.remoteEdit("other", in: zone)
        try await fixture.driver.push()
        zone.put(try WireCodec.seal(
            TypedLibrary.envelope(id, "theirs", at: 5_000), using: PlainSealer()), stamped: true)
        core.library.edit(id, "mine")
        fixture.driver.answersConflictsWithoutValue = true

        // The server refuses "mine" without saying why, and this round's answer is the
        // inbox, which holds only the other record.
        _ = await core.engine.sync(bypassingBackoff: true)
        XCTAssertEqual(try core.base().cursor, cursor)
        XCTAssertEqual(try fixture.inbox().map(\.id), [other])

        fixture.driver.answersConflictsWithoutValue = false
        for _ in 0..<4 { _ = await core.engine.sync(bypassingBackoff: true) }
        XCTAssertTrue(Set(core.library.texts).isSuperset(of: ["mine", "theirs", "other"]))
        XCTAssertEqual(try fixture.inbox(), [])
        await fixture.transport.shutdown()
    }

    func testAnInterruptedFullResyncIsRepeatedFromTheInbox() async throws {
        let fixture = try await establishedTransport()
        let core = try makeCore(on: fixture.transport)
        for text in ["one", "two", "three"] { _ = try core.remoteEdit(text, in: zone) }
        zone.pageLimit = 2
        try FileManager.default.removeItem(at: tokenURL)
        core.library.onApply = { throw CocoaError(.fileWriteOutOfSpace) }
        _ = await core.engine.sync()
        XCTAssertEqual(try fixture.inbox().count, 3)
        XCTAssertTrue(try fixture.checkpoint().generations.contains(where: \.isFullResync))

        core.library.onApply = nil
        await fixture.transport.shutdown()
        let relaunched = try await transport(on: fixture.checkpoints)
        let next = try makeCore(on: relaunched.transport, relaunching: core)
        _ = await next.engine.sync(bypassingBackoff: true)
        XCTAssertEqual(next.library.texts, ["one", "three", "two"])
        XCTAssertEqual(try relaunched.inbox(), [])
        XCTAssertEqual(relaunched.driver.zoneRequests.count, 0, "it was all in the inbox")

        _ = try next.remoteEdit("four", in: zone)
        _ = await next.engine.sync(bypassingBackoff: true)
        XCTAssertEqual(next.library.texts, ["four", "one", "three", "two"])
        await relaunched.transport.shutdown()
    }

    func testAPushDuringTheAcknowledgementIsNotRemovedWithIt() async throws {
        let beforeAccountCheck = Box<(@Sendable () async throws -> Void)?>(nil)
        let fixture = try await establishedTransport(beforeAccountCheck: beforeAccountCheck)
        let core = try makeCore(on: fixture.transport)
        _ = try core.remoteEdit("first", in: zone)
        let late = Box<UUID?>(nil)
        core.library.onApply = { [driver = fixture.driver, zone] in
            late.value = try core.remoteEdit("late", in: zone)
            // The next account check opens the acknowledgement.
            beforeAccountCheck.value = {
                beforeAccountCheck.value = nil
                try await driver.push()
            }
        }
        _ = await core.engine.sync()
        core.library.onApply = nil
        XCTAssertEqual(core.library.texts, ["first"])
        let inbox = try fixture.inbox().map(\.id)
        XCTAssertTrue(inbox.contains(try XCTUnwrap(late.value)))

        _ = await core.engine.sync(bypassingBackoff: true)
        XCTAssertEqual(core.library.texts, ["first", "late"])
        XCTAssertEqual(try fixture.inbox(), [])
        await fixture.transport.shutdown()
    }

    func testAnAcknowledgementOfAReplacedInboxRemovesNothing() async throws {
        let fixture = try await establishedTransport()
        zone.save(id: 1, "old")
        let fetched = try await fixture.transport.fetchChanges(since: nil)
        try fixture.checkpoints.reset(for: fixture.identity, allowsZoneBootstrap: false)
        zone.save(id: 2, "new")
        try await fixture.driver.push()
        let inbox = try fixture.inbox()
        XCTAssertFalse(inbox.isEmpty)

        try await fixture.transport.acknowledgeFetched(through: fetched.cursor)

        XCTAssertEqual(try fixture.inbox(), inbox)
        await fixture.transport.shutdown()
    }

    // MARK: - Durability

    func testInterruptedBeforeAnythingIsStoredFetchesTheSameAgain() async throws {
        let scope = Box<(any Error)?>(SyncTransportFailure.unreachable(detail: "interrupted"))
        let fixture = try establishedAdapter(verifyScope: {
            if let error = scope.value { throw error }
        })
        let changed = zone.save(id: 1, "changed")
        let before = try files()

        await assertThrows(SyncTransportFailure.unreachable(detail: "interrupted")) {
            _ = try await fixture.adapter.fetchChanges(since: nil)
        }
        XCTAssertEqual(try files(), before, "neither records nor token may be stored")

        scope.value = nil
        let retried = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(retried.records, [changed])
    }

    func testInterruptedBetweenRecordsAndTokenOnlyRepeatsThem() async throws {
        let fixture = try establishedAdapter()
        let changed = zone.save(id: 1, "changed")
        let oldToken = try Data(contentsOf: tokenURL)
        let first = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertNotEqual(try Data(contentsOf: tokenURL), oldToken)
        try oldToken.write(to: tokenURL)

        // The new process finds the records in the inbox, without the network.
        let restarted = try makeAdapter()
        let replay = try await restarted.adapter.fetchChanges(since: nil)
        XCTAssertEqual(replay.records, [changed])
        XCTAssertEqual(restarted.driver.zoneRequests.count, 0)

        let repeated = try await restarted.adapter.fetchChanges(since: first.cursor)
        XCTAssertEqual(repeated.records, [changed], "a token that is behind repeats records")
        let idle = try await restarted.adapter.fetchChanges(since: repeated.cursor)
        XCTAssertEqual(idle.records, [])
    }

    func testTheTokenIsStoredOnlyAfterItsRecords() throws {
        _ = try establishedAdapter()
        let changed = zone.save(id: 1, "changed")
        let oldToken = store().zoneChangeToken(for: account)
        let before = try files()
        func seal(failingOn field: String) throws {
            _ = try CloudKitSyncCheckpointStore(
                url: checkpointURL,
                temporaryDirectory: rootURL.appendingPathComponent("Tmp", isDirectory: true),
                cryptor: InterruptedCryptor(base: cryptor, field: field)
            ).sealZoneChanges(
                records: [changed], token: zone.head, isFullResync: false, for: account,
                isSameGeneration: CloudKitRecordVersion.isSameGeneration)
        }

        XCTAssertThrowsError(try seal(failingOn: "\"generations\""))
        XCTAssertEqual(try files(), before)

        // A failed token write is no reason to refuse records that are already durable.
        try seal(failingOn: "\"token\"")
        XCTAssertEqual(try checkpoint().generations.flatMap(\.records), [changed])
        XCTAssertEqual(store().zoneChangeToken(for: account), oldToken)
    }

    func testATokenAheadOfTheCheckpointIsIgnored() async throws {
        let fixture = try establishedAdapter()
        let oldCheckpoint = try Data(contentsOf: checkpointURL)
        let changed = zone.save(id: 1, "changed")
        _ = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertNotNil(store().zoneChangeToken(for: account))
        // The disk kept the token but lost the checkpoint write before it.
        try oldCheckpoint.write(to: checkpointURL)

        XCTAssertNil(store().zoneChangeToken(for: account))
        let restarted = try makeAdapter()
        let recovered = try await restarted.adapter.fetchChanges(since: nil)
        XCTAssertEqual(recovered.records, [changed])
    }

    func testAnUnreadableTokenMeansFromTheBeginning() async throws {
        let changed = zone.save(id: 1, "changed")
        let fixture = try establishedAdapter()
        try Data("damaged".utf8).write(to: tokenURL)
        let fetched = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(fetched.records, [changed])
        XCTAssertEqual(fixture.driver.zoneRequests, [nil])
        XCTAssertTrue(fetched.isFullResync)
    }

    func testPagesBecomeDurableTogether() async throws {
        let fixture = try establishedAdapter()
        zone.pageLimit = 2
        for id in 1...5 { zone.save(id: id, "record \(id)") }
        let before = try files()
        let zone = zone
        fixture.driver.afterZoneRequest = { [driver = fixture.driver] in
            guard driver.zoneRequests.count == 2 else { return }
            zone.failure = SyncTransportFailure.unreachable(detail: "offline")
        }

        await assertThrows(SyncTransportFailure.unreachable(detail: "offline")) {
            _ = try await fixture.adapter.fetchChanges(since: nil)
        }
        XCTAssertEqual(try files(), before, "a partial feed must not look like a complete one")

        zone.failure = nil
        fixture.driver.afterZoneRequest = nil
        let fetched = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(fetched.records.count, 5)
        XCTAssertEqual(try checkpoint().generations.count, 1)
    }

    func testAFeedThatDoesNotAdvanceEndsTheFetch() async throws {
        let fixture = try establishedAdapter()
        fixture.driver.scriptedReply = { token in
            .page(CloudKitZoneChangesPage(
                records: [], token: token ?? Data("same".utf8), moreComing: true))
        }
        await assertThrows(SyncTransportFailure.unreachable(
            detail: "CloudKit's change feed did not advance")) {
            _ = try await fixture.adapter.fetchChanges(since: nil)
        }
    }

    func testRecordsOnThisDeviceDoNotWaitForTheNetwork() async throws {
        _ = try establishedAdapter()
        let sealed = zone.save(id: 1, "sealed")
        _ = try store().appendFetched(
            records: [sealed], physicalDeletionCount: 0,
            stateSerialization: Data("S1".utf8), for: account)
        zone.failure = SyncTransportFailure.unreachable(detail: "offline")
        let fixture = try makeAdapter()

        let first = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(first.records, [sealed])
        XCTAssertEqual(fixture.driver.zoneRequests.count, 0)
        var events = fixture.adapter.events.makeAsyncIterator()
        let event = await events.next()
        guard case .changesAvailable? = event else {
            return XCTFail("the server still has to be asked in a following round")
        }
        await assertThrows(SyncTransportFailure.unreachable(detail: "offline")) {
            _ = try await fixture.adapter.fetchChanges(since: first.cursor)
        }
    }

    func testAnInboxCoreCannotApplyYetDoesNotHideNewerChanges() async throws {
        let fixture = try establishedAdapter()
        let waiting = zone.save(id: 1, "waits for its vault")
        _ = try await fixture.adapter.fetchChanges(since: nil)
        let newer = zone.save(id: 2, "newer")

        // Core presents its old cursor, because it could not finish the first reply.
        let second = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(second.records, [waiting, newer])

        zone.failure = SyncTransportFailure.unreachable(detail: "offline")
        let offline = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(offline.records, [waiting, newer])

        let signedOut = SyncTransportFailure.rejected(.authenticationRequired(detail: "sign in"))
        zone.failure = signedOut
        await assertThrows(signedOut) {
            _ = try await fixture.adapter.fetchChanges(since: nil)
        }
    }

    // MARK: - Tokens and resets

    func testAnExpiredTokenReadsTheWholeZoneAgain() async throws {
        let first = zone.save(id: 1, "first")
        let fixture = try establishedAdapter()
        let second = zone.save(id: 2, "second")
        zone.expireTokens()

        let fetched = try await fixture.adapter.fetchChanges(since: nil)

        XCTAssertEqual(Set(fetched.records.map(\.rev)), [first.rev, second.rev])
        XCTAssertTrue(fetched.isFullResync, "absence from a snapshot must not mean anything")
        XCTAssertEqual(fixture.driver.zoneRequests.count, 2)
        XCTAssertNil(fixture.driver.zoneRequests[1])
        _ = try await fixture.adapter.fetchChanges(since: fetched.cursor)
        XCTAssertNotNil(fixture.driver.zoneRequests[2])
    }

    func testAServerThatRefusesEveryTokenDoesNotLoop() async throws {
        let fixture = try establishedAdapter()
        fixture.driver.scriptedReply = { _ in .tokenExpired }
        await assertThrows(SyncTransportFailure.unreachable(
            detail: "CloudKit kept refusing its own change token")) {
            _ = try await fixture.adapter.fetchChanges(since: nil)
        }
        XCTAssertEqual(fixture.driver.zoneRequests.count, 2)
    }

    func testTheFirstFullScanIsNotDeliveredTwice() async throws {
        let first = zone.save(id: 1, "first")
        let second = zone.save(id: 2, "second")
        try store().reset(for: account, allowsZoneBootstrap: false)
        let fixture = try makeAdapter()
        let fetched = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertTrue(fetched.isFullResync)
        XCTAssertEqual(Set(fetched.records.map(\.rev)), [first.rev, second.rev])
        XCTAssertEqual(fetched.records.count, 2)
        XCTAssertEqual(fixture.driver.zoneRequests, [nil])
        XCTAssertNotNil(store().zoneChangeToken(for: account))
    }

    func testTheDailyFullScanStaysAndKeepsTheToken() async throws {
        let stored = zone.save(id: 1, "stored")
        let fixture = try establishedAdapter()
        try store().stampFullResync(at: clock.value, for: account)
        let token = store().zoneChangeToken(for: account)
        let epoch = try checkpoint().epoch
        clock.value += 24 * 60 * 60

        let fetched = try await fixture.adapter.fetchChanges(since: nil)

        XCTAssertTrue(fetched.isFullResync)
        XCTAssertEqual(fetched.records, [stored])
        XCTAssertNotEqual(try checkpoint().epoch, epoch)
        XCTAssertEqual(store().zoneChangeToken(for: account), token)
        XCTAssertEqual(fixture.driver.zoneRequests.count, 0,
                       "CKSyncEngine has just read everything")
    }

    func testEveryReviewedResetDropsTheToken() throws {
        _ = try establishedAdapter()
        XCTAssertNotNil(store().zoneChangeToken(for: account))
        try store().reset(for: account, allowsZoneBootstrap: true)
        XCTAssertNil(store().zoneChangeToken(for: account))

        _ = try establishedAdapter()
        let other = SyncAccountIdentity(Data(repeating: 0x43, count: 32))
        try store().resetAfterAccountReview(for: other)
        XCTAssertNil(store().zoneChangeToken(for: other))
    }

    // MARK: - Compatibility

    func testACheckpointFromAnOlderAppStartsFromTheBeginning() async throws {
        let changed = zone.save(id: 1, "missed long ago")
        let fixture = try establishedAdapter()
        try FileManager.default.removeItem(at: tokenURL)

        let fetched = try await fixture.adapter.fetchChanges(since: nil)

        XCTAssertEqual(fetched.records, [changed])
        XCTAssertTrue(fetched.isFullResync)
    }

    /// Version 1.4.8 and earlier refuse a checkpoint with any other field or schema and
    /// stop for review. This list is theirs; it must not grow with the current type.
    func testReleasedAppsCanStillReadTheCheckpoint() async throws {
        let fixture = try establishedAdapter()
        zone.save(id: 1, "changed")
        _ = try await fixture.adapter.fetchChanges(since: nil)

        let plaintext = try cryptor.open(Data(contentsOf: checkpointURL))
        let object = try XCTUnwrap(
            JSONSerialization.jsonObject(with: plaintext) as? [String: Any])
        XCTAssertEqual(object["schemaVersion"] as? Int, 3)
        XCTAssertTrue(Set(object.keys).isSubset(of: [
            "schemaVersion", "accountIdentity", "epoch", "serialization", "nextSequence",
            "generations", "requiresFullResync", "fullResyncInProgress",
            "lastFullResyncAt", "allowsZoneBootstrap",
        ]))
        let generation = try XCTUnwrap((object["generations"] as? [[String: Any]])?.first)
        XCTAssertTrue(Set(generation.keys).isSubset(of: [
            "sequence", "serialization", "records", "physicalDeletionCount",
            "isFullResync", "isReadyForCore",
        ]))
        XCTAssertEqual(generation["isReadyForCore"] as? Bool, true)
    }

    func testTheTokenFileIsEncryptedAndPrivate() async throws {
        let fixture = try establishedAdapter()
        zone.save(id: 1, "changed")
        _ = try await fixture.adapter.fetchChanges(since: nil)
        let token = try XCTUnwrap(store().zoneChangeToken(for: account))
        let sealed = try Data(contentsOf: tokenURL)
        XCTAssertNil(sealed.range(of: token))
        XCTAssertNil(sealed.range(of: Data(token.base64EncodedString().utf8)))
        XCTAssertEqual(
            try FileManager.default.attributesOfItem(atPath: tokenURL.path)[.posixPermissions]
                as? Int, 0o600)
        XCTAssertEqual(
            try tokenURL.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup,
            true)
    }

    // MARK: - Failures

    func testTerminalAnswersStopSyncExactlyLikeTheEngine() async throws {
        let refused = SyncTransportFailure.rejected(.permanent(detail: "unmappable"))
        let cases: [(CloudKitZoneChangesReply, CloudKitSyncDriverEvent)] = [
            (.remoteDataLoss(.zoneDeleted), .remoteDataLoss(.zoneDeleted)),
            (.remoteDataLoss(.zonePurged), .remoteDataLoss(.zonePurged)),
            (.remoteDataLoss(.encryptedDataReset), .remoteDataLoss(.encryptedDataReset)),
            (.remoteDataLoss(.physicalRecordDeletion), .remoteDataLoss(.physicalRecordDeletion)),
            (.unusable(refused), .operationFailed(refused)),
        ]
        for (reply, event) in cases {
            let direct = try establishedAdapter()
            let before = try files()
            direct.driver.scriptedReply = { _ in reply }
            let first = await failure { _ = try await direct.adapter.fetchChanges(since: nil) }
            direct.driver.scriptedReply = nil
            let sticky = await failure { _ = try await direct.adapter.fetchChanges(since: nil) }
            XCTAssertEqual(try files(), before)
            XCTAssertGreaterThan(direct.driver.invalidationCount, 0)

            let engine = try makeAdapter()
            await engine.driver.deliver(event)
            let expected = await failure { _ = try await engine.adapter.fetchChanges(since: nil) }

            XCTAssertNotNil(expected)
            XCTAssertEqual(first, expected)
            XCTAssertEqual(sticky, expected)
        }
    }

    func testARateLimitKeepsItsDelayAndChangesNothing() async throws {
        let fixture = try establishedAdapter()
        let changed = zone.save(id: 1, "changed")
        let before = try files()
        let limited = SyncTransportFailure.rejected(.rateLimited(retryAfter: 37))
        zone.failure = limited
        await assertThrows(limited) { _ = try await fixture.adapter.fetchChanges(since: nil) }
        XCTAssertEqual(try files(), before)
        XCTAssertEqual(fixture.driver.invalidationCount, 0)
        zone.failure = nil
        let fetched = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(fetched.records, [changed])
    }

    func testCancellationDiscardsTheAnswer() async throws {
        let fixture = try establishedAdapter()
        let changed = zone.save(id: 1, "changed")
        let before = try files()
        fixture.driver.afterZoneRequest = {
            withUnsafeCurrentTask { $0?.cancel() }
        }
        let task = Task { try await fixture.adapter.fetchChanges(since: nil) }
        let result = await task.result
        XCTAssertThrowsError(try result.get()) { XCTAssertTrue($0 is CancellationError) }
        XCTAssertEqual(try files(), before)

        fixture.driver.afterZoneRequest = nil
        let fetched = try await fixture.adapter.fetchChanges(since: nil)
        XCTAssertEqual(fetched.records, [changed])
    }

    func testAnAnswerAfterShutdownIsNotStored() async throws {
        let fixture = try establishedAdapter()
        zone.save(id: 1, "changed")
        let before = try files()
        fixture.driver.afterZoneRequest = { [adapter = fixture.adapter] in
            await adapter.shutdown()
        }
        await assertThrows(SyncTransportFailure.unreachable(
            detail: "the CloudKit transport has stopped")) {
            _ = try await fixture.adapter.fetchChanges(since: nil)
        }
        XCTAssertEqual(try files(), before)
    }

    /// The direct request reads whichever account is signed in when it runs, so its
    /// answer must never be filed under the account the round began with.
    func testAnAccountSwitchDuringTheRequestStoresNothing() async throws {
        let user = Box(CKRecord.ID(recordName: "user-a"))
        let checkpoints = store()
        let driver = Box<FakeZoneDriver?>(nil)
        let zone = zone
        let transport = CloudKitTransport(
            accountStatusProvider: { .available },
            userRecordIDProvider: { user.value },
            environmentProvider: { .production },
            checkpointStore: checkpoints,
            driverProvider: { serialization, _ in
                let created = FakeZoneDriver(zone: zone, stateSerialization: serialization)
                created.afterZoneRequest = {
                    user.value = CKRecord.ID(recordName: "user-b")
                }
                driver.value = created
                return created
            })
        let resolved = try await transport.resolveAccountIdentity()
        let identity = try XCTUnwrap(resolved)
        try checkpoints.reset(for: identity, allowsZoneBootstrap: false)
        try checkpoints.seedStateSerializationForTesting(Data("S0".utf8), for: identity)
        zone.save(id: 1, "belongs to user b")

        await assertThrows(SyncTransportFailure.accountChanged) {
            _ = try await transport.fetchChanges(since: nil)
        }

        XCTAssertEqual(driver.value?.zoneRequests.count, 1)
        guard case .loaded(let kept) = checkpoints.load(for: identity) else {
            return XCTFail("the first account's checkpoint must survive")
        }
        XCTAssertTrue(kept.generations.isEmpty)
        XCTAssertNil(checkpoints.zoneChangeToken(for: identity))
        await transport.shutdown()
    }

    // MARK: - What CloudKit answers

    private let zoneID = CKRecordZone.ID(
        zoneName: CloudKitSchema.zoneName, ownerName: CKCurrentUserDefaultName)

    func testAPageIsUsedOnlyWhenEveryRecordIsValid() throws {
        let good = try ckRecord(tag: "t1", modified: 1_000)
        let token = Data("token".utf8)
        func reply(
            _ records: [CKRecord.ID: Result<CKRecord, any Error>], deletions: Bool = false
        ) throws -> CloudKitZoneChangesReply {
            try CloudKitZoneChanges.reply(
                records: records, hasPhysicalDeletions: deletions,
                token: token, moreComing: true, zoneID: zoneID)
        }

        XCTAssertEqual(try reply([good.recordID: .success(good)]), .page(
            CloudKitZoneChangesPage(
                records: [try CloudKitRecordMapping.makeWireRecord(from: good)],
                token: token, moreComing: true)))
        XCTAssertEqual(
            try reply([good.recordID: .success(good)], deletions: true),
            .remoteDataLoss(.physicalRecordDeletion))

        let foreign = CKRecord.ID(
            recordName: UUID().uuidString.lowercased(),
            zoneID: CKRecordZone.ID(zoneName: "Other", ownerName: CKCurrentUserDefaultName))
        XCTAssertEqual(
            try reply([foreign: .success(good)]),
            .unusable(.rejected(.permanent(
                detail: "CloudKit returned records outside the snippet zone"))))

        let unmappable = CKRecord(recordType: "Other", recordID: good.recordID)
        XCTAssertEqual(
            try reply([unmappable.recordID: .success(unmappable)]),
            .unusable(.rejected(.permanent(
                detail: "CloudKit returned a snippet record this build cannot map"))))

        XCTAssertThrowsError(try reply([
            good.recordID: .failure(CKError(.networkFailure)),
        ]))
    }

    func testErrorsKeepTheEnginesMapping() throws {
        func reply(_ code: CKError.Code, _ info: [String: Any] = [:]) throws
            -> CloudKitZoneChangesReply {
            try CloudKitZoneChanges.reply(
                for: CKError(code, userInfo: info), zoneID: zoneID)
        }
        XCTAssertEqual(try reply(.changeTokenExpired), .tokenExpired)
        XCTAssertEqual(try reply(.zoneNotFound), .remoteDataLoss(.zoneDeleted))
        XCTAssertEqual(try reply(.userDeletedZone), .remoteDataLoss(.zonePurged))
        XCTAssertEqual(
            try reply(.zoneNotFound, [CKErrorUserDidResetEncryptedDataKey: true]),
            .remoteDataLoss(.encryptedDataReset))
        let nested = CKError(.zoneNotFound)
        XCTAssertEqual(
            try reply(.partialFailure, [CKPartialErrorsByItemIDKey: [zoneID: nested]]),
            .remoteDataLoss(.zoneDeleted))

        for (code, info) in [
            (CKError.Code.networkUnavailable, [:]),
            (.requestRateLimited, [CKErrorRetryAfterKey: 37]),
            (.zoneBusy, [:]), (.notAuthenticated, [:]), (.missingEntitlement, [:]),
            (.operationCancelled, [:]),
        ] as [(CKError.Code, [String: Any])] {
            let expected = CloudKitErrorMapping.failure(for: CKError(code, userInfo: info))
            XCTAssertThrowsError(try reply(code, info)) {
                XCTAssertEqual($0 as? SyncTransportFailure, expected)
            }
        }
    }

    func testCancellingTheDriverEndsItsRequest() async throws {
        let slot = CloudKitZoneRequestSlot()
        let started = Box(false)
        let request = Task {
            try await slot.run {
                started.value = true
                try await Task.sleep(nanoseconds: 60 * 1_000_000_000)
                return .tokenExpired
            }
        }
        while !started.value { await Task.yield() }
        await slot.cancelAndWait()
        let result = await request.result
        XCTAssertThrowsError(try result.get())
    }

    // MARK: - Fixtures

    private struct Fixture {
        let driver: FakeZoneDriver
        let adapter: CloudKitSyncTransportAdapter
    }

    private var cryptor: TestCloudKitSyncCheckpointCryptor { .init(seed: 0xD7) }

    private func store() -> CloudKitSyncCheckpointStore {
        CloudKitSyncCheckpointStore(
            url: checkpointURL,
            temporaryDirectory: rootURL.appendingPathComponent("Tmp", isDirectory: true),
            cryptor: cryptor)
    }

    private func checkpoint() throws -> CloudKitSyncCheckpoint {
        guard case .loaded(let checkpoint) = store().load(for: account) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        return checkpoint
    }

    private func files() throws -> [Data] {
        [try Data(contentsOf: checkpointURL), try Data(contentsOf: tokenURL)]
    }

    private func makeAdapter(
        verifyScope: @escaping @Sendable () async throws -> Void = {}
    ) throws -> Fixture {
        var state: Data?
        if case .loaded(let checkpoint) = store().load(for: account) {
            state = checkpoint.serialization
        }
        let driver = FakeZoneDriver(zone: zone, stateSerialization: state)
        let adapter = try CloudKitSyncTransportAdapter(
            accountIdentity: account,
            checkpointStore: store(),
            driver: driver,
            now: { [clock] in clock.value },
            verifyScope: verifyScope)
        return Fixture(driver: driver, adapter: adapter)
    }

    /// Both CKSyncEngine and the direct request have seen everything saved so far.
    private func establishedAdapter(
        verifyScope: @escaping @Sendable () async throws -> Void = {}
    ) throws -> Fixture {
        try store().reset(for: account, allowsZoneBootstrap: false)
        try store().seedStateSerializationForTesting(Data("S0".utf8), for: account)
        let stored = try store().sealZoneChanges(
            records: [], token: zone.head, isFullResync: false, for: account,
            isSameGeneration: CloudKitRecordVersion.isSameGeneration)
        XCTAssertEqual(stored, [])
        let fixture = try makeAdapter(verifyScope: verifyScope)
        fixture.driver.enginePosition = zone.position
        return fixture
    }

    private struct TransportFixture {
        let transport: CloudKitTransport
        let checkpoints: CloudKitSyncCheckpointStore
        let identity: SyncAccountIdentity
        private let created: Box<FakeZoneDriver?>

        init(
            _ transport: CloudKitTransport, _ checkpoints: CloudKitSyncCheckpointStore,
            _ identity: SyncAccountIdentity, _ created: Box<FakeZoneDriver?>
        ) {
            (self.transport, self.checkpoints) = (transport, checkpoints)
            (self.identity, self.created) = (identity, created)
        }

        /// Exists once the transport has fetched.
        var driver: FakeZoneDriver { created.value! }

        func checkpoint() throws -> CloudKitSyncCheckpoint {
            guard case .loaded(let checkpoint) = checkpoints.load(for: identity) else {
                throw CocoaError(.fileReadCorruptFile)
            }
            return checkpoint
        }

        func inbox() throws -> [WireRecord] { try checkpoint().generations.flatMap(\.records) }
    }

    /// The transport of one app launch.
    private func transport(
        on checkpoints: CloudKitSyncCheckpointStore,
        beforeAccountCheck: Box<(@Sendable () async throws -> Void)?> = Box(nil)
    ) async throws -> TransportFixture {
        let created = Box<FakeZoneDriver?>(nil)
        let position = zone.position
        let transport = CloudKitTransport(
            accountStatusProvider: { .available },
            userRecordIDProvider: {
                try await beforeAccountCheck.value?()
                return CKRecord.ID(recordName: "user-a")
            },
            environmentProvider: { .production },
            checkpointStore: checkpoints,
            driverProvider: { [zone] serialization, _ in
                let driver = FakeZoneDriver(zone: zone, stateSerialization: serialization)
                driver.enginePosition = position
                created.value = driver
                return driver
            })
        let resolved = try await transport.resolveAccountIdentity()
        return TransportFixture(transport, checkpoints, try XCTUnwrap(resolved), created)
    }

    /// Both CKSyncEngine and the direct request have seen everything saved so far.
    private func establishedTransport(
        failsSealing: Box<Bool> = Box(false),
        beforeAccountCheck: Box<(@Sendable () async throws -> Void)?> = Box(nil)
    ) async throws -> TransportFixture {
        let checkpoints = CloudKitSyncCheckpointStore(
            url: checkpointURL,
            temporaryDirectory: rootURL.appendingPathComponent("Tmp", isDirectory: true),
            cryptor: SwitchedCryptor(base: cryptor, fails: failsSealing))
        let fixture = try await transport(
            on: checkpoints, beforeAccountCheck: beforeAccountCheck)
        try checkpoints.reset(for: fixture.identity, allowsZoneBootstrap: false)
        try checkpoints.seedStateSerializationForTesting(Data("S0".utf8), for: fixture.identity)
        _ = try checkpoints.sealZoneChanges(
            records: [], token: zone.head, isFullResync: false, for: fixture.identity,
            isSameGeneration: CloudKitRecordVersion.isSameGeneration)
        _ = try await fixture.transport.fetchChanges(since: nil)
        return fixture
    }

    private func failure(_ body: () async throws -> Void) async -> SyncTransportFailure? {
        do { try await body(); return nil } catch { return error as? SyncTransportFailure }
    }

    private func assertThrows(
        _ expected: SyncTransportFailure,
        file: StaticString = #filePath, line: UInt = #line,
        _ body: () async throws -> Void
    ) async {
        let actual = await failure(body)
        XCTAssertEqual(actual, expected, file: file, line: line)
    }

    /// A record as a server returns it. Only the SDK can set these fields, so the test is
    /// skipped if a future SDK stores them elsewhere.
    private func ckRecord(tag: String, modified: TimeInterval) throws -> CKRecord {
        let record = CKRecord(
            recordType: CloudKitSchema.recordType,
            recordID: CloudKitRecordMapping.recordID(for: FakeZone.id(1), in: zoneID))
        record[CloudKitSchema.Field.rev] = "rev-\(tag)" as CKRecordValue
        record[CloudKitSchema.Field.deleted] = false as CKRecordValue
        record[CloudKitSchema.Field.blob] = Data("blob".utf8) as CKRecordValue
        for (name, value) in [
            ("_etag", tag as NSString),
            ("_modificationDate", NSDate(timeIntervalSince1970: modified)),
        ] as [(String, AnyObject)] {
            guard let ivar = class_getInstanceVariable(CKRecord.self, name) else {
                throw XCTSkip("this CloudKit runtime has no \(name)")
            }
            object_setIvar(record, ivar, value)
        }
        guard record.recordChangeTag == tag,
              record.modificationDate == Date(timeIntervalSince1970: modified) else {
            throw XCTSkip("this CloudKit runtime did not keep the test fields")
        }
        return record
    }

    private func serverRecord(tag: String, modified: TimeInterval) throws -> WireRecord {
        try CloudKitRecordMapping.makeWireRecord(from: ckRecord(tag: tag, modified: modified))
    }

    // MARK: Core

    private func makeCore(_ fixture: Fixture, relaunching old: Core? = nil) throws -> Core {
        try makeCore(on: fixture.adapter, relaunching: old)
    }

    private func makeCore(
        on transport: any SyncTransport, relaunching old: Core? = nil
    ) throws -> Core {
        let directory = old?.directory
            ?? rootURL.appendingPathComponent("Core-\(UUID().uuidString)")
        let temporary = directory.appendingPathComponent("Tmp")
        try FileManager.default.createDirectory(at: temporary, withIntermediateDirectories: true)
        let library = old?.library ?? TypedLibrary()
        let engine = SyncEngine(
            transport: transport,
            library: library,
            sealer: PlainSealer(),
            device: "device01",
            baseURL: directory.appendingPathComponent("base.json"),
            journalURL: directory.appendingPathComponent("journal.json"),
            stateURL: directory.appendingPathComponent("state.json"),
            lockURL: directory.appendingPathComponent("library.lock"),
            temporaryDirectory: temporary,
            stateLockTimeout: 1)
        return Core(engine: engine, library: library, directory: directory)
    }

    @MainActor
    private struct Core {
        let engine: SyncEngine
        let library: TypedLibrary
        let directory: URL

        func base() throws -> SyncBase {
            guard case .loaded(let base) = SyncBaseFile.load(
                from: directory.appendingPathComponent("base.json"))
            else { throw CocoaError(.fileReadCorruptFile) }
            return base
        }

        func journal() throws -> SyncJournal {
            guard case .loaded(let journal) = SyncJournalFile.load(
                from: directory.appendingPathComponent("journal.json"))
            else { throw CocoaError(.fileReadCorruptFile) }
            return journal
        }

        /// Another device creates a snippet.
        func remoteEdit(_ text: String, in zone: FakeZone) throws -> UUID {
            let envelope = TypedLibrary.envelope(UUID(), text, at: 1)
            zone.put(try WireCodec.seal(envelope, using: PlainSealer()), stamped: true)
            return envelope.id
        }

        func text(of record: WireRecord?) throws -> String? {
            try record.flatMap {
                try WireCodec.open($0, using: PlainSealer()).fields.map {
                    String(decoding: $0.content, as: UTF8.self)
                }
            }
        }
    }
}

private nonisolated final class Box<Value>: @unchecked Sendable {
    private let lock = NSLock()
    private var stored: Value
    init(_ value: Value) { stored = value }
    var value: Value {
        get { lock.withLock { stored } }
        set { lock.withLock { stored = newValue } }
    }
}

/// The server's side: one zone with conditional writes and a change feed.
private nonisolated final class FakeZone: @unchecked Sendable {
    private let lock = NSRecursiveLock()
    private var records: [UUID: (record: WireRecord, position: Int)] = [:]
    private var count = 0
    private var oldestValid = 0
    private var limit = Int.max
    private var error: (any Error)?

    var position: Int { lock.withLock { count } }
    var head: Data { token(position) }
    var pageLimit: Int {
        get { lock.withLock { limit } }
        set { lock.withLock { limit = newValue } }
    }
    var failure: (any Error)? {
        get { lock.withLock { error } }
        set { lock.withLock { error = newValue } }
    }

    static func id(_ number: Int) -> UUID {
        UUID(uuidString: String(format: "00000000-0000-4000-8000-%012d", number))!
    }

    private func token(_ position: Int) -> Data { Data("position-\(position)".utf8) }

    @discardableResult
    func save(id: Int, _ text: String, deleted: Bool = false) -> WireRecord {
        put(WireRecord(
            id: Self.id(id), rev: "rev-\(text)", deleted: deleted,
            blob: Data(text.utf8), recordVersion: nil), stamped: true)
    }

    @discardableResult
    func put(_ record: WireRecord, stamped: Bool = false) -> WireRecord {
        lock.withLock {
            count += 1
            var saved = record
            if stamped { saved.recordVersion = SyncRecordVersion(Data("server-\(count)".utf8)) }
            records[record.id] = (saved, count)
            return saved
        }
    }

    func current(_ id: UUID) -> WireRecord? { lock.withLock { records[id]?.record } }
    func current(_ id: Int) -> WireRecord? { current(Self.id(id)) }

    func write(_ record: WireRecord) -> CloudKitSentResult {
        lock.withLock {
            if let current = records[record.id]?.record,
               current.recordVersion != record.recordVersion {
                return .rejected(id: record.id, rejection: .conflict(remote: current))
            }
            let saved = put(record, stamped: true)
            return .accepted(id: saved.id, rev: saved.rev, recordVersion: saved.recordVersion!)
        }
    }

    func expireTokens() { lock.withLock { oldestValid = count + 1 } }

    func changes(after position: Int) -> [WireRecord] {
        lock.withLock {
            records.values.filter { $0.position > position }
                .sorted { $0.position < $1.position }.map(\.record)
        }
    }

    func reply(since token: Data?) throws -> CloudKitZoneChangesReply {
        try lock.withLock {
            if let error { throw error }
            var start = 0
            if let token {
                let text = String(decoding: token, as: UTF8.self)
                start = Int(text.dropFirst("position-".count))!
                if start < oldestValid { return .tokenExpired }
            } else {
                oldestValid = 0
            }
            let all = records.values.filter { $0.position > start }
                .sorted { $0.position < $1.position }
            let page = Array(all.prefix(limit))
            let more = page.count < all.count
            return .page(CloudKitZoneChangesPage(
                records: page.map(\.record),
                token: self.token(more ? page.last!.position : count),
                moreComing: more))
        }
    }
}

/// CKSyncEngine as measured: with saved state it asks nothing until a push arrives.
private nonisolated final class FakeZoneDriver: CloudKitSyncDriving, @unchecked Sendable {
    typealias Provider = @Sendable (CloudKitSyncSendScope, Int) async
        -> CloudKitRecordZoneChangeBatch?
    typealias Handler = @Sendable (CloudKitSyncDriverEvent) async -> Void

    let automaticallySync = true
    let events = AsyncStream<CloudKitSyncDriverEvent> { _ in }
    private let zone: FakeZone
    private let lock = NSRecursiveLock()
    private var provider: Provider?
    private var handler: Handler?
    private var isAttached = true
    private var pending = false
    private var requests: [Data?] = []
    private var held: [WireRecord] = []
    private var rescans = false
    private var _enginePosition = 0
    private var _engineRequestCount = 0
    private var _invalidationCount = 0
    private var _holdsWrites = false
    private var _answersConflictsWithoutValue = false
    private var _afterZoneRequest: (@Sendable () async throws -> Void)?
    private var _scriptedReply: (@Sendable (Data?) -> CloudKitZoneChangesReply)?

    init(zone: FakeZone, stateSerialization: Data?) {
        self.zone = zone
        rescans = stateSerialization == nil
    }

    private func read<T>(_ path: KeyPath<FakeZoneDriver, T>) -> T {
        lock.withLock { self[keyPath: path] }
    }

    var hasPendingUntrackedChanges: Bool {
        get { read(\.pending) }
        set { lock.withLock { pending = newValue } }
    }
    var zoneRequests: [Data?] { read(\.requests) }
    var engineRequestCount: Int { read(\._engineRequestCount) }
    var invalidationCount: Int { read(\._invalidationCount) }
    var enginePosition: Int {
        get { read(\._enginePosition) }
        set { lock.withLock { _enginePosition = newValue } }
    }
    var holdsWrites: Bool {
        get { read(\._holdsWrites) }
        set { lock.withLock { _holdsWrites = newValue } }
    }
    var answersConflictsWithoutValue: Bool {
        get { read(\._answersConflictsWithoutValue) }
        set { lock.withLock { _answersConflictsWithoutValue = newValue } }
    }
    var afterZoneRequest: (@Sendable () async throws -> Void)? {
        get { read(\._afterZoneRequest) }
        set { lock.withLock { _afterZoneRequest = newValue } }
    }
    var scriptedReply: (@Sendable (Data?) -> CloudKitZoneChangesReply)? {
        get { read(\._scriptedReply) }
        set { lock.withLock { _scriptedReply = newValue } }
    }

    func prepareForFirstFetch() async throws {}
    func start() throws {}

    func restart(from stateSerialization: Data?) throws {
        lock.withLock {
            isAttached = true
            if stateSerialization == nil {
                _enginePosition = 0
                rescans = true
            }
        }
    }

    func invalidate() {
        lock.withLock {
            isAttached = false
            _invalidationCount += 1
        }
    }

    func cancelOperations() async {}

    func installBatchProvider(
        _ provider: nonisolated(nonsending) @escaping @Sendable (
            CloudKitSyncSendScope, Int
        ) async -> CloudKitRecordZoneChangeBatch?
    ) {
        lock.withLock { self.provider = provider }
    }

    func installEventHandler(
        _ handler: nonisolated(nonsending) @escaping @Sendable (
            CloudKitSyncDriverEvent
        ) async -> Void
    ) {
        lock.withLock { self.handler = handler }
    }

    func deliver(_ event: CloudKitSyncDriverEvent) async {
        guard let handler = lock.withLock({ isAttached ? handler : nil }) else { return }
        await handler(event)
    }

    func deliverFetch(_ records: [WireRecord], state: String) async {
        await deliver(.willFetch)
        await deliver(.fetchedRecords(records, physicalDeletionCount: 0))
        await deliver(.stateUpdate(Data(state.utf8)))
        await deliver(.didFetch)
    }

    /// A push arrives and CKSyncEngine fetches by itself.
    func push() async throws {
        let (position, records) = lock.withLock { () -> (Int, [WireRecord]) in
            _engineRequestCount += 1
            let records = zone.changes(after: _enginePosition)
            _enginePosition = zone.position
            rescans = false
            return (_enginePosition, records)
        }
        if records.isEmpty {
            await deliver(.willFetch)
            await deliver(.stateUpdate(Data("S-\(position)".utf8)))
            await deliver(.didFetch)
        } else {
            await deliverFetch(records, state: "S-\(position)")
        }
    }

    func fetchChanges() async throws {
        // Without saved state it scans the whole zone; otherwise it knows of no change.
        if lock.withLock({ rescans }) { return try await push() }
        await deliver(.willFetch)
        await deliver(.didFetch)
    }

    func sendChanges() async throws {
        let provider = lock.withLock { self.provider }
        guard let provider, let batch = await provider(.all, .max) else { return }
        if holdsWrites {
            lock.withLock { held.append(contentsOf: batch.recordsToSave) }
            return
        }
        let results = batch.recordsToSave.map { record -> CloudKitSentResult in
            let result = zone.write(record)
            guard answersConflictsWithoutValue,
                  case .rejected(let id, .conflict) = result else { return result }
            return .rejected(id: id, rejection: .conflict(remote: nil))
        }
        await deliver(.sentRecords(results, submissionID: batch.submissionID))
        await deliver(.didSend)
    }

    func commitHeldWrites() {
        lock.withLock {
            for record in held { _ = zone.write(record) }
            held.removeAll()
            _holdsWrites = false
        }
    }

    func requestZoneChanges(since token: Data?) async throws -> CloudKitZoneChangesReply {
        lock.withLock { requests.append(token) }
        if let scriptedReply { return scriptedReply(token) }
        let reply = try zone.reply(since: token)
        try await afterZoneRequest?()
        return reply
    }
}

/// Fails while writing the one file whose content has `field`.
private nonisolated struct InterruptedCryptor: CloudKitSyncCheckpointCrypting {
    let base: TestCloudKitSyncCheckpointCryptor
    let field: String

    func seal(_ plaintext: Data) throws -> Data {
        guard plaintext.range(of: Data(field.utf8)) == nil else {
            throw CocoaError(.fileWriteOutOfSpace)
        }
        return try base.seal(plaintext)
    }

    func open(_ sealed: Data) throws -> Data { try base.open(sealed) }
}

private nonisolated struct SwitchedCryptor: CloudKitSyncCheckpointCrypting {
    let base: TestCloudKitSyncCheckpointCryptor
    let fails: Box<Bool>

    func seal(_ plaintext: Data) throws -> Data {
        guard !fails.value else { throw CocoaError(.fileWriteOutOfSpace) }
        return try base.seal(plaintext)
    }

    func open(_ sealed: Data) throws -> Data { try base.open(sealed) }
}

private nonisolated struct PlainSealer: SyncBlobSealing {
    func seal(_ plaintext: Data, for identity: WireIdentity) throws -> Data { plaintext }
    func open(_ ciphertext: Data, for identity: WireIdentity) throws -> Data { ciphertext }
}

@MainActor
private final class TypedLibrary: SyncLibraryAccess {
    private var envelopes: [UUID: SyncEnvelope] = [:]
    private var time: UInt64 = 1_000
    var defersEverything = false
    /// Run where a round may be interrupted.
    var onRead: (() throws -> Void)?
    var onClassify: (() -> Void)?
    var onApply: (() throws -> Void)?

    var texts: [String] {
        envelopes.values.compactMap { $0.fields.map { String(decoding: $0.content, as: UTF8.self) } }
            .sorted()
    }

    static func envelope(_ id: UUID, _ text: String, at time: UInt64) -> SyncEnvelope {
        SyncEnvelope(
            id: id,
            hlc: HLC(wallMs: time, counter: 0, device: "device01"),
            origin: "device01",
            secure: false,
            deleted: false,
            fields: SyncEnvelope.Fields(
                name: "snippet", keyword: "", content: Data(text.utf8), tags: [],
                isEnabled: true, isPinned: false,
                createdAt: Date(timeIntervalSince1970: 1),
                updatedAt: Date(timeIntervalSince1970: Double(time) / 1_000)))
    }

    func create(_ text: String) -> UUID {
        let id = UUID()
        edit(id, text)
        return id
    }

    func edit(_ id: UUID, _ text: String) {
        time += 1_000
        envelopes[id] = Self.envelope(id, text, at: time)
    }

    func currentEnvelopes(agreedBase: SyncBase) throws -> [UUID: SyncEnvelope] {
        try onRead?()
        return envelopes
    }

    func classifyRemote(_ incoming: [SyncEnvelope]) -> RemoteClassification {
        onClassify?()
        return RemoteClassification(
            applicable: defersEverything ? [] : incoming,
            deferredIDs: defersEverything ? incoming.map(\.id) : [],
            incompatibleVaultIDs: [])
    }

    func applyRemote(_ incoming: [SyncEnvelope]) throws -> ApplyOutcome {
        try onApply?()
        for envelope in incoming { envelopes[envelope.id] = envelope.deleted ? nil : envelope }
        return ApplyOutcome(changedIDs: incoming.map(\.id))
    }

    func liveIDs() -> Set<UUID> { Set(envelopes.keys) }
}
