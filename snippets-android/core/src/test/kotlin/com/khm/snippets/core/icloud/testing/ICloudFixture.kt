package com.khm.snippets.core.icloud.testing

import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.icloud.CloudKitAccount
import com.khm.snippets.core.icloud.CloudKitEnvironment
import com.khm.snippets.core.icloud.CloudKitHttpEngine
import com.khm.snippets.core.icloud.CloudKitSchema
import com.khm.snippets.core.icloud.CloudKitWebClient
import com.khm.snippets.core.icloud.ICloudKeyCheck
import com.khm.snippets.core.icloud.ICloudSession
import com.khm.snippets.core.icloud.ICloudSessionStore
import com.khm.snippets.core.icloud.ICloudTransport
import com.khm.snippets.core.icloud.OkHttpCloudKitHttpEngine
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.SnippetCryptoSealer
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireFixtures
import com.khm.snippets.core.wire.WireRecord
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** The session as a phone's storage would hold it, with a history and switches for its failures. */
internal class MemorySessionStore(@Volatile var stored: ICloudSession? = null) : ICloudSessionStore {
    @Volatile var failSaves = false
    @Volatile var failLoads = false
    val saved = CopyOnWriteArrayList<String>()

    override fun load(): ICloudSession? {
        if (failLoads) throw IOException("injected")
        return stored
    }

    override fun save(session: ICloudSession) {
        if (failSaves) throw IOException("injected")
        saved.add(session.webToken)
        stored = session
    }

    override fun clear() {
        stored = null
    }
}

/** One phone against a [FakeCloudKit]. */
internal class ICloudPhone(
    val fake: FakeCloudKit,
    private val folder: File,
    user: String? = FakeCloudKit.DEVICE_USER,
    engine: CloudKitHttpEngine? = null,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Closeable {
    val sessions = MemorySessionStore(
        user?.let { ICloudSession(fake.signIn(it), CloudKitAccount.identity(CloudKitEnvironment.PRODUCTION, it)) },
    )
    val engine: CloudKitHttpEngine = engine ?: OkHttpCloudKitHttpEngine(allowsCleartext = true)

    /** The waits that were asked for. None of them takes time. */
    val waits = CopyOnWriteArrayList<Long>()
    val client = CloudKitWebClient(
        CloudKitEnvironment.PRODUCTION, FakeCloudKit.API_TOKEN, sessions, this.engine, fake.origin, dispatcher, { waits.add(it) },
    )
    val stateDirectory = File(folder, "state").apply { mkdirs() }

    /** A new transport, as after a restart or a change of keys. */
    fun transport(sealer: BlobSealer = LIBRARY_KEY, dispatcher: CoroutineDispatcher = Dispatchers.IO) = ICloudTransport(
        client, ICloudKeyCheck.of(sealer), stateDirectory, File(folder, "tmp"), dispatcher, { waits.add(it) },
    )

    override fun close() = client.close()
}

internal class ICloudFixture(withLibrary: Boolean = true) : Closeable {
    val fake = FakeCloudKit().apply { if (withLibrary) createZone(CloudKitSchema.LIBRARY_ZONE) }
    private val folder: File = Files.createTempDirectory("icloud").toFile()
    private val phones = ArrayList<ICloudPhone>()

    fun phone(
        user: String? = FakeCloudKit.DEVICE_USER, engine: CloudKitHttpEngine? = null, dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): ICloudPhone = ICloudPhone(fake, File(folder, "phone-${phones.size}"), user, engine, dispatcher).also { phones.add(it) }

    /** Another device saves these records, whatever is there. */
    fun writeAsAppleDevice(vararg records: WireRecord) {
        for (record in records) fake.put(record.id.toString(), FakeCloudKit.fields(record.rev, record.deleted, record.blob))
    }

    override fun close() {
        phones.forEach { it.close() }
        fake.close()
        folder.deleteRecursively()
    }
}

internal val LIBRARY_KEY: SnippetCryptoSealer = sealerOf(0x51)

internal fun sealerOf(fill: Int) =
    SnippetCryptoSealer(SnippetCrypto.Keyring(WireFixtures.filled(fill, 32), WireFixtures.filled(0x52, 32)), SyncKeyMaterial.SCOPE_ID)

/** Record [index] in its [revision], sealed for real. */
internal fun sealed(index: Int, revision: Int = 0, deleted: Boolean = false, sealer: BlobSealer = LIBRARY_KEY, content: String? = null): WireRecord {
    val live = SyncEnvelope.plain(
        WireFixtures.snippet(index, content = content ?: "record $index, revision $revision"),
        hlc = WireFixtures.clock(1_000L + revision, counter = index), origin = WireFixtures.THIS_DEVICE,
    )
    val envelope = if (deleted) live.tombstoned(WireFixtures.clock(2_000L + revision, counter = index), WireFixtures.THIS_DEVICE) else live
    return WireCodec.seal(envelope, sealer)
}

/** Real sockets need real time. */
internal fun live(block: suspend ICloudFixture.() -> Unit) = ICloudFixture().use { runBlocking { withTimeout(60_000) { it.block() } } }
