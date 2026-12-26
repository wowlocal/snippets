package com.khm.snippets.android.testing

import com.khm.snippets.android.platform.security.SecretRead
import com.khm.snippets.android.platform.security.SecretStore
import com.khm.snippets.android.platform.security.SecretStoreException
import java.util.concurrent.ConcurrentHashMap

/** Secrets in memory, with the two ways the Keystore can fail. */
class MemorySecretStore : SecretStore {
    private val secrets = ConcurrentHashMap<String, ByteArray>()
    private val damaged = ConcurrentHashMap.newKeySet<String>()

    @Volatile var isAvailable = true

    /** Called with the name before something is stored. */
    var onWrite: (String) -> Unit = {}
    val names: Set<String> get() = secrets.keys.toSet()

    /** Everything stored can never be opened again. */
    fun damage() {
        damaged += secrets.keys
    }

    override fun read(name: String): SecretRead = when {
        !isAvailable -> SecretRead.Unavailable
        name in damaged -> SecretRead.Damaged
        else -> secrets[name]?.let { SecretRead.Found(it.copyOf()) } ?: SecretRead.Absent
    }

    override fun write(name: String, value: ByteArray) {
        if (!isAvailable) throw SecretStoreException("not available", IllegalStateException())
        onWrite(name)
        damaged -= name
        secrets[name] = value.copyOf()
    }

    override fun remove(name: String) {
        if (!isAvailable) throw SecretStoreException("not available", IllegalStateException())
        damaged -= name
        secrets.remove(name)
    }
}
