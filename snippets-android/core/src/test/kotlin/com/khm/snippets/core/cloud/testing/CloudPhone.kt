package com.khm.snippets.core.cloud.testing

import com.khm.snippets.core.cloud.CloudAccess
import com.khm.snippets.core.cloud.CloudAuthorizedHttp
import com.khm.snippets.core.cloud.CloudLibraryAddress
import com.khm.snippets.core.cloud.CloudTransport
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireFixtures
import com.khm.snippets.core.wire.WireRecord
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** An access token that is simply there, and is replaced by [renew] when the server refuses it. */
internal class FixedAccess(@Volatile var token: String, private val renew: suspend () -> String? = { null }) : CloudAccess {
    /** What the server had refused at each question; `null` for an ordinary one. */
    val asked = CopyOnWriteArrayList<String?>()

    override suspend fun token(refused: String?): String {
        asked.add(refused)
        if (refused != null) renew()?.let { token = it }
        return token
    }
}

/** A device whose user is signed in and has chosen [library]; for tests of what comes after that. */
internal class CloudPhone(
    val fake: FakeCloudServer,
    val account: FakeCloudServer.Account = fake.account(),
    val library: UUID = fake.newLibrary(account),
    limitMillis: Long = 10_000,
) {
    val address = CloudLibraryAddress(fake.origin, fake.instance, library)
    val access = FixedAccess(fake.accessToken(account)) { fake.accessToken(account) }
    val http = fake.http(limitMillis)

    /** A new transport, as after a restart. */
    fun transport(access: CloudAccess = this.access) = CloudTransport(CloudAuthorizedHttp(http, access), address)
}

internal fun cloudTest(seconds: Long = 30, test: suspend (FakeCloudServer) -> Unit) = FakeCloudServer().use { fake ->
    runBlocking { withTimeout(seconds * 1_000) { test(fake) } }
}

internal object CloudRecords {
    val sealer = com.khm.snippets.core.wire.SnippetCryptoSealer(
        com.khm.snippets.core.crypto.SnippetCrypto.Keyring(WireFixtures.filled(0x51, 32), WireFixtures.filled(0x52, 32)), "sync-v1",
    )

    fun sealed(index: Int, revision: Int = 0): WireRecord = WireCodec.seal(
        SyncEnvelope.plain(
            WireFixtures.snippet(index, content = "record $index, revision $revision"),
            hlc = WireFixtures.clock(1_000L + revision, counter = index), origin = WireFixtures.THIS_DEVICE,
        ),
        sealer,
    )
}
