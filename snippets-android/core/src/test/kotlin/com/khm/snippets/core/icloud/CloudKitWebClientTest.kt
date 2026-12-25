package com.khm.snippets.core.icloud

import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.git.testing.MainThreadWatch
import com.khm.snippets.core.git.testing.RawSocketServer
import com.khm.snippets.core.icloud.testing.FakeCloudKit
import com.khm.snippets.core.icloud.testing.FakeCloudKit.Fault
import com.khm.snippets.core.icloud.testing.ICloudFixture
import com.khm.snippets.core.icloud.testing.ICloudPhone
import com.khm.snippets.core.icloud.testing.live
import com.khm.snippets.core.icloud.testing.sealed
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [CloudKitWebClient]: signing in, the life of a web token, and what each refusal is taken for. */
class CloudKitWebClientTest {

    private val alice = CloudKitAccount.identity(CloudKitEnvironment.PRODUCTION, FakeCloudKit.DEVICE_USER)

    private suspend fun ICloudPhone.read() = client.changes(alice, null, 200)

    private fun callback(token: String) = "cloudkit-icloud.com.khm.snippets://signed-in?ckWebAuthToken=${CloudKitTokenRules.encode(token)}&ckSession=x"

    // Signing in

    @Test fun signingInStoresTheRenewedTokenWithTheAccount() = live {
        for (topLevel in listOf(true, false)) {
            fake.callerAtTopLevel = topLevel
            val phone = phone(user = null)
            assertNull(phone.client.signedInIdentity())
            assertEquals("https://idmsa.apple.com/IDMSWebAuth/auth?oauth_token=x", phone.client.signInPage())

            val token = phone.client.webTokenIn(callback(fake.signIn()))!!
            assertEquals(alice, phone.client.signIn(token))
            assertEquals(alice, phone.client.signedInIdentity())
            assertNotEquals(token, phone.sessions.stored!!.webToken, "the callback's token is used up")
            assertEquals(listOf(CloudKitSchema.LIBRARY_ZONE), phone.client.zoneNames())
        }
    }

    @Test fun aTokenRefusedRightAfterSigningInIsTriedOnceMore() = live {
        val phone = phone(user = null)
        fake.plan(Fault.Refuse(421, "AUTHENTICATION_REQUIRED"), "users/caller")
        assertEquals(alice, phone.client.signIn(fake.signIn()))
        assertEquals(listOf(2_000L), phone.waits.toList())

        fake.plan(Fault.Refuse(421, "AUTHENTICATION_REQUIRED"), "users/caller", times = 2)
        val other = phone(user = null)
        assertFailsWith<CloudKitFailure.SignInRequired> { other.client.signIn(fake.signIn()) }
        assertNull(other.sessions.stored, "nothing is stored before Apple accepted the token")
    }

    @Test fun signingInAgainWithAnotherAccountChangesNothing() = live {
        val phone = phone()
        val before = phone.sessions.stored
        assertFailsWith<CloudKitFailure.OtherAccount> { phone.client.signIn(fake.signIn(FakeCloudKit.OTHER_USER), expected = alice) }
        assertEquals(before, phone.sessions.stored)
        assertEquals(alice, phone.client.signIn(fake.signIn(), expected = alice))
    }

    @Test fun signingOutForgetsTheToken() = live {
        val phone = phone()
        phone.client.signOut()
        assertNull(phone.sessions.stored)
        assertFailsWith<CloudKitFailure.SignInRequired> { phone.read() }
        assertEquals(emptyList(), fake.paths(), "without a token nothing is sent")
    }

    @Test fun onlyApplesOwnPagesAreOpened() = live {
        for ((address, isGood) in listOf(
            "https://idmsa.apple.com/x" to true, "https://www.icloud.com/x" to true, "http://idmsa.apple.com/x" to false,
            "https://apple.com.example.org/x" to false, "https://notapple.com/x" to false, "https://user@apple.com/x" to false,
            "https://apple.com:444/x" to false, "javascript:alert(1)" to false,
        )) {
            val engine = object : CloudKitHttpEngine {
                override suspend fun execute(request: CloudKitHttpRequest, maximumBodyBytes: Long) = CloudKitHttpResponse(
                    421, emptyMap(), Utf8.encode("""{"serverErrorCode":"AUTHENTICATION_REQUIRED","redirectURL":"$address"}"""),
                )
            }
            val client = phone(user = null, engine = engine).client
            if (isGood) assertEquals(address, client.signInPage())
            else assertFailsWith<CloudKitFailure.InvalidAnswer>(address) { client.signInPage() }
        }
    }

    @Test fun theCallbackTokenKeepsItsPlusSigns() {
        val token = "54__ab+cd/ef==__x"
        val scheme = "cloudkit-icloud.com.khm.snippets"
        val encoded = CloudKitTokenRules.encode(token)
        fun read(address: String) = CloudKitTokenRules.callbackToken(address, CloudKitEnvironment.PRODUCTION)
        assertEquals("54__ab%2Bcd%2Fef%3D%3D__x", encoded)
        for (address in listOf(
            "$scheme://signed-in?ckWebAuthToken=$encoded&ckSession=$encoded",
            "$scheme://signed-in?ckWebAuthToken=$token&ckSession=$token",
            "$scheme://signed-in/?ckWebAuthToken=$encoded",
            "$scheme://signed-in#ckWebAuthToken=$encoded",
        )) assertEquals(token, read(address), address)
        for (address in listOf(
            "$scheme://signed-in", "$scheme://signed-in?ckWebAuthToken=", "$scheme://signed-in?ckWebAuthToken=a&ckWebAuthToken=b",
            "https://example.com/?ckWebAuthToken=a", "$scheme://signed-in?ckWebAuthToken=a%20b", "$scheme://signed-in?ckWebAuthToken=%zz",
            "$scheme://signed-in-dev?ckWebAuthToken=a", "$scheme://signed-in?ckWebAuthToken=${"a".repeat(4_097)}",
        )) assertNull(read(address), address)
        assertEquals("a", CloudKitTokenRules.callbackToken("$scheme://signed-in-dev?ckWebAuthToken=a", CloudKitEnvironment.DEVELOPMENT))
    }

    // The life of a token

    @Test fun requestsGoOutOneAtATimeInOrder() = live {
        val phone = phone()
        coroutineScope {
            (1..12).map { async(start = CoroutineStart.UNDISPATCHED) { phone.client.changes(alice, null, it) } }.awaitAll()
        }
        assertEquals(1, fake.mostAtOnce.get())
        assertEquals((1..12).map { it.toString() }, fake.calls.map { Regex("resultsLimit\":(\\d+)").find(it.body.toString())!!.groupValues[1] })
        assertTrue(fake.calls.all { it.status == 200 }, "in strict mode every token was the current one")
        assertEquals(12, fake.calls.map { it.webToken }.toSet().size)
    }

    /** Whatever the answer was: an error, a body that broke off, one that is too large, or one that makes no sense. */
    @Test fun everyAnswerRenewsTheToken() = live {
        val phone = phone()
        for (fault in listOf(
            Fault.Refuse(503, "TRY_AGAIN_LATER"), Fault.Refuse(429, "THROTTLED"), Fault.Refuse(400, "BAD_REQUEST"), Fault.Refuse(302, null),
            Fault.BrokenBody, Fault.Answer("not JSON"), Fault.Answer("[]"), Fault.Answer("{}"),
            Fault.Answer("""{"x":"${"y".repeat(CloudKitLimits.MAXIMUM_ANSWER_BYTES.toInt())}"}"""),
        )) {
            fake.plan(fault)
            assertFailsWith<CloudKitFailure> { phone.read() }
            assertEquals(0, phone.read().records.size, "the next request is accepted")
        }
    }

    /** The one loss nothing can prevent: with strict tokens, an answer that never arrives takes the sign-in with it. */
    @Test fun aLostAnswerCostsTheSignInOnlyWhenOldTokensAreWorthless() = live {
        val phone = phone()
        fake.plan(Fault.LostRequest)
        assertIs<CloudKitFailure.Unreachable>(assertFailsWith<CloudKitFailure> { phone.read() })
        phone.read()

        fake.strictTokens = false
        fake.plan(Fault.LostAnswer)
        assertFailsWith<CloudKitFailure.Unreachable> { phone.read() }
        phone.read()

        fake.strictTokens = true
        fake.plan(Fault.LostAnswer)
        assertFailsWith<CloudKitFailure.Unreachable> { phone.read() }
        assertFailsWith<CloudKitFailure.SignInRequired> { phone.read() }
        assertEquals(alice, phone.client.signedInIdentity(), "whose library this is stays known")
    }

    @Test fun cancellingACallerNeverLosesTheToken() = live {
        val phone = phone()
        val hold = Fault.Hold()
        fake.plan(hold)
        coroutineScope {
            val caller = async(start = CoroutineStart.UNDISPATCHED) { phone.read() }
            hold.reached.awaitOrFail()
            withTimeout(5_000) { caller.cancelAndJoin() }
            assertTrue(caller.isCancelled, "a cancelled caller leaves at once")

            // Cancelled while it still waits for its turn: it never sends anything.
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { phone.client.changes(alice, null, 7) }
            waiting.cancelAndJoin()
            hold.release()
        }
        phone.read()
        assertEquals(2, fake.calls.size)
        assertTrue(fake.calls.all { it.status == 200 })
        assertEquals(1, fake.mostAtOnce.get())
    }

    @Test fun aTokenThatCouldNotBeStoredIsStoredBeforeAnythingElseIsSent() = live {
        val phone = phone()
        phone.sessions.failSaves = true
        assertFailsWith<CloudKitFailure.SessionStorage> { phone.read() }
        assertEquals(1, fake.calls.size)
        assertFailsWith<CloudKitFailure.SessionStorage> { phone.read() }
        assertEquals(1, fake.calls.size, "nothing is sent while the token exists only in memory")
        phone.sessions.failSaves = false
        phone.read()
        assertEquals(listOf(200, 200), fake.calls.map { it.status })

        phone.sessions.failLoads = true
        assertFailsWith<CloudKitFailure.SessionStorage>("a store that cannot answer is not a sign-out") { phone.read() }
        assertFailsWith<CloudKitFailure.SessionStorage> { phone.client.signedInIdentity() }
    }

    @Test fun aRequestForOneAccountIsNeverSentWithAnotherOnesToken() = live {
        val phone = phone()
        phone.client.signIn(fake.signIn(FakeCloudKit.OTHER_USER))
        val before = fake.calls.size
        assertFailsWith<CloudKitFailure.OtherAccount> { phone.client.save(alice, listOf(sealed(1))) }
        assertEquals(before, fake.calls.size)
    }

    @Test fun aClosedClientFailsAndDoesNotHang() = live {
        val phone = phone()
        phone.client.close()
        assertFailsWith<CloudKitFailure.Unreachable> { phone.read() }
        assertFailsWith<CloudKitFailure.Unreachable> { phone.read() }
    }

    // Refusals

    @Test fun anEndedSignInAndARevokedAppTokenAreToldApart() = live {
        val phone = phone()
        phone.read()
        fake.endSessions()
        assertFailsWith<CloudKitFailure.SignInRequired> { phone.read() }

        // 401 can mean either token; asking once without the web token tells which.
        val second = phone()
        fake.plan(Fault.Refuse(401, "AUTHENTICATION_FAILED"), "changes/zone")
        assertFailsWith<CloudKitFailure.SignInRequired> { second.read() }
        assertEquals("public/users/caller", fake.calls.last().path)
        assertNull(fake.calls.last().webToken)

        fake.apiTokenRevoked = true
        assertFailsWith<CloudKitFailure.AppTokenRefused> { second.read() }
        assertFailsWith<CloudKitFailure.AppTokenRefused> { second.client.signInPage() }
    }

    /** Bodies observed from Apple's servers (2026-12-25), printed in Apple's reference, or reported by developers. */
    @Test fun everyKnownRefusalHasItsOwnClass() {
        fun kind(status: Int, body: String, headers: Map<String, String> = emptyMap()): CloudKitError? =
            CloudKitErrorWords.ofAnswer(status, runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull(), headers)
        // Observed.
        for (reason in listOf("no auth method found", "Authentication failed, please check you have the correct API Token for this container")) {
            assertEquals(CloudKitErrorKind.AUTHENTICATION_FAILED, kind(401, """{"uuid":"u","serverErrorCode":"AUTHENTICATION_FAILED","reason":"$reason"}""")?.kind)
        }
        // Documented.
        assertEquals(CloudKitErrorKind.SIGN_IN_REQUIRED, kind(421, """{"serverErrorCode":"AUTHENTICATION_REQUIRED","redirectURL":"x"}""")?.kind)
        assertEquals(CloudKitErrorKind.ZONE_NOT_FOUND, kind(404, """{"serverErrorCode":"ZONE_NOT_FOUND"}""")?.kind)
        assertEquals(CloudKitError(CloudKitErrorKind.BUSY, 30.0), kind(429, """{"serverErrorCode":"THROTTLED","retryAfter":30}"""))
        assertEquals(CloudKitErrorKind.QUOTA_EXCEEDED, kind(413, """{"serverErrorCode":"QUOTA_EXCEEDED"}""")?.kind)
        for (word in listOf("CONFLICT", "EXISTS")) assertEquals(CloudKitErrorKind.CONFLICT, kind(409, """{"serverErrorCode":"$word"}""")?.kind)
        // Reported by developers.
        assertEquals(CloudKitErrorKind.ACCESS_DENIED, kind(403, """{"serverErrorCode":"ACCESS_DENIED","reason":"private db access disabled for this account"}""")?.kind)
        assertEquals(CloudKitErrorKind.BUSY, kind(409, """{"serverErrorCode":"TRY_AGAIN_LATER","reason":"Sync zone CAS Op-Lock failed"}""")?.kind)
        // Not JSON at all: a gateway page. A status alone still says something.
        assertEquals(CloudKitErrorKind.SERVER_FAILURE, kind(503, "<html>")?.kind)
        assertEquals(CloudKitErrorKind.REQUEST_TOO_LARGE, kind(413, "<html>")?.kind)
        assertEquals(CloudKitErrorKind.SIGN_IN_REQUIRED, kind(421, "")?.kind)
        assertEquals(CloudKitErrorKind.UNKNOWN, kind(404, "")?.kind)
        // An unknown word is unknown, whatever number comes with it, and a nonsensical wait is none.
        assertEquals(CloudKitErrorKind.UNKNOWN, kind(400, """{"serverErrorCode":"SOMETHING_NEW"}""")?.kind)
        assertEquals(CloudKitError(CloudKitErrorKind.BUSY), kind(429, """{"serverErrorCode":"THROTTLED","retryAfter":-1}"""))
        assertEquals(CloudKitError(CloudKitErrorKind.BUSY, 7.0), kind(429, "", mapOf("retry-after" to "7")))
        // An error inside an answer with status 200, and no error at all.
        assertEquals(CloudKitErrorKind.BAD_REQUEST, kind(200, """{"serverErrorCode":"BAD_REQUEST"}""")?.kind)
        assertNull(kind(200, """{"zones":[]}"""))
    }

    // Secrets and threads

    @Test fun nothingAFailurePrintsHoldsASecret() = live {
        val phone = phone()
        val tokens = CopyOnWriteArrayList<String>()
        val texts = CopyOnWriteArrayList<String>()
        val name = "00000000-0000-4000-8000-00000000000a"
        for (fault in listOf(Fault.LostRequest, Fault.Refuse(400, "BAD_REQUEST"), Fault.Refuse(500, null), Fault.Answer("""{"zones":[{"records":"$name"}]}"""))) {
            fake.plan(fault)
            tokens.add(phone.sessions.stored!!.webToken)
            val failure = assertFailsWith<CloudKitFailure> { phone.read() }
            texts.add(failure.stackTraceToString())
            texts.add(iCloudTransportFailure(failure).stackTraceToString())
        }
        texts.add(phone.sessions.stored.toString())
        texts.add(CloudKitHttpRequest("POST", "https://x/?ckWebAuthToken=${tokens[0]}", tokens[0].toByteArray()).toString())
        for (text in texts) for (secret in tokens + tokens.map(CloudKitTokenRules::encode) + FakeCloudKit.API_TOKEN + FakeCloudKit.DEVICE_USER + name) {
            assertFalse(secret in text, text)
        }
    }

    @Test fun nothingHeavyRunsOnTheCallersThread() {
        ICloudFixture().use { fixture ->
            val phone = fixture.phone()
            val records = (1..300).map { sealed(it, content = "x".repeat(8_000)) }.chunked(100)
            MainThreadWatch().use { watch ->
                watch.onMain {
                    for ((round, batch) in records.withIndex()) {
                        phone.client.save(alice, batch)
                        assertEquals(minOf((round + 1) * 100, 200), phone.read().records.size)
                    }
                    phone.transport().fetchChanges(null)
                    phone.transport().proveKeyAfterLinking()
                }
                assertEquals(emptySet(), watch.heavyWork)
            }
        }
    }

    @Test fun aServerThatStopsAnsweringIsGivenUp() {
        RawSocketServer { socket, _ -> socket.getInputStream().read(); Thread.sleep(2_000) }.use { server ->
            OkHttpCloudKitHttpEngine(allowsCleartext = true, timeoutMillis = 300).use { engine ->
                val failure = runBlocking {
                    assertFailsWith<CloudKitFailure.Unreachable> { engine.execute(CloudKitHttpRequest("GET", "${server.origin}/", null), 100) }
                }
                assertEquals("network_-1001", failure.detail)
            }
            // Production engines have no cleartext connection at all.
            OkHttpCloudKitHttpEngine().use { engine ->
                runBlocking { assertFailsWith<CloudKitFailure.Unreachable> { engine.execute(CloudKitHttpRequest("GET", "${server.origin}/", null), 100) } }
            }
        }
    }

    private fun java.util.concurrent.CountDownLatch.awaitOrFail() = assertTrue(await(10, TimeUnit.SECONDS))
}
