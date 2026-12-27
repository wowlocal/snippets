package com.khm.snippets.core.cloud

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.cloud.testing.CloudDevice
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.FakeCloudServer.Fault
import com.khm.snippets.core.cloud.testing.assertProblem
import com.khm.snippets.core.cloud.testing.cloudTest
import org.junit.Test
import java.time.Instant
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Third review: when one question is enough to leave, somebody can still open the library. */
class CloudOnlyKeyReviewTest {
    private class Ready(val device: CloudDevice, val account: FakeCloudServer.Account, val library: UUID)

    private suspend fun ready(fake: FakeCloudServer): Ready {
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        assertNull(device.signIn(account).setupFailure)
        return Ready(device, account, library)
    }

    private suspend fun joined(fake: FakeCloudServer, first: CloudDevice, account: FakeCloudServer.Account): CloudDevice {
        val second = CloudDevice(fake)
        second.signIn(account)
        first.account.approve(first.account.prepareApproval(second.account.beginPairing().payload))
        assertTrue(second.account.checkPairing())
        return second
    }

    private val faults = listOf(
        Fault.LostRequest, Fault.LostAnswer, Fault.BrokenBody, Fault.Refuse(503, "dependency_unavailable"), Fault.Refuse(429, "rate_limited", 1),
        Fault.Refuse(404, null), Fault.Refuse(403, null), Fault.Refuse(409, "conflict"),
    )
    private val operations = listOf("GET recovery-envelope", "PUT recovery-envelope", "POST key-challenges", "POST key-bootstrap", "GET space", null)

    /**
     * Two devices make, lose, save and replace kits in any order while the network fails, and one of
     * them wants to go. When it may go without the second question, a kit that somebody has saved
     * opens the library, or another device does.
     */
    @Test fun whoMayLeaveAfterOneQuestionLeavesAKeyBehind() {
        var left = 0
        var refused = 0
        for (seed in 1..150) cloudTest { fake ->
            val random = Random(seed)
            val log = ArrayList<String>()
            val account = fake.account()
            val library = fake.newLibrary(account)
            val device = CloudDevice(fake)
            var other: CloudDevice? = null
            val saved = ArrayList<String>()
            suspend fun attempt(name: String, work: suspend () -> Unit) {
                log += try {
                    work()
                    name
                } catch (failure: CloudAccountFailure) {
                    "$name: ${failure.problem}"
                }
            }
            suspend fun save(who: CloudDevice) {
                val kit = who.account.revealKit()
                who.account.confirmKit(kit.code.takeLast(9))
                saved += kit.code
            }
            if (random.nextInt(3) == 0) fake.plan(faults.random(random), "POST key-bootstrap")
            attempt("signs in") { device.signIn(account) }
            repeat(random.nextInt(2, 9)) {
                val isFaulty = random.nextInt(2) == 0
                if (isFaulty) fake.plan(faults.random(random), operations.random(random), random.nextInt(1, 4))
                when (random.nextInt(7)) {
                    0, 1 -> attempt("saves") { save(device) }
                    2 -> attempt("replaces") { device.account.replaceKit() }
                    3 -> if (other == null && device.state.stage == CloudStage.READY) attempt("lets another one in") { other = joined(fake, device, account) }
                    4 -> other?.let { attempt("the other one replaces and saves") { it.account.replaceKit(); save(it) } }
                    5 -> attempt("looks") { device.account.refreshKitStatus() }
                    else -> { log += "restarts"; device.relaunch(); attempt("opens") { device.account.refresh() } }
                }
                fake.forgetFaults()
            }
            // The other device may be gone by now, too, unless it is the only one that knows the kit.
            val isOtherGone = other != null && runCatching { other!!.account.signOut() }.isSuccess
            if (isOtherGone) log += "the other one leaves"
            if (random.nextInt(3) == 0) fake.plan(faults.random(random), operations.random(random), random.nextInt(1, 4))
            val hadKey = device.key(library) != null
            val failure = runCatching { device.account.signOut() }.exceptionOrNull()
            fake.forgetFaults()
            if (failure != null) {
                assertTrue(failure is CloudAccountFailure, "$failure")
                assertFalse(failure.isLibraryGone, "seed $seed: $log")
                if (hadKey) assertNotNull(device.key(library), "seed $seed: refused and gone, $log")
                refused += 1
                return@cloudTest
            }
            left += 1
            if (fake.authority(library) == null || other != null && !isOtherGone) return@cloudTest
            val next = CloudDevice(fake)
            next.signIn(account)
            val opens = saved.any { kit -> runCatching { next.account.restore(kit) }.isSuccess }
            assertTrue(opens, "seed $seed: nobody can open the library any more, $log")
            next.assertHasKeyOf(library)
        }
        assertTrue(left > 20 && refused > 20, "left $left, refused $refused")
    }

    /**
     * The kit of this device was replaced elsewhere, and its own replacement has arrived without the
     * answer. The kit that counts is one nobody has seen, so it has to stay when another library is chosen.
     */
    @Test fun aReplacementNobodyHasSeenIsKeptWhenAnotherLibraryIsChosen() = cloudTest { fake ->
        for (isArrived in listOf(true, false)) {
            val ready = ready(fake)
            val second = joined(fake, ready.device, ready.account)
            second.account.replaceKit()
            second.saveKit()
            ready.device.account.refreshKitStatus()
            assertFalse(ready.device.state.hasUnsavedKit)
            fake.plan(if (isArrived) Fault.LostAnswer else Fault.LostRequest, "PUT recovery-envelope")
            assertProblem(CloudProblem.UNAVAILABLE) { ready.device.account.replaceKit() }
            assertEquals(if (isArrived) 3 else 2, fake.recoveryVersion(ready.library))
            assertProblem(CloudProblem.KIT_NOT_SAVED) { ready.device.account.checkSignOut() }

            val key = ready.device.key(ready.library)
            val other = fake.newLibrary(ready.account)
            ready.device.choice = { _, _ -> other }
            ready.device.account.changeLibrary(ready.device.chooser)
            assertEquals(listOf(ready.library), ready.device.state.unfinishedLibraries.map { it.id })
            ready.device.saveKit()
            assertProblem(CloudProblem.LIBRARY_UNFINISHED) { ready.device.account.checkSignOut() }
            ready.device.choice = { _, _ -> ready.library }
            ready.device.account.changeLibrary(ready.device.chooser)
            if (isArrived) assertContentEquals(key, ready.device.key(ready.library)) else assertEquals(CloudStage.KEY_REQUIRED, ready.device.state.stage)
        }
    }

    /**
     * `server/internal/postgres/store.go` answers `forbidden` to every request of an account that is
     * not active, and also when the database refuses its own role something (42501), as after a bad
     * migration. Both pass, and the library is still in the list of the account.
     */
    @Test fun aPassingForbiddenIsNotALibraryThatIsGone() = cloudTest { fake ->
        val ready = ready(fake)
        ready.device.saveKit()
        fake.plan(Fault.Refuse(403, "forbidden"), "GET recovery-envelope", 4)
        val failure = assertFailsWith<CloudAccountFailure> { ready.device.account.checkSignOut() }
        fake.forgetFaults()
        ready.device.account.checkSignOut()
        assertFalse(failure.isLibraryGone, "${failure.problem}")
    }

    /**
     * The library's kit is saved, the account's key is not. Without that key nobody gets as far as the
     * kit, and yet there is no second question: the first one has to name it, so it must be known by then.
     */
    @Test fun anUnsavedAccountKeyIsKnownWhenTheOnlyQuestionIsAsked() = cloudTest { fake ->
        val device = CloudDevice(fake)
        device.choice = { _, options -> options.first().id }
        assertNotNull(device.account.createAccount(device.chooser).newAccountKey)
        device.saveKit()
        device.relaunch()
        device.account.refresh()
        assertTrue(device.state.isAccountKeyUnsaved)
        device.account.checkSignOut()
    }

    /** Written by the version before `isAccountKeyUnsaved`: the same schema number, one member less. */
    @Test fun aStateOfTheVersionBeforeCanStillBeRead() = cloudTest { fake ->
        val ready = ready(fake)
        ready.device.relaunch()
        val name = ready.device.storage.names.first { ready.device.storage.load(it)!!.decodeToString().contains("isAccountKeyUnsaved") }
        val members = (CanonicalJson.parse(ready.device.storage.load(name)!!) as JsonValue.Object).members
        ready.device.storage.store(name, CanonicalJson.encode(JsonValue.Object(members - "isAccountKeyUnsaved")))
        ready.device.relaunch()
        ready.device.account.refresh()
        assertEquals(CloudStage.READY, ready.device.state.stage)
        assertTrue(ready.device.state.isAccountKeyUnsaved)
    }

    /**
     * The first device never saved the kit, let this one in and went. This one has the only key and no
     * kit, and it knows that it never saw one.
     */
    @Test fun aDeviceThatWasLetInDoesNotTakeTheOnlyKeyAlong() = cloudTest { fake ->
        val ready = ready(fake)
        val second = joined(fake, ready.device, ready.account)
        ready.device.account.signOut(acceptsLoss = true)
        assertFailsWith<CloudAccountFailure> { second.account.checkSignOut() }
    }

    /** An expiry that is wrong by the server's own clock too is a bad answer, whatever this clock says. */
    @Test fun aServerThatContradictsItselfIsNotBlamedOnTheClock() = cloudTest { fake ->
        val ready = ready(fake)
        ready.device.saveKit()
        for (error in listOf(0L, -60L, 4_000L)) for (offset in listOf(-5_000L, 8_000L)) {
            ready.device.clockError = error
            fake.rewrite = { operation, answer ->
                val challenge = answer["challenge"] as? JsonObject
                val date = JsonPrimitive(Instant.ofEpochSecond(fake.now() + offset).toString())
                if (operation == "POST key-challenges" && challenge != null) JsonObject(answer + ("challenge" to JsonObject(challenge + ("expiresAt" to date)))) else answer
            }
            val failure = assertFailsWith<CloudAccountFailure> { ready.device.account.replaceKit() }
            assertTrue(failure.problem != CloudProblem.CLOCK_WRONG, "$error $offset ${failure.problem}")
            assertEquals(1, fake.recoveryVersion(ready.library))
        }
        fake.rewrite = { _, answer -> answer }
        ready.device.clockError = 0
        ready.device.account.replaceKit()
        assertEquals(2, fake.recoveryVersion(ready.library))
    }
}
