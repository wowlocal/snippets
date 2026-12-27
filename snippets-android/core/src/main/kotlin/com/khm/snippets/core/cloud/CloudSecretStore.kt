package com.khm.snippets.core.cloud

import java.io.IOException

/**
 * The two secrets Snippets Cloud keeps on this device, by name: the state of the account (sign-in,
 * chosen library, unfinished steps) and the library's key. The app implements it on storage
 * encrypted under the Android Keystore and excluded from backup.
 *
 * Every function may block and may be called from any thread. A failure is an [IOException] and
 * never looks like absence. [store] replaces in place: when it throws, the previous value is still
 * there; when it returns, the secret survives a crash of the device, because requests that cannot
 * be taken back are sent on the strength of it. [delete] of an absent name succeeds. Arrays passed
 * in are not kept; arrays returned belong to the caller, who may wipe them.
 */
interface CloudSecretStore {
    @Throws(IOException::class)
    fun load(name: String): ByteArray?

    @Throws(IOException::class)
    fun store(name: String, secret: ByteArray)

    @Throws(IOException::class)
    fun delete(name: String)

    /** For tests and previews. */
    class InMemory : CloudSecretStore {
        private val secrets = HashMap<String, ByteArray>()

        val names: Set<String> get() = synchronized(secrets) { secrets.keys.toSet() }
        override fun load(name: String): ByteArray? = synchronized(secrets) { secrets[name]?.copyOf() }
        override fun store(name: String, secret: ByteArray): Unit = synchronized(secrets) { secrets[name] = secret.copyOf() }
        override fun delete(name: String): Unit = synchronized(secrets) { secrets.remove(name)?.fill(0) }
    }
}
