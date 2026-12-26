package com.khm.snippets.android.platform.sync

import com.khm.snippets.android.platform.DurableMapFile
import com.khm.snippets.android.platform.security.SecretStore
import com.khm.snippets.android.testing.MemorySecretStore
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.icloud.ICloudSession
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** What sync keeps on this device, on the app's own stores. */
class SyncStoresTest {
    @get:Rule val folder = TemporaryFolder()

    private val file get() = File(folder.root, "Git/connection.json")

    @Test
    fun aMapIsReplacedAsAWholeAndReadByTheNextProcess() {
        val map = DurableMapFile(file)
        assertEquals(emptyMap<String, String>(), map.load())
        map.save(mapOf("a" to "ä\n\"", "b" to ""))
        map.save(mapOf("a" to "1"))
        assertEquals(mapOf("a" to "1"), DurableMapFile(file).load())
        map.save(emptyMap())
        assertFalse(file.exists())
        assertEquals(emptyMap<String, String>(), DurableMapFile(file).load())
    }

    /** Reading a damaged file as empty would connect the device to nothing, silently. */
    @Test
    fun aDamagedFileIsAnErrorAndNotNothing() {
        file.parentFile!!.mkdirs()
        for (damage in listOf("", "{", "[]", "{\"a\":{}}")) {
            file.writeText(damage)
            assertThrows(damage, IOException::class.java) { DurableMapFile(file).load() }
        }
        file.writeText("{\"a\":\"secret-looking\"")
        val failure = assertThrows(IOException::class.java) { DurableMapFile(file).load() }
        assertFalse(failure.toString().contains("secret-looking"))
    }

    @Test
    fun aFailedSaveKeepsWhatWasThere() {
        val map = DurableMapFile(file)
        map.save(mapOf("a" to "1"))
        val parent = file.parentFile!!
        assertTrue(parent.setWritable(false))
        try {
            assertThrows(IOException::class.java) { map.save(mapOf("a" to "2")) }
            assertEquals(mapOf("a" to "1"), map.load())
        } finally {
            parent.setWritable(true)
        }
    }

    @Test
    fun aSecretStoreThatDoesNotAnswerIsNotAnEmptyOne() {
        val memory = MemorySecretStore()
        val store = AppGitSecretStore(memory)
        assertNull(store.load("key"))
        store.store("key", byteArrayOf(1, 2))
        assertArrayEquals(byteArrayOf(1, 2), store.load("key"))
        memory.isAvailable = false
        assertThrows(IOException::class.java) { store.load("key") }
        assertThrows(IOException::class.java) { store.store("key", byteArrayOf(3)) }
        memory.isAvailable = true
        assertArrayEquals(byteArrayOf(1, 2), store.load("key"))
        memory.damage()
        assertNull("what can never be read again is to be entered again", store.load("key"))
        store.delete("key")
        store.delete("key")
        assertFalse(store.isSharedBetweenDevices)
    }

    @Test
    fun theSessionIsOneSecret() {
        val memory = MemorySecretStore()
        val store = AppICloudSessionStore(memory)
        assertNull(store.load())
        val identity = SyncAccountIdentity(ByteArray(32) { it.toByte() })
        store.save(ICloudSession("token+/=", identity))
        store.load()!!.run {
            assertEquals("token+/=", webToken)
            assertEquals(identity, this.identity)
        }
        assertEquals(1, memory.names.size)
        memory.isAvailable = false
        assertThrows(IOException::class.java) { store.load() }
        memory.isAvailable = true
        store.clear()
        assertNull(store.load())
    }

    /** The connection of `:core` on these stores: another process finds it, the token only through the secret store. */
    @Test
    fun aConnectionSurvivesTheProcess() {
        val memory = MemorySecretStore()
        val services = services(memory)
        assertNull(services.connection.coordinates())
        // `save` is the setup's; what it writes is what this reads.
        FileGitSettingsStore(file).save(
            mapOf(
                "repository" to "https://github.com/me/library", "branch" to "main", "username" to "x-access-token",
                "datasetID" to "5a9d1c52-0000-4000-8000-000000000001", "mode" to GitLibraryMode.ENCRYPTED.recordProfile,
            ),
        )
        assertEquals("github.com/me/library", services(memory).connection.coordinates()!!.displayLocation)
    }

    private fun services(secrets: SecretStore) = GitServices(secrets, file.parentFile!!, File(folder.root, "scratch"))
}
