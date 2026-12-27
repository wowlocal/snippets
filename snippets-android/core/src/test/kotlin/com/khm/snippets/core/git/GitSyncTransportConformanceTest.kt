package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.NonceSource
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.sshTransport
import com.khm.snippets.core.git.testing.transport
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportConformanceTest
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.SnippetCryptoSealer
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireFixtures
import com.khm.snippets.core.wire.WireIdentity
import com.khm.snippets.core.wire.WireRecord
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After

/** The transport contract over a real repository. Each transport gets its own, and a second device writes to it. */
abstract class GitSyncTransportConformanceTest(private val mode: GitLibraryMode) : SyncTransportConformanceTest() {
    private val fixtures = ArrayList<GitFixture>()
    private val peers = HashMap<SyncTransport, GitSyncTransport>()

    protected abstract fun device(fixture: GitFixture, name: String): GitSyncTransport

    override fun newTransport(): SyncTransport {
        val fixture = GitFixture().also { fixtures.add(it) }
        val transport = device(fixture, "a")
        runBlocking { transport.initializeRepository(mode = mode) }
        peers[transport] = device(fixture, "peer")
        return transport
    }

    override suspend fun writeFromAnotherDevice(transport: SyncTransport, records: List<WireRecord>) =
        submitAsPeer(peers.getValue(transport), records)

    /** Real sockets and processes need real time. */
    override fun runConformance(block: suspend CoroutineScope.() -> Unit) = runBlocking { block() }

    override val emptyBatchFailure = SyncTransportFailure.Rejected(SyncRejection.Permanent("invalid_batch_size"))

    @After fun closeFixtures() = fixtures.forEach { it.close() }
}

class GitEncryptedTransportConformanceTest : GitSyncTransportConformanceTest(GitLibraryMode.ENCRYPTED) {
    override fun device(fixture: GitFixture, name: String) = fixture.transport(name)

    /** Tombstones are saves, so only someone's hand can have removed the record. */
    override val orphanUpdateFailure = SyncTransportFailure.RemoteDataReset("git_record_removed")
}

/** The same library over SSH framing. */
class GitSshTransportConformanceTest : GitSyncTransportConformanceTest(GitLibraryMode.ENCRYPTED) {
    override fun device(fixture: GitFixture, name: String) = fixture.sshTransport(name)
    override val orphanUpdateFailure = SyncTransportFailure.RemoteDataReset("git_record_removed")
}

class GitPlainTextTransportConformanceTest : GitSyncTransportConformanceTest(GitLibraryMode.PLAIN_TEXT) {
    /**
     * A Markdown file is sealed afresh every time it is read. The suite compares blobs byte
     * for byte, so its sealer derives the nonce from what it seals: equal envelopes give
     * equal blobs. For tests only.
     */
    private class ContentNonceSealer(private val keyring: SnippetCrypto.Keyring) : BlobSealer {
        private fun sealer(nonces: NonceSource) = SnippetCryptoSealer(keyring, SyncKeyMaterial.SCOPE_ID, nonces)

        override fun seal(plaintext: ByteArray, identity: WireIdentity): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256").digest(Bytes.concat(Uuids.toBytes(identity.id), plaintext))
            return sealer { digest.copyOf(12) }.seal(plaintext, identity)
        }

        override fun open(ciphertext: ByteArray, identity: WireIdentity): ByteArray =
            sealer(NonceSource.System).open(ciphertext, identity)
    }

    private val contentSealer = ContentNonceSealer(SnippetCrypto.Keyring(WireFixtures.filled(0x51, 32), WireFixtures.filled(0x52, 32)))

    override fun device(fixture: GitFixture, name: String) = fixture.transport(name, plainText = GitPlainCodec(contentSealer))

    override fun record(index: Int, revision: Int, deleted: Boolean): WireRecord =
        WireCodec.seal(WireCodec.open(super.record(index, revision, deleted), sealer), contentSealer)

    /** People delete Markdown files, so an edit of one that is gone meets the deletion and records it. */
    override val orphanUpdateRecordsADeletion = true
}
