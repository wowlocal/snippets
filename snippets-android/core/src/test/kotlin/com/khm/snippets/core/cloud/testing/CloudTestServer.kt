package com.khm.snippets.core.cloud.testing

import com.khm.snippets.core.cloud.CloudAccount
import com.khm.snippets.core.cloud.CloudFeature
import com.khm.snippets.core.cloud.CloudSecretStore
import com.khm.snippets.core.vault.VaultAuthenticator
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay

/** [FakeCloudServer] for the tests of `:app`, which cannot see what is internal here. Operations are named as there. */
class CloudTestServer : Closeable {
    private val fake = FakeCloudServer()

    val origin: String get() = fake.origin.text
    val feature: CloudFeature get() = fake.feature

    /** A device's account at this server. Waiting between two polls takes hardly any time. */
    fun device(secrets: CloudSecretStore, owner: VaultAuthenticator, background: CoroutineDispatcher = Dispatchers.IO): CloudAccount =
        CloudAccount(fake.http(), secrets, owner, background, fake::now) { delay(2) }

    /** An account with one empty library. The answer is its key as the user would type it. */
    fun newAccount(): String = fake.account().also { if (fake.libraries(it).isEmpty()) fake.newLibrary(it) }.key
    fun addLibrary(accountKey: String): UUID = fake.newLibrary(fake.accountOf(accountKey))
    fun libraries(accountKey: String): List<UUID> = fake.libraries(fake.accountOf(accountKey))

    /** [role] is `owner`, `writer` or `reader`. */
    fun setRole(library: UUID, accountKey: String, role: String) = fake.setRole(library, fake.accountOf(accountKey), role)

    fun endSessions(accountKey: String) = fake.endSessions(fake.accountOf(accountKey))
    fun refuseAccount(accountKey: String, isRefused: Boolean = true) {
        fake.accountOf(accountKey).isRefused = isRefused
    }
    fun liveSessions(): Int = fake.liveSessions()
    fun recordCount(library: UUID): Int = fake.recordCount(library)

    /** How often a Recovery Kit was made for [library]; `null` before the first. */
    fun kitVersion(library: UUID): Int? = fake.recoveryVersion(library)

    /** The clock of the server and of its devices goes on. */
    fun pass(seconds: Long) {
        fake.skewSeconds += seconds
    }

    val requests: Int get() = fake.calls.size
    fun count(operation: String): Int = fake.count(operation)

    fun refuse(operation: String, status: Int, code: String, retryAfter: Int? = null, times: Int = 1) =
        fake.plan(FakeCloudServer.Fault.Refuse(status, code, retryAfter), operation, times)

    /** The connection breaks: before the request is carried out, or before its answer arrives. */
    fun loseRequest(operation: String, times: Int = 1) = fake.plan(FakeCloudServer.Fault.LostRequest, operation, times)
    fun loseAnswer(operation: String) = fake.plan(FakeCloudServer.Fault.LostAnswer, operation)

    /** The next request of [operation] waits until the answer of this is closed. */
    fun hold(operation: String): Held = FakeCloudServer.Fault.Hold().let { hold ->
        fake.plan(hold, operation)
        Held(hold.reached, hold::release)
    }

    class Held(val reached: CountDownLatch, private val release: () -> Unit) : Closeable {
        override fun close() = release()
    }

    override fun close() = fake.close()
}
