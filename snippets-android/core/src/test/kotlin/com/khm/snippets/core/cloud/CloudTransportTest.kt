package com.khm.snippets.core.cloud

import com.khm.snippets.core.cloud.testing.CloudPhone
import com.khm.snippets.core.cloud.testing.CloudRecords.sealed
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.FakeCloudServer.Fault
import com.khm.snippets.core.cloud.testing.FixedAccess
import com.khm.snippets.core.cloud.testing.cloudTest
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireRecord
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `SnippetsCloudTransportTests.swift`, and what the contract and the engine ask for besides. */
class CloudTransportTest {
    private suspend fun failure(about: String? = null, block: suspend () -> Unit): SyncTransportFailure = assertFailsWith<SyncTransportFailure>(about) { block() }

    private fun JsonObject.with(vararg changes: Pair<String, kotlinx.serialization.json.JsonElement>) = JsonObject(this + changes)
    private fun JsonObject.withScope(vararg changes: Pair<String, String>): JsonObject =
        with("scope" to getValue("scope").jsonObject.with(*changes.map { it.first to JsonPrimitive(it.second) }.toTypedArray()))

    // Ported

    @Test fun configurationRequiresHTTPSAndBoundedCredentials() {
        for (text in listOf("http://sync.example", "https://user@sync.example", "https://sync.example/?a=1", "sync.example")) assertNull(CloudOrigin.of(text), text)
    }

    @Test fun fetchMapsOpaqueRecordAndBindsEveryResponseToScope() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        val sent = WireRecord(UUID.randomUUID(), "opaque-rev", false, "ciphertext".toByteArray())
        val version = assertIs<SyncSubmitOutcome.Accepted>(transport.submit(listOf(sent), null).results.single().outcome).recordVersion

        val identity = transport.resolveAccountIdentity()
        val fetch = transport.fetchChanges(null)
        assertEquals(identity, fetch.accountIdentity)
        assertTrue(fetch.isFullResync)
        assertFalse(fetch.hasMore)
        assertEquals(sent.copy(recordVersion = version), fetch.records.single())
        assertTrue(fake.calls.all { it.token == phone.access.token && phone.access.token !in it.path && it.query.values.none(phone.access.token::equals) })
    }

    @Test fun requestUsesFreshCredentialProviderWithoutPersistingItInConfiguration() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val access = FixedAccess(phone.access.token)
        val transport = phone.transport(access)
        transport.preflightScope()
        access.token = fake.accessToken(phone.account)
        transport.preflightScope()
        assertEquals(listOf<String?>(phone.access.token, access.token), fake.calls.map { it.token })
        assertFalse(access.token in "$transport ${phone.address}")
    }

    @Test fun authenticationFailureRefreshesAndRetriesExactlyOnce() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val first = phone.access.token
        fake.expireAccessTokens()
        phone.transport().preflightScope()
        assertEquals(listOf(null, first), phone.access.asked.toList())
        assertEquals(listOf(401, 200), fake.calls.map { it.status })

        val stale = FixedAccess("sn_a_stale")
        assertEquals(
            SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("authentication_required")),
            failure { phone.transport(stale).preflightScope() },
        )
        assertEquals(2, stale.asked.size)
        assertEquals(4, fake.calls.size)
    }

    @Test fun scopedResponseFromReplacementServerRequiresAccountReview() = cloudTest { fake ->
        val transport = CloudPhone(fake).transport()
        fake.instanceNow = UUID.randomUUID()
        assertIs<SyncTransportFailure.AccountChanged>(failure { transport.resolveAccountIdentity() })
    }

    @Test fun createEncodesRequiredExpectedVersionAsExplicitNull() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val record = sealed(1)
        assertEquals(listOf(record.id), phone.transport().submit(listOf(record), null).acceptedIds)
        val item = fake.calls.single { it.operation == "POST batch" }.body!!.getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonNull, item.getValue("expectedRecordVersion"))
        assertEquals(JsonPrimitive(record.id.toString()), item.getValue("record").jsonObject["id"])
    }

    @Test fun successfulSubmitAdoptsAtomicFeedRotationForLaterChunks() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val feeds = ArrayList<String>()
        // The first batch is stored and the server tidies up in the same transaction.
        fake.rewrite = { operation, answer ->
            if (operation != "POST batch" || feeds.isNotEmpty()) answer else {
                fake.rotateFeed(phone.library)
                feeds.add("rotated")
                val scope = JsonObject(answer.getValue("scope").jsonObject + ("feedEpoch" to JsonPrimitive(feedOf(fake, phone))))
                answer.with("scope" to scope)
            }
        }
        val submission = phone.transport().submit((0 until 11).map { sealed(it) }, SyncCursor("old-feed-cursor"))
        assertEquals(11, submission.acceptedIds.size)
        assertEquals(listOf(200, 200), fake.calls.filter { it.operation == "POST batch" }.map { it.status })
        assertEquals(SyncCursor("old-feed-cursor"), submission.cursor)
    }

    private fun feedOf(fake: FakeCloudServer, phone: CloudPhone): String = fake.feed(phone.library).toString()

    // The feed

    @Test fun aRotatedFeedStartsOverAndSaysThatThePagesBeforeAreWorthless() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        transport.submit((0 until 5).map { sealed(it) }, null)
        val cursor = transport.fetchChanges(null).cursor
        val before = transport.preflightScope()
        fake.rotateFeed(phone.library)

        val fetch = transport.fetchChanges(cursor)
        assertTrue(fetch.isFullResync && fetch.replacesPriorPages)
        assertEquals(5, fetch.records.size)
        assertEquals(before.identity, fetch.accountIdentity)
        assertEquals(before.datasetIdentity, fetch.datasetIdentity)
        val next = transport.fetchChanges(fetch.cursor)
        assertFalse(next.isFullResync || next.replacesPriorPages)
    }

    /** Refused before anything was stored, so it is asked for once more with the new feed. */
    @Test fun aFeedRotatedBeforeASubmitIsAdoptedAndTheBatchSentAgain() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        transport.preflightScope()
        fake.rotateFeed(phone.library)
        assertEquals(1, transport.submit(listOf(sealed(1)), null).acceptedIds.size)
        assertEquals(listOf("GET space", "POST batch", "GET space", "POST batch"), fake.operations())
        assertEquals(1, fake.recordCount(phone.library))
    }

    @Test fun aFeedThatNeverHoldsStillIsLeftToTheNextRound() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        transport.preflightScope()
        fake.plan(Fault.Before { fake.rotateFeed(phone.library) }, "POST batch", times = 2)
        assertEquals(SyncTransportFailure.Unreachable("cursor_invalid"), failure { transport.submit(listOf(sealed(1)), null) })
        assertEquals(0, fake.recordCount(phone.library))
        assertEquals(2, fake.count("POST batch"))
    }

    @Test fun aPageThatIsNotTheWholeLibraryIsNotTakenForIt() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        fake.rewrite = { operation, answer -> if (operation == "GET changes") answer.with("fullSnapshot" to JsonPrimitive(false)) else answer }
        assertEquals(permanent("incomplete_full_snapshot"), failure { transport.fetchChanges(null) })
    }

    /** Without this the engine would ask for the same page for ever. */
    @Test fun aPageThatLeadsToItselfEndsTheRound() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        val cursor = transport.fetchChanges(null).cursor
        fake.rewrite = { operation, answer -> if (operation == "GET changes") answer.with("hasMore" to JsonPrimitive(true)) else answer }
        assertEquals(SyncTransportFailure.Unreachable("feed_stuck"), failure { transport.fetchChanges(cursor) })
    }

    /** A circle of pages, and pages without anything on them. */
    @Test fun aReadingThatGoesNowhereEnds() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        suspend fun pages(cursorOf: (Int, String) -> String): Int {
            val transport = phone.transport()
            var asked = 0
            fake.rewrite = { operation, answer ->
                if (operation != "GET changes") answer else {
                    val cursor = cursorOf(++asked, answer.getValue("cursor").jsonPrimitive.content)
                    answer.with("hasMore" to JsonPrimitive(true), "cursor" to JsonPrimitive(cursor))
                }
            }
            var cursor: SyncCursor? = null
            assertEquals(SyncTransportFailure.Unreachable("feed_stuck"), failure { while (true) cursor = transport.fetchChanges(cursor).cursor })
            return asked
        }
        // The last word of a cursor that is not in a snapshot means nothing to the server.
        assertEquals(4, pages { page, cursor -> cursor.substringBeforeLast('.') + ".${page % 3}" })
        assertEquals(11, pages { page, cursor -> cursor.substringBeforeLast('.') + ".$page" })
        // Places the server does not know: every page starts over.
        assertTrue(pages { page, _ -> "page-$page" } < 10)
    }

    @Test fun aFeedThatChangesDuringTheAnswerIsNotTaken() = cloudTest { fake ->
        val transport = CloudPhone(fake).transport()
        transport.preflightScope()
        fake.rewrite = { operation, answer -> if (operation == "GET changes") answer.withScope("feedEpoch" to UUID.randomUUID().toString()) else answer }
        assertEquals(SyncTransportFailure.Unreachable("feed_changed_during_response"), failure { transport.fetchChanges(null) })
    }

    /** Many pages are no reason to stop while they bring something. */
    @Test fun aLongFeedIsReadToItsEnd() = cloudTest { fake ->
        val transport = CloudPhone(fake).transport()
        transport.submit((0 until 60).map { sealed(it) }, null)
        fake.pageLimit = 1
        var cursor: SyncCursor? = null
        var read = 0
        do {
            val page = transport.fetchChanges(cursor)
            cursor = page.cursor
            read += page.records.size
        } while (page.hasMore)
        assertEquals(60, read)
    }

    // Scope

    @Test fun anotherMembershipOrDataSetStopsEveryOperationUntilItWasReviewed() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        val first = transport.preflightScope()
        fake.rebind(phone.library, phone.account)
        val second = transport.preflightScope()
        assertNotEquals(first.identity, second.identity)
        assertIs<SyncTransportFailure.AccountChanged>(failure { transport.fetchChanges(null) })
        assertEquals(permanent("forbidden"), failure { transport.submit(listOf(sealed(1)), null) })
        assertEquals(0, fake.recordCount(phone.library))
        assertIs<SyncTransportFailure.AccountChanged>(failure { transport.resetAfterAccountReview(first.identity, first.datasetIdentity) })
        transport.resetAfterAccountReview(second.identity, second.datasetIdentity)
        assertEquals(1, transport.submit(listOf(sealed(1)), null).acceptedIds.size)

        fake.rotateDataset(phone.library)
        assertEquals(SyncTransportFailure.RemoteDataReset("dataset_reset"), failure { transport.submit(listOf(sealed(2)), null) })
        assertEquals(SyncTransportFailure.RemoteDataReset("dataset_reset"), failure { transport.fetchChanges(null) })
        val third = transport.preflightScope()
        assertEquals(second.identity, third.identity)
        assertIs<SyncTransportFailure.RemoteDataReset>(failure { transport.resetAfterRemoteDataResetReview(second.identity, second.datasetIdentity) })
        transport.resetAfterRemoteDataResetReview(third.identity, third.datasetIdentity)
        assertEquals(1, transport.fetchChanges(null).records.size)
    }

    @Test fun aReplacedServerIsAnotherAccountAlsoWhereItOnlyRefuses() = cloudTest { fake ->
        val transport = CloudPhone(fake).transport()
        transport.preflightScope()
        fake.instanceNow = UUID.randomUUID()
        assertIs<SyncTransportFailure.AccountChanged>(failure { transport.submit(listOf(sealed(1)), null) })
        assertIs<SyncTransportFailure.AccountChanged>(failure { transport.fetchChanges(null) })
    }

    @Test fun anAnswerForAnotherLibraryIsIgnored() = cloudTest { fake ->
        val transport = CloudPhone(fake).transport()
        fake.rewrite = { _, answer -> answer.withScope("spaceId" to UUID.randomUUID().toString()) }
        assertEquals(SyncTransportFailure.Unreachable("invalid_scope_response"), failure { transport.preflightScope() })
    }

    // Records

    @Test fun everyOutcomeOfABatchIsReportedForItsRecord() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        transport.submit(listOf(sealed(1)), null)
        val held = transport.fetchChanges(null).records.single()

        fake.plan(Fault.RefuseRecord(sealed(3).id, "rate_limited", 7), "POST batch")
        val gone = sealed(4).copy(recordVersion = held.recordVersion)
        val results = transport.submit(listOf(sealed(1, 1), sealed(2), sealed(3), gone), null).results
        assertEquals(SyncRejection.Conflict(held), assertIs<SyncSubmitOutcome.Rejected>(results[0].outcome).rejection)
        assertIs<SyncSubmitOutcome.Accepted>(results[1].outcome)
        assertEquals(SyncRejection.RateLimited(7.0), assertIs<SyncSubmitOutcome.Rejected>(results[2].outcome).rejection)
        assertEquals(SyncRejection.Conflict(null), assertIs<SyncSubmitOutcome.Rejected>(results[3].outcome).rejection)

        for ((word, expected) in listOf(
            "payload_too_large" to SyncRejection.Permanent("payload_too_large"),
            "authentication_required" to SyncRejection.AuthenticationRequired("authentication_required"),
            "a word nobody knows" to SyncRejection.Permanent("record_rejected"),
        )) {
            fake.plan(Fault.RefuseRecord(sealed(5).id, word), "POST batch")
            assertEquals(expected, assertIs<SyncSubmitOutcome.Rejected>(transport.submit(listOf(sealed(5)), null).results.single().outcome).rejection)
        }
    }

    @Test fun aBatchThatCannotBeSentIsRefusedHere() = cloudTest { fake ->
        val transport = CloudPhone(fake).transport()
        assertEquals(permanent("invalid_batch_size"), failure { transport.submit(emptyList(), null) })
        val large = WireRecord(UUID.randomUUID(), "r", false, ByteArray(CloudTransport.MAXIMUM_BLOB_BYTES + 1))
        assertEquals(permanent("record_too_large"), failure { transport.submit(listOf(large), null) })
        assertEquals(permanent("record_too_large"), failure { transport.submit(listOf(sealed(1).copy(rev = "r".repeat(257))), null) })
        assertEquals(emptyList(), fake.operations())
    }

    /** The engine hands over everything it has at once. What one message may hold is not its business. */
    @Test fun aSubmissionOfAnySizeIsSentInMessagesOfTen() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val records = (0 until 127).map { sealed(it) }
        val submission = phone.transport().submit(records, null)
        assertEquals(records.map { it.id }, submission.results.map { it.id })
        assertEquals(127, submission.acceptedIds.size)
        assertEquals(List(12) { 10 } + 7, fake.calls.filter { it.operation == "POST batch" }.map { it.body!!.getValue("items").jsonArray.size })
    }

    /** What is stored is stored: were it not reported, the next round would conflict with itself. */
    @Test fun aRequestThatFailsPutsOffOnlyItselfAndWhatFollows() = cloudTest { fake ->
        for ((fault, expected) in listOf(
            Fault.LostRequest to SyncRejection.RateLimited(5.0),
            Fault.LostAnswer to SyncRejection.RateLimited(5.0),
            Fault.Answer(200, "{}") to SyncRejection.RateLimited(5.0),
            Fault.Refuse(429, "rate_limited", 40) to SyncRejection.RateLimited(40.0),
            Fault.Refuse(401, "reauthentication_required") to SyncRejection.AuthenticationRequired("reauthentication_required"),
            Fault.Refuse(409, "dataset_reset") to SyncRejection.RateLimited(5.0),
        )) {
            val phone = CloudPhone(fake)
            fake.plan(Fault.Before {}, "POST batch", times = 2)
            fake.plan(fault, "POST batch")
            val before = fake.count("POST batch")
            val submission = phone.transport().submit((0 until 45).map { sealed(it) }, null)
            assertEquals((0 until 20).map { sealed(it).id }.toSet(), submission.acceptedIds.toSet())
            assertEquals(setOf<Any>(expected), submission.results.drop(20).map { assertIs<SyncSubmitOutcome.Rejected>(it.outcome).rejection }.toSet(), "$expected")
            assertEquals(45, submission.results.size)
            assertEquals(3, fake.count("POST batch") - before, "nothing is asked again at once")
        }
    }

    @Test fun anAnswerWithAnotherNumberOfOutcomesIsNotTaken() = cloudTest { fake ->
        val transport = CloudPhone(fake).transport()
        for (change in listOf<(JsonArray) -> List<kotlinx.serialization.json.JsonElement>>({ it + it.last() }, { it.dropLast(1) })) {
            fake.rewrite = { operation, answer -> if (operation == "POST batch") answer.with("outcomes" to JsonArray(change(answer.getValue("outcomes").jsonArray))) else answer }
            assertEquals(SyncTransportFailure.Unreachable("invalid_batch_response"), failure { transport.submit(listOf(sealed(1), sealed(2)), null) })
        }
    }

    @Test fun tenOfTheLargestRecordsTravelBothWays() = cloudTest(seconds = 60) { fake ->
        val transport = CloudPhone(fake).transport()
        val records = (1..10).map { WireRecord(UUID(0, it.toLong()), "r$it", false, ByteArray(CloudTransport.MAXIMUM_BLOB_BYTES) { at -> (at * it).toByte() }) }
        assertEquals(10, transport.submit(records, null).acceptedIds.size)
        val read = transport.fetchChanges(null).records
        records.zip(read) { sent, held -> assertContentEquals(sent.blobBytes, held.blobBytes) }
        assertEquals(10, read.size)
    }

    // Failures

    @Test fun refusalsAreClosedWordsAndSayWhenToComeBack() = cloudTest { fake ->
        val transport = CloudPhone(fake).transport()
        fun limited(seconds: Double) = SyncTransportFailure.Rejected(SyncRejection.RateLimited(seconds))
        for ((fault, expected) in listOf(
            Fault.Refuse(429, "rate_limited", 12) to limited(12.0),
            Fault.Refuse(429, null) to limited(60.0),
            Fault.Refuse(429, "rate_limited", 1_000_000) to limited(86_400.0),
            Fault.Refuse(503, "dependency_unavailable") to SyncTransportFailure.Unreachable("dependency_unavailable"),
            Fault.Refuse(502, null) to SyncTransportFailure.Unreachable("http_502"),
            Fault.Refuse(426, "incompatible_version") to permanent("incompatible_version"),
            Fault.Refuse(404, "not_found") to permanent("not_found"),
            Fault.Refuse(400, "sk-secret something the server made up") to permanent("http_400"),
            Fault.Refuse(401, "reauthentication_required") to
                SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("reauthentication_required")),
            Fault.Answer(200, "[]") to SyncTransportFailure.Unreachable("invalid_json_response"),
            Fault.Answer(200, "") to SyncTransportFailure.Unreachable("invalid_json_response"),
            Fault.Answer(302, "", mapOf("Location" to "http://127.0.0.1:1/")) to permanent("http_302"),
        )) {
            fake.plan(fault)
            assertEquals(expected, failure("$expected") { transport.preflightScope() })
        }
        fake.retryAfterInBody = false
        fake.plan(Fault.Refuse(429, "rate_limited", 9))
        assertEquals(limited(9.0), failure { transport.preflightScope() })
        for (fault in listOf(Fault.BrokenBody, Fault.Answer(200, "{"))) {
            fake.plan(fault)
            assertIs<SyncTransportFailure.Unreachable>(failure("$fault") { transport.preflightScope() })
        }
    }

    /** OkHttp repeats a read on a new connection by itself. Something with a body, an empty one too, it must not. */
    @Test fun whatChangesSomethingIsSentOnce() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        transport.preflightScope()
        for (fault in listOf(Fault.LostRequest, Fault.LostAnswer, Fault.BrokenBody)) {
            fake.plan(fault, "POST batch")
            assertIs<SyncTransportFailure.Unreachable>(failure { transport.submit(listOf(sealed(1)), null) })
            transport.preflightScope()
            fake.plan(fault, "POST accounts")
            assertFailsWith<CloudFailure.Unreachable> { phone.http.send("POST", "v2/auth/accounts", maximumBytes = 65_536) }
            transport.preflightScope()
        }
        assertEquals(3, fake.count("POST batch"))
        assertEquals(3, fake.count("POST accounts"))
    }

    @Test fun failuresToRenewTheSignInAreWhatTheyAre() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        fun failing(failure: CloudFailure) = phone.transport { throw failure }
        assertEquals(
            SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("sign_in_required")),
            failure { failing(CloudFailure.SignInRequired()).preflightScope() },
        )
        assertEquals(SyncTransportFailure.Unreachable("network"), failure { failing(CloudFailure.Unreachable("network")).preflightScope() })
        assertEquals(emptyList(), fake.operations())
    }

    /** What could never be sent back must not get into the library. */
    @Test fun recordsTheContractDoesNotAllowAreNotTaken() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        transport.submit(listOf(sealed(1)), null)
        for (change in listOf(
            "recordVersion" to JsonPrimitive("short"), "recordVersion" to JsonPrimitive("v".repeat(2_049)), "rev" to JsonPrimitive(""),
            "blob" to JsonPrimitive("%%%"), "id" to JsonPrimitive("1"), "deleted" to JsonPrimitive("false"),
        )) {
            fake.rewrite = { operation, answer ->
                if (operation != "GET changes") answer else answer.with("records" to JsonArray(answer.getValue("records").jsonArray.map { it.jsonObject.with(change) }))
            }
            assertEquals(SyncTransportFailure.Unreachable("invalid_json_response"), failure { transport.fetchChanges(null) }, "$change")
        }
        fake.rewrite = { operation, answer -> if (operation == "GET changes") answer.with("something" to JsonPrimitive(1)) else answer }
        assertEquals(1, transport.fetchChanges(null).records.size, "a newer server may say more")
    }

    // Order and end

    @Test fun shutdownWaitsForWhatIsUnderWayAndRefusesTheRest() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val transport = phone.transport()
        transport.preflightScope()
        val hold = Fault.Hold()
        fake.plan(hold, "POST batch")
        coroutineScope {
            val submission = async(Dispatchers.IO) { transport.submit(listOf(sealed(1)), null) }
            withContext(Dispatchers.IO) { hold.reached.await() }
            val end = async(start = CoroutineStart.UNDISPATCHED) { transport.shutdown() }
            assertFalse(end.isCompleted)
            hold.release()
            assertEquals(1, submission.await().acceptedIds.size)
            end.await()
        }
        assertEquals(SyncTransportFailure.Unreachable("cloud_stopped"), failure { transport.fetchChanges(null) })
    }

    @Test fun nothingThatWasSecretIsInAFailure() = cloudTest { fake ->
        val phone = CloudPhone(fake)
        val said = StringBuilder()
        for (status in listOf(400, 401, 403, 404, 409, 500)) {
            fake.plan(Fault.Answer(status, """{"code":"${phone.access.token}","detail":"${phone.access.token}"}"""))
            said.append(failure { phone.transport().preflightScope() }.stackTraceToString())
        }
        fake.secrets.forEach { assertFalse(it in said) }
        for (private in listOf(phone.library.toString(), fake.instance.toString(), "sync.example")) assertFalse(private in said, private)
    }
}
