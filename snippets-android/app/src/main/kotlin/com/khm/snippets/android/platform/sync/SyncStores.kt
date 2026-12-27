package com.khm.snippets.android.platform.sync

import com.khm.snippets.android.platform.DurableMapFile
import com.khm.snippets.android.platform.security.SecretRead
import com.khm.snippets.android.platform.security.SecretStore
import com.khm.snippets.android.platform.security.SecretStoreException
import com.khm.snippets.core.cloud.CloudSecretStore
import com.khm.snippets.core.git.GitSecretStore
import com.khm.snippets.core.git.GitSettingsStore
import com.khm.snippets.core.git.GitSshTrustedKeys
import com.khm.snippets.core.icloud.ICloudSession
import com.khm.snippets.core.icloud.ICloudSessionStore
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import java.io.File
import java.io.IOException

/**
 * Library keys and the access token in the app's [SecretStore].
 *
 * A secret that can never be opened again reads as absent: the library is then opened with its
 * recovery code, and storing the key replaces what is there. A store that cannot answer *now* is
 * an error, because "no key" would make the setup ask for a code that is not needed.
 */
class AppGitSecretStore(private val secrets: SecretStore) : GitSecretStore {
    override fun load(name: String): ByteArray? = secrets.load(PREFIX + name)
    override fun store(name: String, secret: ByteArray) = asIo { secrets.write(PREFIX + name, secret) }
    override fun delete(name: String) = asIo { secrets.remove(PREFIX + name) }

    private companion object {
        const val PREFIX = "git."
    }
}

/**
 * A [DurableMapFile] whose content the user can enter again. A damaged one is read as empty, so
 * that this is possible, and [isLost] says so: nobody may take it for "never saved" in silence. The
 * file stays as it is until something new is saved. One that cannot be read *now* is still an error.
 */
class ReplaceableMapFile(file: File) {
    private val map = DurableMapFile(file)

    /** What was saved is gone. Known after the first [load], and true until the process ends. */
    @Volatile var isLost: Boolean = false
        private set

    @Throws(IOException::class)
    fun load(): Map<String, String> = try {
        map.load()
    } catch (_: DurableMapFile.Damaged) {
        isLost = true
        emptyMap()
    }

    @Throws(IOException::class)
    fun save(values: Map<String, String>) = map.save(values)
}

/** Which library this device is connected to. Not secret, but nobody's business: in no backup. */
class FileGitSettingsStore(file: File) : GitSettingsStore {
    private val map = ReplaceableMapFile(file)

    @Volatile private var isReplaced = false

    /** Nothing is connected although something was, and nothing has been connected since. */
    val isLost: Boolean get() = map.isLost && !isReplaced
    override fun load(): Map<String, String> = map.load()
    override fun save(values: Map<String, String>) {
        map.save(values)
        isReplaced = true
    }
}

/** The SSH host keys the user confirmed. */
class FileGitTrustedKeys(file: File) : GitSshTrustedKeys {
    private val map = ReplaceableMapFile(file)

    /** Hosts the user had confirmed are unknown again, and a key that has changed since cannot be told. */
    val isLost: Boolean get() = map.isLost
    override fun load(): Map<String, String> = map.load()
    override fun save(keys: Map<String, String>) = map.save(keys)
}

/** The iCloud web session: `identity(32 bytes) ‖ token`, one secret, so the two are always replaced together. */
class AppICloudSessionStore(private val secrets: SecretStore) : ICloudSessionStore {
    override fun load(): ICloudSession? {
        val record = secrets.load(NAME) ?: return null
        try {
            if (record.size <= IDENTITY_BYTES) return null
            return ICloudSession(
                webToken = String(record, IDENTITY_BYTES, record.size - IDENTITY_BYTES, Charsets.UTF_8),
                identity = SyncAccountIdentity(record.copyOf(IDENTITY_BYTES)),
            )
        } finally {
            record.fill(0)
        }
    }

    override fun save(session: ICloudSession) {
        val record = session.identity.data + session.webToken.toByteArray(Charsets.UTF_8)
        try {
            asIo { secrets.write(NAME, record) }
        } finally {
            record.fill(0)
        }
    }

    override fun clear() = asIo { secrets.remove(NAME) }

    private companion object {
        const val NAME = "icloud.web-session"
        const val IDENTITY_BYTES = 32
    }
}

/**
 * The account and the library key of Snippets Cloud in the app's [SecretStore], which is in no backup
 * and no transfer to another device.
 *
 * Something that can never be opened again is not the same as nothing: it is handed on as an empty
 * record, which nobody ever stored. A sign-in then shows as unreadable, and is reset only by the
 * user; for a library key it means that this device has none, and never that the library has none.
 */
class AppCloudSecretStore(private val secrets: SecretStore) : CloudSecretStore {
    override fun load(name: String): ByteArray? = when (val read = secrets.read(PREFIX + name)) {
        is SecretRead.Found -> read.value
        SecretRead.Absent -> null
        SecretRead.Damaged -> ByteArray(0)
        SecretRead.Unavailable -> throw IOException("the secret store does not answer")
    }

    override fun store(name: String, secret: ByteArray) = asIo { secrets.write(PREFIX + name, secret) }
    override fun delete(name: String) = asIo { secrets.remove(PREFIX + name) }

    private companion object {
        const val PREFIX = "snippets-cloud."
    }
}

@Throws(IOException::class)
internal fun SecretStore.load(name: String): ByteArray? = when (val read = read(name)) {
    is SecretRead.Found -> read.value
    SecretRead.Absent, SecretRead.Damaged -> null
    SecretRead.Unavailable -> throw IOException("the secret store does not answer")
}

@Throws(IOException::class)
internal inline fun asIo(change: () -> Unit) = try {
    change()
} catch (failure: SecretStoreException) {
    throw IOException("the secret could not be saved", failure)
}
