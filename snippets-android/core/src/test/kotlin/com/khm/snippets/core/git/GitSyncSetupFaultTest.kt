package com.khm.snippets.core.git

import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.GitTestServer
import com.khm.snippets.core.git.testing.LOST_ANSWER
import com.khm.snippets.core.git.testing.SetupDevice
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.datasetId
import com.khm.snippets.core.git.testing.files
import com.khm.snippets.core.git.testing.goOnline
import com.khm.snippets.core.git.testing.isPush
import com.khm.snippets.core.git.testing.keyAccount
import com.khm.snippets.core.git.testing.keyFile
import com.khm.snippets.core.git.testing.loseAnswerOfNextPush
import com.khm.snippets.core.git.testing.removeFile
import com.khm.snippets.core.git.testing.snippet
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.vault.VaultKeyStoreException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Every operation of [GitSyncSetup] with the network failing at every one of its requests, in
 * every way: the request lost or its answer, once or from then on. Whatever happens, these
 * hold:
 *
 * - at the moment of every push, the keys it makes the library depend on are already stored;
 * - whatever library the repository then holds, this device can open it, and its vault;
 * - a code that is handed out for a library that exists opens it;
 * - once the network is back, the user gets on by repeating what the screen offers.
 */
class GitSyncSetupFaultTest {
    private enum class Fault { REQUEST_LOST, ANSWER_LOST }

    private data class Plan(val at: Int, val fault: Fault, val offlineAfterwards: Boolean)

    /** Counts requests from now on, breaks the planned one, and notes which keys are stored whenever a push arrives. */
    private class Network(fixture: GitFixture, device: SetupDevice, plan: Plan?) {
        private val requests = AtomicInteger()
        private val numbers = Collections.synchronizedMap(WeakHashMap<GitTestServer.RecordedRequest, Int>())
        val storedAtPush = CopyOnWriteArrayList<Set<String>>()
        val count: Int get() = requests.get()

        init {
            fixture.server.intercept = { request ->
                val number = requests.getAndIncrement()
                numbers[request] = number
                if (request.isPush) storedAtPush.add(device.storedKeys())
                val lost = plan != null && (
                    (number == plan.at && plan.fault == Fault.REQUEST_LOST) || (number > plan.at && plan.offlineAfterwards)
                    )
                if (lost) LOST_ANSWER else null
            }
            fixture.server.transform = { request, answer ->
                if (plan != null && numbers[request] == plan.at && plan.fault == Fault.ANSWER_LOST) LOST_ANSWER else answer
            }
        }
    }

    /** Runs `body` without a fault to learn how many requests it makes, then once for every plan. */
    private fun sweep(body: suspend (GitFixture, Plan?) -> Int) = runBlocking(Dispatchers.IO) {
        val requests = GitFixture().use { body(it, null) }
        assertTrue(requests >= 2, "$requests")
        val plans = (0 until requests).flatMap { at ->
            Fault.entries.flatMap { fault -> listOf(false, true).map { Plan(at, fault, it) } }
        }
        val permits = Semaphore(6)
        plans.map { plan ->
            async {
                permits.withPermit {
                    GitFixture().use { fixture ->
                        try {
                            body(fixture, plan)
                        } catch (error: Throwable) {
                            throw AssertionError("with $plan", error)
                        }
                    }
                }
            }
        }.awaitAll()
        Unit
    }

    /** What must hold for the library that is on the branch now, on a device that made or joined it. */
    private fun assertOpenable(fixture: GitFixture, device: SetupDevice) {
        val dataset = fixture.datasetId()
        val material = assertNotNull(
            device.connection.keys.material(GitLibraryKeyScope(fixture.remote(), dataset)), "the library's key is not on the device",
        )
        if ("keys/vault.json" in fixture.files()) {
            val identity = GitSyncVault.open(fixture.keyFile("vault.json"), material, dataset)
            assertTrue(identity.kid in device.vault.keys.inner.storedKeyIds, "the library's vault key is not on the device")
        }
        fixture.assertStrictlyValid()
    }

    private fun assertCodeOpens(fixture: GitFixture, device: SetupDevice, code: String) {
        val dataset = fixture.datasetId()
        val kit = GitSyncRecovery.Kit.fromCode(code, dataset)
        val material = device.connection.keys.material(GitLibraryKeyScope(fixture.remote(), dataset))
        assertContentEquals(material, GitSyncRecovery.open(fixture.keyFile("recovery.json"), kit))
    }

    private fun assertKeysPrecededPushes(fixture: GitFixture, network: Network, landed: UUID?) {
        if (landed == null) return
        assertTrue(network.storedAtPush.isNotEmpty())
        assertTrue(network.storedAtPush.last().any { it == fixture.keyAccount(landed) }, "the key was stored after the push")
    }

    // MARK: Creating

    @Test fun creatingALibrarySurvivesEveryFault() = sweep { fixture, plan ->
        SetupDevice(fixture, "device").use { device ->
            device.snippets = listOf(snippet())
            assertEquals(GitInspection.Empty, device.setup.inspect(device.form()))
            val network = Network(fixture, device, plan)
            val result = runCatching { device.setup.createLibrary(device.form()) }
            val requests = network.count
            fixture.server.goOnline()

            val landed = fixture.headOrNull()?.let { fixture.datasetId() }
            assertKeysPrecededPushes(fixture, network, landed)
            val failure = result.exceptionOrNull()
            if (failure != null) assertIs<GitSetupFailure>(failure)
            val code = result.getOrNull()?.recoveryCode ?: (failure as GitSetupFailure).undeliveredRecoveryCode
            if (landed != null) {
                assertOpenable(fixture, device)
                if (code != null) assertCodeOpens(fixture, device, code.text)
            }
            if (result.isSuccess) {
                assertEquals(landed, device.coordinates?.datasetId)
            } else {
                assertNull(device.coordinates, "saved only once the library and its key are known to exist")
                // Connect again: the library is there and needs no code, or there is none and it is made.
                when (val found = device.setup.inspect(device.form())) {
                    GitInspection.Empty -> device.create()
                    else -> assertTrue(assertIs<GitInspection.Library>(found).keyAvailable).also { device.join() }
                }
            }
            device.switchToGit()
            assertCodeOpens(fixture, device, device.setup.replaceRecoveryCode().text)
            requests
        }
    }

    // MARK: Connecting

    @Test fun connectingSurvivesEveryFault() = sweep { fixture, plan ->
        SetupDevice(fixture, "first").use { first ->
            val code = first.create()
            first.switchToGit()
            val secret = first.addSecure("Server Password", SECRET)
            first.syncFully()
            val head = fixture.head()
            SetupDevice(fixture, "second").use { second ->
                assertIs<GitInspection.Library>(second.setup.inspect(second.form()))
                val network = Network(fixture, second, plan)
                val result = runCatching { second.setup.connect(second.form(), fixture.datasetId(), recoveryCode = code) }
                val requests = network.count
                fixture.server.goOnline()
                assertEquals(head, fixture.head(), "connecting writes nothing")
                assertEquals(result.isSuccess, second.coordinates != null)
                if (result.isFailure) {
                    assertIs<GitSetupFailure.Unreachable>(result.exceptionOrNull())
                    second.join(code)
                }
                assertOpenable(fixture, second)
                second.switchToGit()
                assertEquals(SECRET, second.secureContent(secret))
                requests
            }
        }
    }

    // MARK: A new code

    @Test fun aNewRecoveryCodeSurvivesEveryFault() = sweep { fixture, plan ->
        SetupDevice(fixture, "device").use { device ->
            val oldCode = device.create()
            device.switchToGit()
            val secret = device.addSecure("Server Password", SECRET)
            device.syncFully()
            val network = Network(fixture, device, plan)
            val result = runCatching { device.setup.replaceRecoveryCode() }
            val requests = network.count
            fixture.server.goOnline()
            assertOpenable(fixture, device)
            if (result.isSuccess) {
                assertCodeOpens(fixture, device, result.getOrThrow().text)
            } else {
                assertIs<GitSetupFailure>(result.exceptionOrNull())
            }
            // Whatever became of it, both files go together: a code opens both or neither.
            SetupDevice(fixture, "other").use { other ->
                for (code in listOfNotNull(oldCode, result.getOrNull()?.text)) {
                    if (runCatching { other.join(code) }.isSuccess) {
                        assertEquals(GitSecureSnippetsStatus.READY, other.status().secureSnippets)
                        other.switchToGit()
                        assertEquals(SECRET, other.secureContent(secret))
                    }
                }
            }
            assertCodeOpens(fixture, device, device.setup.replaceRecoveryCode().text)
            requests
        }
    }

    /** An older library without a vault: the key minted for it is the only copy there is. */
    @Test fun givingALibraryItsVaultSurvivesEveryFault() = sweep { fixture, plan ->
        SetupDevice(fixture, "first").use { first ->
            val code = first.create()
            fixture.removeFile("keys/vault.json")
            SetupDevice(fixture, "second").use { second ->
                second.join(code)
                second.switchToGit()
                val network = Network(fixture, second, plan)
                val result = runCatching { second.setup.setUpSecureSnippets() }
                val requests = network.count
                fixture.server.goOnline()
                assertOpenable(fixture, second)
                if (result.isFailure) {
                    assertIs<GitSetupFailure>(result.exceptionOrNull())
                    second.syncFully()
                    second.setup.setUpSecureSnippets()
                }
                assertEquals(GitSecureSnippetsStatus.READY, second.status().secureSnippets)
                assertOpenable(fixture, second)
                requests
            }
        }
    }

    // MARK: Replacing the keys

    @Test fun replacingTheKeysSurvivesEveryFault() = sweep { fixture, plan ->
        SetupDevice(fixture, "device").use { device ->
            device.snippets = listOf(snippet())
            device.create()
            device.switchToGit()
            val secret = device.addSecure("Server Password", SECRET)
            device.syncFully()
            val old = device.coordinates!!
            val network = Network(fixture, device, plan)
            val result = runCatching { device.setup.rotateKeys() }
            val requests = network.count
            fixture.server.goOnline()

            val landed = fixture.datasetId()
            assertOpenable(fixture, device)
            if (landed != old.datasetId) assertKeysPrecededPushes(fixture, network, landed)
            val failure = result.exceptionOrNull()
            if (failure != null) assertIs<GitSetupFailure>(failure)
            val code = result.getOrNull() ?: (failure as GitSetupFailure).undeliveredRecoveryCode
            if (landed != old.datasetId) assertCodeOpens(fixture, device, assertNotNull(code, "nothing else opens this library elsewhere").text)
            if (result.isSuccess) assertEquals(landed, device.coordinates!!.datasetId) else assertEquals(old, device.coordinates)
            assertEquals(SECRET, device.secureContent(secret), "the device reads what it has, before and after")
            if (landed != device.coordinates!!.datasetId) assertTrue(device.join().keyAvailable)
            device.syncFully()
            assertEquals(SECRET, device.secureContent(secret))
            assertEquals(2, fixture.files().count { it.startsWith("records/") })
            requests
        }
    }

    // MARK: A push that lands late

    /**
     * The push got no answer, the repository was seen without it, and then the host carried it out
     * after all. The keys were kept, so the library is this device's like any other.
     */
    @Test fun aPushThatLandsAfterItWasGivenUpIsStillThisDevicesLibrary() = withGitFixture { fixture ->
        SetupDevice(fixture, "device").use { device ->
            var late: GitTestServer.RecordedRequest? = null
            fun holdNextPush() {
                fixture.server.intercept = { request -> if (request.isPush && late == null) LOST_ANSWER.also { late = request } else null }
            }
            fun deliver() {
                fixture.server.goOnline()
                val request = late!!
                late = null
                val connection = URI(fixture.server.origin + request.path).toURL().openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.doOutput = true
                for (name in listOf("Authorization", "Content-Type")) connection.setRequestProperty(name, request.header(name))
                connection.outputStream.use { it.write(request.body) }
                assertEquals(200, connection.responseCode)
                connection.inputStream.use { it.readBytes() }
            }

            holdNextPush()
            assertFailsWith<GitSetupFailure.Unreachable> { device.setup.createLibrary(device.form()) }
            assertNull(fixture.headOrNull())
            deliver()
            assertOpenable(fixture, device)
            assertTrue(device.join().keyAvailable)
            device.switchToGit()
            val secret = device.addSecure("Server Password", SECRET)
            device.syncFully()

            val old = device.coordinates!!
            holdNextPush()
            assertFailsWith<GitSetupFailure.Unreachable> { device.setup.rotateKeys() }
            assertEquals(old.datasetId, fixture.datasetId())
            deliver()
            assertOpenable(fixture, device)
            assertEquals(GitSyncRoundResult.NOT_SYNCED, device.sync.syncNow())
            assertTrue(device.join().keyAvailable)
            device.syncFully()
            assertEquals(SECRET, device.secureContent(secret))
        }
    }

    /** A definite refusal is not an unknown outcome: no code is shown, and nothing made for it stays. */
    @Test fun aRefusedPushLeavesNothingBehind() = withGitFixture { fixture ->
        SetupDevice(fixture, "device").use { device ->
            for ((status, failure) in listOf(403 to GitSetupFailure.Authentication::class, 413 to GitSetupFailure.PushTooLarge::class)) {
                fixture.server.intercept = { if (it.isPush) GitTestServer.Response(status) else null }
                assertEquals(failure, assertFailsWith<GitSetupFailure> { device.setup.createLibrary(device.form()) }::class)
                assertEquals(emptySet(), device.storedKeys())
            }
            // Refused, and then not even readable any more.
            var refused = false
            fixture.server.intercept = {
                if (it.isPush) GitTestServer.Response(403).also { refused = true } else if (refused) LOST_ANSWER else null
            }
            assertFailsWith<GitSetupFailure.Authentication> { device.setup.createLibrary(device.form()) }
            assertEquals(emptySet(), device.storedKeys())
            // A server hook says no.
            fixture.server.goOnline()
            val hook = java.io.File(fixture.bare, "hooks/pre-receive").apply { parentFile.mkdirs(); writeText("#!/bin/sh\nexit 1\n"); setExecutable(true) }
            assertFailsWith<GitSetupFailure.PushRejected> { device.setup.createLibrary(device.form()) }
            assertEquals(emptySet(), device.storedKeys())
            hook.delete()
            device.create()
            device.switchToGit()
            val keys = device.storedKeys()
            hook.writeText("#!/bin/sh\nexit 1\n")
            hook.setExecutable(true)
            assertFailsWith<GitSetupFailure.PushRejected> { device.setup.rotateKeys() }
            assertFailsWith<GitSetupFailure.PushRejected> { device.setup.replaceRecoveryCode() }
            assertEquals(keys, device.storedKeys())
            assertEquals(GitKeyRotationReport.Reason.REJECTED, device.reports.last().reason)
        }
    }

    // MARK: This device's own storage

    @Test fun nothingIsPushedWhenAKeyCannotBeStored() = withGitFixture { fixture ->
        SetupDevice(fixture, "device").use { device ->
            device.secrets.before = { if (it.startsWith("store:")) throw IOException("locked") }
            assertFailsWith<GitSetupFailure.KeyUnavailable> { device.setup.createLibrary(device.form()) }
            device.secrets.before = {}
            device.vault.keys.failStore = VaultKeyStoreException.Unavailable("test")
            assertFailsWith<GitSetupFailure.KeyUnavailable> { device.setup.createLibrary(device.form()) }
            device.vault.keys.failStore = null
            assertNull(fixture.headOrNull())
            assertFalse(fixture.server.requests.any { it.startsWith("POST") })
            assertEquals(emptySet(), device.storedKeys())
        }
    }

    /** The library exists and its connection could not be saved: the code is handed out with the failure, and connecting again finishes. */
    @Test fun aLibraryThatCouldNotBeSavedStillYieldsItsCode() {
        for (broken in listOf("settings", "token", "vault", "busy")) withGitFixture { fixture ->
            SetupDevice(fixture, "device-$broken").use { device ->
                when (broken) {
                    "settings" -> device.settings.failSaving = true
                    "token" -> device.secrets.before = { if (it.startsWith("store:git-access-token")) throw IOException("full") }
                    "vault" -> device.vault.io.beforeWrite = { file, _ -> if (file.name == "vault.json") throw IOException("full") }
                    else -> {
                        // An active library that was deleted, recreated while sync cannot be stopped.
                        device.create()
                        device.switchToGit()
                        fixture.bareGit("update-ref", "-d", "refs/heads/main")
                        device.sync.isBusy = true
                    }
                }
                val failure = assertFailsWith<GitSetupFailure.CreatedButNotSaved>(broken) { device.setup.createLibrary(device.form()) }
                device.settings.failSaving = false
                device.secrets.before = {}
                device.vault.io.beforeWrite = { _, _ -> }
                device.sync.isBusy = false
                assertOpenable(fixture, device)
                assertCodeOpens(fixture, device, failure.recoveryCode.text)
                assertTrue(device.join().keyAvailable)
                device.switchToGit()
                SetupDevice(fixture, "second-$broken").use { it.join(failure.recoveryCode.text) }
            }
        }
    }

    /** A key store that does not answer is not "no key": no code is asked for, and nothing is overwritten. */
    @Test fun aKeyStoreThatDoesNotAnswerIsNotAMissingKey() = withGitFixture { fixture ->
        SetupDevice(fixture, "device").use { device ->
            val code = device.create()
            device.secrets.before = { if (it.startsWith("load:git-library")) throw IOException("locked") }
            assertFailsWith<GitSetupFailure.KeyUnavailable> { device.setup.connect(device.form(), fixture.datasetId()) }
            assertFailsWith<GitSetupFailure.KeyUnavailable> { device.setup.connect(device.form(), fixture.datasetId(), recoveryCode = code) }
            assertFailsWith<GitSetupFailure.KeyUnavailable> { device.setup.replaceRecoveryCode() }
            device.secrets.before = {}
            device.join()
        }
    }

    // MARK: Cancellation

    /**
     * Cancelled at every request. Before the push that is the end of it and nothing is left;
     * from the push on the operation settles, and its caller gets the result although it was
     * cancelled.
     */
    @Test fun cancellingNeverLosesALibraryOrItsCode() = runBlocking(Dispatchers.IO) {
        var at = 0
        var delivered = 0
        while (true) {
            val reached = GitFixture().use { fixture ->
                SetupDevice(fixture, "device").use { device ->
                    val job = AtomicReference<Job>()
                    val requests = AtomicInteger()
                    fixture.server.intercept = {
                        if (requests.getAndIncrement() == at) job.get().cancel()
                        null
                    }
                    var result: Result<GitSetupOutcome.Created>? = null
                    job.set(launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { result = runCatching { device.setup.createLibrary(device.form()) } })
                    job.get().join()
                    fixture.server.goOnline()
                    val created = result!!.getOrNull()
                    if (created != null) {
                        delivered += 1
                        assertCodeOpens(fixture, device, created.recoveryCode.text)
                        assertEquals(fixture.datasetId(), device.coordinates?.datasetId)
                    } else {
                        assertIs<CancellationException>(result!!.exceptionOrNull())
                        assertNull(fixture.headOrNull())
                        assertEquals(emptySet(), device.storedKeys())
                    }
                    requests.get() > at
                }
            }
            if (!reached) break
            at += 1
        }
        assertTrue(at >= 2 && delivered >= at, "$delivered of $at")
    }

    @Test fun cancellingAKeyReplacementNeverLosesTheCode() = runBlocking(Dispatchers.IO) {
        var at = 0
        var delivered = 0
        var cancelled = 0
        while (true) {
            val reached = GitFixture().use { fixture ->
                SetupDevice(fixture, "device").use { device ->
                    device.create()
                    device.switchToGit()
                    val secret = device.addSecure("Server Password", SECRET)
                    device.syncFully()
                    val keys = device.storedKeys()
                    val head = fixture.head()
                    val job = AtomicReference<Job>()
                    val requests = AtomicInteger()
                    fixture.server.intercept = {
                        if (requests.getAndIncrement() == at) job.get().cancel()
                        null
                    }
                    var result: Result<GitRecoveryCode>? = null
                    job.set(launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { result = runCatching { device.setup.rotateKeys() } })
                    job.get().join()
                    fixture.server.goOnline()
                    val code = result!!.getOrNull()
                    if (code != null) {
                        delivered += 1
                        assertCodeOpens(fixture, device, code.text)
                    } else {
                        cancelled += 1
                        assertIs<CancellationException>(result!!.exceptionOrNull())
                        assertEquals(head, fixture.head())
                        assertEquals(keys, device.storedKeys())
                    }
                    device.syncFully()
                    assertEquals(SECRET, device.secureContent(secret))
                    requests.get() > at
                }
            }
            if (!reached) break
            at += 1
        }
        assertTrue(delivered >= 2 && cancelled >= 2, "$delivered delivered, $cancelled cancelled")
    }

    /** Lost answers in a plain-text library too: the same steps, other files. */
    @Test fun aLostAnswerInAPlainTextLibrary() = withGitFixture { fixture ->
        SetupDevice(fixture, "device").use { device ->
            device.snippets = listOf(snippet())
            fixture.server.loseAnswerOfNextPush()
            val code = device.create(GitLibraryMode.PLAIN_TEXT)
            assertCodeOpens(fixture, device, code)
            device.switchToGit()
            fixture.server.loseAnswerOfNextPush()
            assertCodeOpens(fixture, device, device.setup.replaceRecoveryCode().text)
            fixture.server.loseAnswerOfNextPush()
            assertCodeOpens(fixture, device, device.setup.rotateKeys().text)
            device.syncFully()
            assertEquals(1, fixture.files().count { it.startsWith("snippets/") })
        }
    }

    private companion object {
        const val SECRET = "correct horse battery staple"
    }
}
