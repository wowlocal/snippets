package com.khm.snippets.core.icloud

import com.khm.snippets.core.icloud.testing.FakeCloudKit
import com.khm.snippets.core.icloud.testing.FakeCloudKit.Fault
import com.khm.snippets.core.icloud.testing.ICloudFixture
import com.khm.snippets.core.icloud.testing.live
import com.khm.snippets.core.icloud.testing.sealed
import com.khm.snippets.core.icloud.testing.sealerOf
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportEvent
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireFixtures
import com.khm.snippets.core.wire.WireRecord
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What [ICloudTransport] promises beyond the general contract: `docs/spec/05-icloud.md` §5.3 to §5.6 and the table of §4.4. */
class ICloudTransportTest {

    private val library = CloudKitSchema.LIBRARY_ZONE

    private suspend fun SyncTransport.all(since: SyncCursor? = null): Pair<List<WireRecord>, SyncFetch> {
        val records = ArrayList<WireRecord>()
        var page = fetchChanges(since)
        records.addAll(page.records)
        while (page.hasMore) {
            page = fetchChanges(page.cursor)
            records.addAll(page.records)
        }
        return records to page
    }

    private fun name(index: Int) = WireFixtures.id(index).toString()

    private fun accepted(submission: SyncSubmission, index: Int = 0) = assertIs<SyncSubmitOutcome.Accepted>(submission.results[index].outcome)

    private fun rejection(submission: SyncSubmission, index: Int = 0) =
        assertIs<SyncSubmitOutcome.Rejected>(submission.results[index].outcome).rejection

    private suspend fun assertRefused(expected: SyncTransportFailure, block: suspend () -> Unit) =
        assertEquals(expected, assertFailsWith<SyncTransportFailure> { block() })

    private suspend fun assertKeyRefused(block: suspend () -> Unit) = assertRefused(permanent("icloud_key_changed"), block)

    private fun ICloudFixture.writes() = fake.paths().count { it == "records/modify" }

    // What is sent

    @Test fun aCreateCarriesNoTagAnUpdateCarriesItsOwnAndNothingIsForced() = live {
        val transport = phone().transport()
        val created = accepted(transport.submit(listOf(sealed(1)), null))
        transport.submit(listOf(sealed(1, 1, deleted = true).copy(recordVersion = created.recordVersion), sealed(2)), null)
        val bodies = fake.calls.filter { it.path.endsWith("records/modify") }.map { it.body!! }
        val operations = bodies.flatMap { it.getValue("operations").jsonArray }.map { it.jsonObject }
        assertEquals(listOf("create", "update", "create"), operations.map { it.getValue("operationType").jsonPrimitive.content })
        val tags = operations.map { it.getValue("record").jsonObject["recordChangeTag"]?.jsonPrimitive?.content }
        assertEquals(listOf(null, String(created.recordVersion.data), null), tags)
        assertTrue(bodies.all { it.getValue("atomic") == JsonPrimitive(false) }, "the service's default is one transaction")
        assertEquals("""["rev","deleted"]""", bodies.first().getValue("desiredKeys").toString())
    }

    @Test fun batchesKeepTheOrderAndTheLimits() = live {
        val records = (1..450).map { sealed(it) }
        val submission = phone().transport().submit(records, null)
        assertEquals(records.map { it.id }, submission.acceptedIds)
        val sizes = fake.calls.filter { it.path.endsWith("records/modify") }.map { it.body!!.getValue("operations").jsonArray.size }
        assertEquals(listOf(200, 200, 50), sizes)

        // By bytes, and one record twice.
        val large = WireRecord(WireFixtures.id(1), "r", false, ByteArray(700_000))
        fun ids(vararg indexes: Int) = CloudKitLimits.batches(indexes.map { large.copy(id = WireFixtures.id(it)) }).map { it.size }
        assertEquals(listOf(2, 2, 1), ids(1, 2, 3, 4, 5))
        assertEquals(listOf(1, 1), ids(1, 1))
        assertEquals(emptyList(), CloudKitLimits.batches(emptyList()))
    }

    @Test fun aRecordAboveTheLimitIsRefusedHereAndTheOthersGoOut() = live {
        val huge = WireRecord(WireFixtures.id(9), "r", false, ByteArray(CloudKitLimits.MAXIMUM_SENT_BLOB_BYTES + 1))
        val submission = phone().transport().submit(listOf(sealed(1), huge, sealed(2)), null)
        accepted(submission, 0)
        assertEquals(SyncRejection.Permanent("record_too_large"), rejection(submission, 1))
        accepted(submission, 2)
        assertEquals(setOf(name(1), name(2)), fake.recordNames())
    }

    /** If E8 finds that the service takes less per request than Apple devices store per record. */
    @Test fun aRequestThatIsTooLargeIsHalvedUntilTheRecordIsFound() = live {
        fake.maximumRequestBytes = 20_000
        val large = sealed(3, content = "x".repeat(20_000))
        val submission = phone().transport().submit(listOf(sealed(1), sealed(2), large, sealed(4)), null)
        assertEquals(listOf(WireFixtures.id(1), WireFixtures.id(2), WireFixtures.id(4)), submission.acceptedIds)
        assertEquals(SyncRejection.Permanent("record_too_large"), rejection(submission, 2))
    }

    // Refusals of a whole call and of one record

    @Test fun aBusyZoneIsAskedAgainAFewTimes() = live {
        val phone = phone()
        val transport = phone.transport()
        fake.plan(Fault.Refuse(409, "TRY_AGAIN_LATER"), "records/modify", times = 2)
        fake.plan(Fault.Refuse(429, "THROTTLED", retryAfter = 7.0), "records/modify")
        accepted(transport.submit(listOf(sealed(1)), null))
        assertEquals(listOf(1_000L, 2_000L, 7_000L), phone.waits.toList())

        fake.plan(Fault.Refuse(409, "ZONE_BUSY"), "records/modify", times = 4)
        assertRefused(SyncTransportFailure.Rejected(SyncRejection.RateLimited(5.0))) { transport.submit(listOf(sealed(2)), null) }
        // A long wait is the engine's business, not this call's.
        fake.plan(Fault.Refuse(429, "THROTTLED", retryAfter = 90.0), "records/modify")
        assertRefused(SyncTransportFailure.Rejected(SyncRejection.RateLimited(90.0))) { transport.submit(listOf(sealed(2)), null) }
        assertEquals(6, phone.waits.size)
    }

    /** The service says "failed" for a write that it did carry out: the repeated one meets our own value. */
    @Test fun aWriteThatLandedAlthoughItFailedComesBackAsAConflictWithItself() = live {
        fake.plan(Fault.RefuseAfterDoing(500, "INTERNAL_ERROR"), "records/modify")
        val mine = sealed(1)
        val conflict = assertIs<SyncRejection.Conflict>(rejection(phone().transport().submit(listOf(mine), null)))
        assertEquals(mine.copy(recordVersion = conflict.remote!!.recordVersion), conflict.remote)
    }

    @Test fun everyRefusalOfAWholeCallHasItsPlace() = live {
        val phone = phone()
        val transport = phone.transport()
        for ((status, code, expected) in listOf(
            Triple(403, "ACCESS_DENIED", permanent("icloud_blocked")),
            Triple(413, "QUOTA_EXCEEDED", permanent("quota_exceeded")),
            Triple(400, "BAD_REQUEST", permanent("internal_error")),
            Triple(404, "NOT_FOUND", permanent("internal_error")),
            Triple(400, "SOMETHING_NEW", SyncTransportFailure.Unreachable("icloud_unknown_answer")),
            Triple(502, null, SyncTransportFailure.Unreachable("icloud_server_failure")),
            Triple(401, "AUTHENTICATION_FAILED", SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("icloud_sign_in"))),
        )) {
            fake.plan(Fault.Refuse(status, code), "changes/zone")
            assertRefused(expected) { transport.fetchChanges(null) }
        }
        fake.plan(Fault.LostRequest)
        assertEquals("icloud_network_-1005", assertIs<SyncTransportFailure.Unreachable>(assertFailsWith<SyncTransportFailure> { transport.fetchChanges(null) }).detail)
        fake.plan(Fault.Answer("""{"zones":[]}"""))
        assertRefused(SyncTransportFailure.Unreachable("icloud_answer_invalid")) { transport.fetchChanges(null) }

        withTimeout(5_000) { assertEquals(SyncTransportEvent.AuthenticationRequired, transport.events.first()) }
        fake.apiTokenRevoked = true
        assertRefused(permanent("icloud_app_token")) { transport.fetchChanges(null) }
    }

    @Test fun everyRefusalOfOneRecordHasItsPlaceAndTheOthersAreStored() = live {
        val transport = phone().transport()
        for ((index, case) in listOf(
            "ACCESS_DENIED" to SyncRejection.Permanent("forbidden"),
            "QUOTA_EXCEEDED" to SyncRejection.Permanent("quota_exceeded"),
            "BAD_REQUEST" to SyncRejection.Permanent("internal_error"),
            "VALIDATING_REFERENCE_ERROR" to SyncRejection.Permanent("internal_error"),
            "THROTTLED" to SyncRejection.RateLimited(12.0),
            "INTERNAL_ERROR" to SyncRejection.RateLimited(12.0),
            "SOMETHING_NEW" to SyncRejection.RateLimited(12.0),
        ).withIndex()) {
            val (code, expected) = case
            fake.plan(Fault.RefuseRecord(name(index), code, retryAfter = 12.0), "records/modify")
            val submission = transport.submit(listOf(sealed(index), sealed(index + 100)), null)
            assertEquals(expected, rejection(submission, 0), code)
            accepted(submission, 1)
            assertTrue(submission.isPartial)
        }
    }

    @Test fun aRecordTheAnswerForgetsIsLookedUp() = live {
        val transport = phone().transport()
        fake.plan(Fault.ForgetRecord(name(1)), "records/modify")
        val submission = transport.submit(listOf(sealed(1), sealed(2)), null)
        assertEquals(sealed(1).rev, assertIs<SyncRejection.Conflict>(rejection(submission, 0)).remote?.rev)
        accepted(submission, 1)
    }

    @Test fun conflictsAreAnsweredWithTheValueInTheLibrary() = live {
        for (word in listOf("CONFLICT", "EXISTS")) {
            fake.existsCode = word
            val index = word.length
            val theirs = sealed(index, 5)
            writeAsAppleDevice(theirs)
            val conflict = assertIs<SyncRejection.Conflict>(rejection(phone().transport().submit(listOf(sealed(index)), null)))
            assertEquals(theirs.copy(recordVersion = CloudKitGeneration.of(fake.changeTag(name(index))!!)), conflict.remote)
        }
        // A lookup that fails, or that is older than the refusal, says only that there is a conflict.
        val transport = phone().transport()
        val created = accepted(transport.submit(listOf(sealed(1)), null))
        fake.freeze()
        writeAsAppleDevice(sealed(1, 1))
        val stale = sealed(1, 2).copy(recordVersion = created.recordVersion)
        for (fault in listOf(Fault.LostRequest, Fault.Refuse(500, null), Fault.StaleRead)) {
            fake.plan(fault, "records/lookup")
            assertEquals(SyncRejection.Conflict(null), rejection(transport.submit(listOf(stale), null)))
        }
    }

    /** What was answered reaches the engine; what was sent without an answer stays offered; the rest was never sent. */
    @Test fun aCallThatFailsHalfwayReportsWhatIsKnown() = live {
        val records = (1..401).map { sealed(it) }
        fun outcomes(submission: SyncSubmission) =
            listOf(0, 200, 400).map { (submission.results[it].outcome as? SyncSubmitOutcome.Rejected)?.rejection }

        val hold = Fault.Hold().apply { release() }
        fake.plan(hold, "records/modify")
        fake.plan(Fault.LostAnswer, "records/modify")
        fake.strictTokens = false
        assertEquals(listOf(null, SyncRejection.Conflict(null), SyncRejection.RateLimited(5.0)), outcomes(phone().transport().submit(records, null)))
        assertEquals(400, fake.recordNames().size)

        val signedOut = SyncRejection.AuthenticationRequired("icloud_sign_in")
        fake.plan(hold, "records/modify")
        fake.plan(Fault.Refuse(421, "AUTHENTICATION_REQUIRED"), "records/modify")
        val again = (1_001..1_401).map { sealed(it) }
        assertEquals(listOf(null, signedOut, signedOut), outcomes(phone().transport().submit(again, null)))

        // Nothing was answered yet: the call as a whole failed.
        fake.plan(Fault.LostAnswer, "records/modify")
        assertFailsWith<SyncTransportFailure.Unreachable> { phone().transport().submit(listOf(sealed(500)), null) }
    }

    // Places in the feed (§5.3)

    @Test fun aCursorThatExpiredBetweenTwoPagesStartsAMarkedFullRead() = live {
        writeAsAppleDevice(*Array(5) { sealed(it + 1) })
        val transport = phone().transport()
        val (_, last) = transport.all()
        assertFalse(last.isFullResync, "the first read is not a resync")
        assertTrue(last.cursor!!.rawValue.startsWith("ck1:"))

        fake.deleteZone(library)
        fake.createZone(library)
        writeAsAppleDevice(*Array(5) { sealed(it + 1, 1) })
        fake.pageLimit = 2
        val pages = ArrayList<SyncFetch>()
        var cursor = last.cursor
        do pages.add(transport.fetchChanges(cursor).also { cursor = it.cursor }) while (pages.last().hasMore)
        assertEquals(listOf(true, true, true), pages.map { it.isFullResync }, "the engine refuses a mix")
        assertEquals(listOf(true, false, false), pages.map { it.replacesPriorPages })
        assertEquals(listOf("ck1f:", "ck1f:", "ck1:"), pages.map { it.cursor!!.rawValue.substringBefore(':') + ":" })
        assertEquals(5, pages.sumOf { it.records.size })
        assertFalse(transport.fetchChanges(cursor).isFullResync)
        assertEquals(SyncTransportEvent.CursorInvalidated("icloud_cursor_expired"), withTimeout(5_000) { transport.events.first() })
    }

    @Test fun aBadRequestWithoutACursorIsNotRepeated() = live {
        fake.plan(Fault.Refuse(400, "BAD_REQUEST"), "changes/zone", times = 2)
        val transport = phone().transport()
        assertRefused(permanent("internal_error")) { transport.fetchChanges(null) }
        assertRefused(permanent("internal_error")) { transport.fetchChanges(null) }
        assertEquals(2, fake.calls.size)
    }

    /** Every token refused, for ever: the engine follows pages without a limit, so this must end here. */
    @Test fun aServiceThatRefusesEveryCursorIsGivenUp() = live {
        fake.pageLimit = 1
        writeAsAppleDevice(sealed(1), sealed(2))
        val transport = phone().transport()
        suspend fun refusingEveryToken(block: suspend () -> Unit) {
            repeat(20) {
                fake.plan(Fault.Hold().apply { release() }, "changes/zone")   // The one without a token.
                fake.plan(Fault.Refuse(400, "BAD_REQUEST"), "changes/zone")
            }
            withTimeout(10_000) { assertRefused(SyncTransportFailure.Unreachable("icloud_cursor_refused")) { block() } }
        }
        refusingEveryToken {
            var cursor: SyncCursor? = null
            while (true) cursor = transport.fetchChanges(cursor).cursor
        }
        val writes = writes()
        refusingEveryToken { transport.submit(listOf(sealed(3)), null) }
        refusingEveryToken { phone().transport().proveKeyAfterLinking() }
        assertEquals(writes, writes())
    }

    @Test fun aRefusedSignInIsAnnouncedOnce() = live {
        val phone = phone()
        val transport = phone.transport()
        val session = phone.sessions.stored
        phone.client.signOut()
        repeat(3) { runCatching { transport.preflightScope() } }
        phone.sessions.stored = session
        transport.preflightScope()
        phone.client.signOut()
        runCatching { transport.fetchChanges(null) }
        transport.shutdown()
        assertEquals(List(2) { SyncTransportEvent.AuthenticationRequired }, transport.events.toList())
    }

    @Test fun aFeedThatLeadsNowhereEnds() = live {
        writeAsAppleDevice(sealed(1))
        val transport = phone().transport()
        val cursor = transport.fetchChanges(null).cursor!!
        val token = cursor.rawValue.removePrefix("ck1:")
        fake.plan(Fault.Answer("""{"zones":[{"syncToken":"$token","moreComing":true,"records":[]}]}"""))
        assertRefused(SyncTransportFailure.Unreachable("icloud_feed_stuck")) { transport.fetchChanges(cursor) }
    }

    @Test fun pagesThatAreTooLargeForThePhoneAreAskedForInSmallerOnes() = live {
        // 60 records of 200 KB each: 16 MB as one page.
        repeat(60) { fake.put(name(it + 1), FakeCloudKit.fields("r$it", false, ByteArray(200_000) { index -> (index * 31).toByte() })) }
        val (records, _) = phone().transport().all()
        assertEquals(60, records.map { it.id }.toSet().size)
        assertTrue(fake.calls.size <= 15, "${fake.calls.size}")
    }

    @Test fun anUnknownRecordStopsTheFeedAsItDoesOnAppleDevices() = live {
        writeAsAppleDevice(sealed(1))
        val transport = phone().transport()
        val cursor = transport.fetchChanges(null).cursor
        val good = FakeCloudKit.fields("rev", false, byteArrayOf(1))
        for ((name, fields, type) in listOf(
            Triple(name(2), good, "Other"), Triple("link", good, "SnippetRecord"), Triple(name(2).uppercase().replace("0002", "000A"), good, "SnippetRecord"),
            Triple(name(2), good - "rev", "SnippetRecord"), Triple(name(2), good - "blob", "SnippetRecord"),
            Triple(name(2), FakeCloudKit.fields("rev", false, ByteArray(900_001)), "SnippetRecord"),
        )) {
            fake.put(name, fields, type = type)
            assertRefused(permanent("icloud_unknown_record")) { transport.fetchChanges(cursor) }
            fake.deleteZone(library)
            fake.createZone(library)
        }
        // A missing flag is not a deletion.
        fake.put(name(3), good - "deleted")
        assertFalse(transport.fetchChanges(null).records.single().deleted)
    }

    @Test fun aSealedRecordSurvivesTheWebRepresentationBitForBit() = live {
        val transport = phone().transport()
        val records = listOf(sealed(1), sealed(2, deleted = true), WireRecord(WireFixtures.id(3), "ré/\"\\", false, ByteArray(900_000) { it.toByte() }))
        writeAsAppleDevice(*records.toTypedArray())
        val read = transport.fetchChanges(null).records
        assertEquals(records, read.map { it.copy(recordVersion = null) })
        assertEquals(records.map { fake.changeTag(it.id.toString()) }, read.map { String(it.recordVersion!!.data) })
    }

    // Never an older generation than an answered submit (§5.4)

    @Test fun aReadThatLagsBehindAnAnswerIsRepeatedOnceAndThenRefused() = live {
        val stale = SyncTransportFailure.Unreachable("icloud_stale_read")
        writeAsAppleDevice(sealed(1))
        val transport = phone().transport()
        val start = transport.fetchChanges(null)
        suspend fun read(since: SyncCursor?) = transport.fetchChanges(since).records.single()
        fun lag(times: Int) = fake.plan(Fault.StaleRead, "changes/zone", times)

        // The generation the write replaced, in a read from the beginning.
        fake.freeze()
        val first = accepted(transport.submit(listOf(sealed(1, 1).copy(recordVersion = start.records.single().recordVersion)), start.cursor))
        lag(1)
        val before = fake.calls.size
        assertEquals(first.recordVersion, read(null).recordVersion)
        assertEquals(before + 2, fake.calls.size)
        lag(2)
        assertRefused(stale) { transport.fetchChanges(null) }

        // Two writes of our own: every generation before the last is known to be old.
        fake.freeze()
        accepted(transport.submit(listOf(sealed(1, 2).copy(recordVersion = first.recordVersion)), start.cursor))
        lag(2)
        assertRefused(stale) { transport.fetchChanges(start.cursor) }
        assertEquals(sealed(1, 2).rev, read(start.cursor).rev)

        // Another device's newer value is not mistaken for an old one. Once it was delivered, ours is the old one.
        fake.freeze()
        writeAsAppleDevice(sealed(1, 9))
        assertEquals(sealed(1, 9).rev, read(start.cursor).rev)
        lag(2)
        assertRefused(stale) { transport.fetchChanges(start.cursor) }

        // A conflict is an answer too: the library had left the generation the write was built on.
        fake.freeze()
        writeAsAppleDevice(sealed(1, 10))
        val built = sealed(1, 3).copy(recordVersion = first.recordVersion)
        assertIs<SyncRejection.Conflict>(rejection(transport.submit(listOf(built), start.cursor)))
        lag(2)
        assertRefused(stale) { transport.fetchChanges(start.cursor) }
        // A refused read changed nothing.
        assertEquals(sealed(1, 10).rev, read(start.cursor).rev)
    }

    // Data that disappeared (§5.5)

    @Test fun aMissingLibraryIsNeverCreated() = live {
        fake.deleteZone(library)
        val transport = phone().transport()
        assertRefused(permanent("icloud_library_missing")) { transport.fetchChanges(null) }
        assertRefused(permanent("icloud_library_missing")) { transport.submit(listOf(sealed(1)), null) }
        assertEquals(emptySet(), fake.zoneNames())
    }

    @Test fun aLibraryThatWasThereAndIsGoneStopsSync() = live {
        writeAsAppleDevice(sealed(1))
        val transport = phone().transport()
        val cursor = transport.fetchChanges(null).cursor
        fake.deleteZone(library)
        val gone = SyncTransportFailure.RemoteDataReset("icloud_zone_missing")
        assertRefused(gone) { transport.fetchChanges(cursor) }
        assertRefused(gone) { transport.submit(listOf(sealed(2)), cursor) }
        val account = transport.resolveAccountIdentity()
        assertRefused(gone) { transport.resetAfterRemoteDataResetReview(account, null) }
        assertEquals(emptySet(), fake.zoneNames(), "nothing was created")

        // An Apple device has made it again. Then this device may start over with it.
        fake.createZone(library)
        assertRefused(SyncTransportFailure.AccountChanged()) { transport.resetAfterRemoteDataResetReview(SyncAccountIdentity(byteArrayOf(1)), null) }
        transport.resetAfterRemoteDataResetReview(account, null)

        // Gone between the key check and the write.
        fake.createZone(library)
        fake.plan(Fault.Refuse(404, "ZONE_NOT_FOUND"), "records/modify")
        assertRefused(gone) { transport.submit(listOf(sealed(2)), null) }
        assertEquals(0, fake.recordNames().size)
    }

    @Test fun aRecordThatWasRemovedPhysicallyStopsSyncButNotAFirstRead() = live {
        fake.pageLimit = 1
        writeAsAppleDevice(sealed(1), sealed(2), sealed(3))
        val transport = phone().transport()
        val first = transport.fetchChanges(null)
        // In the middle of a first read: this phone never had it.
        fake.removePhysically(name(2))
        val (_, last) = transport.all(first.cursor)

        fake.removePhysically(name(3))
        val removed = SyncTransportFailure.RemoteDataReset("icloud_record_removed")
        assertRefused(removed) { transport.fetchChanges(last.cursor) }
        assertRefused(removed) { transport.submit(listOf(sealed(4)), last.cursor) }
        assertEquals(setOf(name(1)), fake.recordNames(), "nothing was written")
    }

    @Test fun anUpdateOfARecordThatIsGoneIsAConflictAndThenAReset() = live {
        writeAsAppleDevice(sealed(1), sealed(2))
        val transport = phone().transport()
        val start = transport.fetchChanges(null)
        val update = sealed(1, 1).copy(recordVersion = start.records.first().recordVersion)
        fake.removePhysically(name(1))
        val removed = SyncTransportFailure.RemoteDataReset("icloud_record_removed")
        // From the beginning, because a later cursor shows the deletion itself and nothing is sent.
        assertEquals(SyncRejection.Conflict(null), rejection(transport.submit(listOf(update), null)))
        assertRefused(removed) { transport.fetchChanges(start.cursor) }
        // Without a cursor the first read may show it; when it did not, the second says so.
        val other = phone().transport()
        other.submit(listOf(update), null)
        other.fetchChanges(null)
        other.submit(listOf(update), null)
        assertRefused(removed) { other.fetchChanges(null) }
        assertEquals(setOf(name(2)), fake.recordNames())
    }

    // The key (§5.6)

    private val otherKey = sealerOf(0x61)

    @Test fun aPhoneWithTheWrongKeyNeverWrites() = live {
        writeAsAppleDevice(sealed(1), sealed(2))
        val phone = phone()
        val cursor = phone.transport().fetchChanges(null).cursor
        val wrong = phone.transport(otherKey)
        for (at in listOf(null, cursor, SyncCursor("ck1:unknown"), SyncCursor("something else"))) {
            assertKeyRefused { wrong.submit(listOf(sealed(3, sealer = otherKey)), at) }
        }
        assertEquals(0, writes())
        // Reading goes on: the engine keeps what it cannot open aside.
        assertEquals(2, wrong.fetchChanges(null).records.size)
        assertRefused(permanent("icloud_key_mismatch")) { wrong.proveKeyAfterLinking() }
    }

    /** §5.6 as first written forgot this: a poll had already seen the new records and noted them as unreadable. */
    @Test fun aKeyThatChangesElsewhereStopsTheNextWriteEvenAfterItWasNoticed() = live {
        writeAsAppleDevice(sealed(1), sealed(2))
        val phone = phone()
        val transport = phone.transport()
        val cursor = transport.fetchChanges(null).cursor
        accepted(transport.submit(listOf(sealed(3)), cursor))
        val writes = writes()

        // Another device settles on another key and saves every record again.
        writeAsAppleDevice(sealed(1, sealer = otherKey), sealed(2, sealer = otherKey))
        transport.fetchChanges(cursor)
        repeat(2) { assertKeyRefused { transport.submit(listOf(sealed(4)), cursor) } }
        // Also after a restart, and also beside records that still open.
        val restarted = phone.transport()
        restarted.fetchChanges(cursor)
        assertKeyRefused { restarted.submit(listOf(sealed(4)), cursor) }
        writeAsAppleDevice(sealed(5))
        assertKeyRefused { restarted.submit(listOf(sealed(4)), cursor) }
        assertEquals(writes, writes())

        // Linked again: the new key opens the library.
        val linked = phone.transport(otherKey)
        linked.proveKeyAfterLinking()
        accepted(linked.submit(listOf(sealed(4, sealer = otherKey)), cursor))
    }

    @Test fun theKeyIsProvenOnceAfterEveryStartAndThenCostsOneRequest() = live {
        fake.pageLimit = 3
        writeAsAppleDevice(*Array(9) { sealed(it + 1) })
        val phone = phone()
        val cursor = phone.transport().all().second.cursor

        val transport = phone.transport()
        fake.calls.clear()
        transport.submit(listOf(sealed(20)), cursor)
        assertEquals(listOf("changes/zone", "changes/zone", "records/modify"), fake.paths(), "nothing new, so one record of the library")
        fake.calls.clear()
        transport.submit(listOf(sealed(21)), cursor)
        assertEquals(listOf("changes/zone", "records/modify"), fake.paths())
    }

    @Test fun oneDamagedRecordStopsWritesUntilThePhoneIsLinkedAgain() = live {
        writeAsAppleDevice(sealed(1), sealed(2, sealer = otherKey), sealed(3))
        val phone = phone()
        assertKeyRefused { phone.transport().submit(listOf(sealed(4)), null) }

        phone.transport().proveKeyAfterLinking()
        accepted(phone.transport().submit(listOf(sealed(4)), null))
        // The note is about that generation, not about the record.
        val held = fake.changeTag(name(2))!!
        assertEquals("""{"schemaVersion":1,"records":{"${name(2)}":"$held"}}""", File(phone.stateDirectory, "unreadable.json").readText())
        writeAsAppleDevice(sealed(2, 1, sealer = otherKey))
        assertKeyRefused { phone.transport().submit(listOf(sealed(5)), null) }

        // The note is disposable, and a damaged one is none.
        phone.transport().proveKeyAfterLinking()
        File(phone.stateDirectory, "unreadable.json").writeText("{")
        assertKeyRefused { phone.transport().submit(listOf(sealed(5)), null) }
        fake.deleteZone(library)
        fake.createZone(library)
        writeAsAppleDevice(sealed(1))
        phone.transport().proveKeyAfterLinking()
        assertFalse(File(phone.stateDirectory, "unreadable.json").exists())
    }

    @Test fun anEmptyLibraryAcceptsTheFirstRecordAndASealOfTheFutureProvesNothing() = live {
        val phone = phone()
        phone.transport().proveKeyAfterLinking()
        fake.put(name(1), FakeCloudKit.fields("r", false, "v2.AAAA.AAAA".toByteArray()))
        assertRefused(permanent("icloud_unknown_record")) { phone.transport().submit(listOf(sealed(2)), null) }
        writeAsAppleDevice(sealed(3))
        accepted(phone.transport().submit(listOf(sealed(2)), null))
    }

    @Test fun nothingIsWrittenWhenTheKeyCheckGetsNoAnswer() = live {
        val transport = phone().transport()
        for (fault in listOf(Fault.LostRequest, Fault.Refuse(503, null), Fault.Refuse(429, "THROTTLED"))) {
            fake.plan(fault, "changes/zone")
            assertFailsWith<SyncTransportFailure> { transport.submit(listOf(sealed(1)), null) }
        }
        assertEquals(0, writes())
    }

    // Scope and life

    @Test fun anotherAccountIsNoticedBeforeAnythingIsUsed() = live {
        val phone = phone()
        val transport = phone.transport()
        val identity = transport.preflightScope().identity
        assertEquals(0, fake.calls.size, "whose library it is needs no request")
        writeAsAppleDevice(sealed(1))

        // The zone says it belongs to someone else.
        fake.plan(Fault.Answer("""{"zones":[{"zoneID":{"zoneName":"$library","ownerRecordName":"${FakeCloudKit.OTHER_USER}"},"syncToken":"t","records":[]}]}"""))
        assertRefused(SyncTransportFailure.AccountChanged()) { transport.fetchChanges(null) }
        fake.plan(Fault.Answer("""{"zones":[{"zoneID":{"zoneName":"$library","ownerRecordName":"__defaultOwner__"},"syncToken":"t","records":[]}]}"""))
        transport.fetchChanges(null)

        phone.client.signIn(fake.signIn(FakeCloudKit.OTHER_USER))
        assertNotEquals(identity, transport.preflightScope().identity)
        assertRefused(SyncTransportFailure.AccountChanged()) { transport.resetForLocalFullResync(identity, null) }
        phone.client.signOut()
        assertRefused(SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("icloud_sign_in"))) { transport.preflightScope() }
    }

    @Test fun shutdownWaitsForTheExchangeThatIsUnderWay() = live {
        val phone = phone()
        val transport = phone.transport()
        val hold = Fault.Hold()
        fake.plan(hold)
        coroutineScope {
            val read = async(start = CoroutineStart.UNDISPATCHED) { runCatching { transport.fetchChanges(null) } }
            assertTrue(hold.reached.await(10, TimeUnit.SECONDS))
            read.cancel()
            val token = phone.sessions.stored!!.webToken
            val end = async(start = CoroutineStart.UNDISPATCHED) { transport.shutdown() }
            kotlinx.coroutines.delay(100)
            assertFalse(end.isCompleted)
            hold.release()
            end.await()
            assertNotEquals(token, phone.sessions.stored!!.webToken, "the token it brought is stored")
        }
        assertRefused(SyncTransportFailure.Unreachable("icloud_stopped")) { transport.fetchChanges(null) }
        phone.transport().fetchChanges(null)
    }

    @Test fun theProviderIsPacedAsTheDesignSays() = live {
        val transport = phone().transport()
        assertEquals("icloud", transport.identifier)
        assertEquals(60.0, transport.pollInterval)
        assertEquals(listOf(3.0, 15.0, 30.0), transport.roundPacing.run { listOf(localChangeDelay, localChangeMaximumWait, activationRefreshInterval) })
        assertNull(transport.preflightScope().datasetIdentity)
    }
}
