package com.khm.snippets.core.cloud.testing

import com.khm.snippets.core.cloud.CloudAccount
import com.khm.snippets.core.cloud.CloudAccountFailure
import com.khm.snippets.core.cloud.CloudAccountState
import com.khm.snippets.core.cloud.CloudKeyStore
import com.khm.snippets.core.cloud.CloudLibraryAddress
import com.khm.snippets.core.cloud.CloudLibraryChooser
import com.khm.snippets.core.cloud.CloudLibraryOption
import com.khm.snippets.core.cloud.CloudProblem
import com.khm.snippets.core.cloud.CloudSecretStore
import com.khm.snippets.core.cloud.LibraryActionAuthority
import com.khm.snippets.core.sync.engine.ProcessDeath
import com.khm.snippets.core.vault.FakeAuthenticator
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay

/** One thing that goes wrong at one step. A step is a write of a secret or a request, before it and after it. */
internal class Trouble(private val kind: Kind, private val at: Int) {
    enum class Kind { DEATH, LOST_CONNECTION, FAILED_WRITE }

    private val steps = AtomicInteger()

    /** Nothing goes wrong, and no step counts, before this. */
    @Volatile var isArmed = false
    @Volatile var isDead = false
        private set

    /** Where it struck: `store`, or the operation of the server and whether that was carried out. */
    @Volatile var struck: Pair<String, Boolean>? = null
        private set
    val hasHappened: Boolean get() = struck != null
    @Volatile private var last: Pair<String, Boolean>? = null

    /** The answer to [operation] was lost on its way, or died with the process before it was written down. */
    fun hasLostAnswerOf(operation: String): Boolean {
        val answered = operation to true
        return struck == answered || kind == Kind.DEATH && struck == STORE to false && last == answered
    }

    /** When it returns, nothing goes wrong any more; it may just have. */
    @Synchronized fun disarm() {
        isArmed = false
    }

    @Synchronized private fun strikes(where: String, isAfter: Boolean): Boolean {
        val counts = when (kind) {
            Kind.DEATH -> true
            Kind.LOST_CONNECTION -> where != STORE
            Kind.FAILED_WRITE -> where == STORE && !isAfter
        }
        if (!isArmed || hasHappened || !counts) return false
        if (steps.incrementAndGet() != at) {
            last = where to isAfter
            return false
        }
        if (kind == Kind.DEATH) isDead = true
        struck = where to isAfter
        return true
    }

    fun onRequest(operation: String, isCarriedOut: Boolean): Boolean = isDead || strikes(operation, isCarriedOut) || isDead

    fun onWrite(isAfter: Boolean) {
        if (isDead) throw ProcessDeath()
        if (strikes(STORE, isAfter)) throw if (isDead) ProcessDeath() else IOException("the disk is full")
    }

    fun revive() {
        isDead = false
    }

    companion object {
        const val STORE = "store"
    }
}

/** A phone with its secret storage. [relaunch] starts the process again; only the storage stays. */
internal class CloudDevice(val fake: FakeCloudServer, private val trouble: Trouble? = null) {
    val storage = CloudSecretStore.InMemory()
    val owner = FakeAuthenticator()
    val changes = AtomicInteger()

    /** What the user answers when asked for a library; `null` cancels. */
    var choice: (current: CloudLibraryOption?, options: List<CloudLibraryOption>) -> UUID? = { _, _ -> throw AssertionError("nobody expected to be asked") }

    /** What the user answers when told what another library or account may cost the one in use. */
    var acceptsLoss: (CloudAccountFailure) -> Boolean = { false }
    val chooser = object : CloudLibraryChooser {
        override suspend fun choose(current: CloudLibraryOption?, options: List<CloudLibraryOption>) = choice(current, options)
        override suspend fun acceptsLoss(loss: CloudAccountFailure) = this@CloudDevice.acceptsLoss(loss)
    }

    /** Waiting takes no time. Runs whenever the device waits. */
    var onPause: suspend (Long) -> Unit = {}

    /** The storage as one process sees it: what is left of a dead one must not write into the next. */
    private inner class Secrets : CloudSecretStore {
        @Volatile var isGone = false
        override fun load(name: String): ByteArray? {
            if (isGone || trouble?.isDead == true) throw ProcessDeath()
            return storage.load(name)
        }
        override fun store(name: String, secret: ByteArray) = step { storage.store(name, secret) }
        override fun delete(name: String) = step { storage.delete(name) }
        @Synchronized private fun step(work: () -> Unit) {
            if (isGone) throw ProcessDeath()
            trouble?.onWrite(isAfter = false)
            work()
            trouble?.onWrite(isAfter = true)
        }
        @Synchronized fun end() {
            isGone = true
        }
    }

    private var secrets = Secrets()
    /** Seconds the clock of this device is ahead of the server's. */
    @Volatile var clockError = 0L

    private fun launch() = CloudAccount(fake.http(), secrets, owner, Dispatchers.IO, { fake.now() + clockError }) { millis ->
        if (trouble?.isDead == true) throw ProcessDeath()
        onPause(millis)
        delay(1)
    }.also { it.connectionChanged = { changes.incrementAndGet() } }

    var account = launch()
        private set

    fun relaunch() {
        secrets.end()
        account.close()
        trouble?.revive()
        secrets = Secrets()
        account = launch()
    }

    val state: CloudAccountState get() = account.state.value

    /** As a user who writes the kit down and proves it. */
    suspend fun saveKit() = account.confirmKit(account.revealKit().code.takeLast(9))

    suspend fun signIn(account: FakeCloudServer.Account) = this.account.signIn(account.key, chooser)

    /** The key this device has for [library]. */
    fun key(library: UUID): ByteArray? = CloudKeyStore(storage).material(CloudLibraryAddress(fake.origin, fake.instance, library))

    /** Both the server and this device agree on the key of [library]. */
    fun assertHasKeyOf(library: UUID) {
        val material = assertNotNull(key(library), "no key")
        assertContentEquals(fake.authority(library), LibraryActionAuthority.publicKey(material, fake.origin, fake.instance, library))
    }

    /** As a user who repeats what did not work, and starts the app again after it was gone. */
    suspend fun insisting(isDone: () -> Boolean, act: suspend (CloudAccount) -> Unit) {
        var last: Throwable? = null
        repeat(8) {
            try {
                account.refresh()
                if (isDone()) return
                act(account)
            } catch (failure: CloudAccountFailure) {
                last = failure
            } catch (death: ProcessDeath) {
                last = death
            }
            if (trouble?.isDead == true) relaunch()
        }
        account.refresh()
        if (!isDone()) throw AssertionError("never got there: $state", last)
    }
}

internal suspend fun assertProblem(problem: CloudProblem, work: suspend () -> Unit): CloudAccountFailure {
    val failure = assertFailsWith<CloudAccountFailure> { work() }
    assertEquals(problem, failure.problem)
    return failure
}

/** What is done in the background after an answer. */
internal suspend fun eventually(message: () -> String, condition: () -> Boolean) {
    val end = System.nanoTime() + 3_000_000_000
    while (System.nanoTime() < end) {
        if (condition()) return
        delay(10)
    }
    throw AssertionError(message())
}
