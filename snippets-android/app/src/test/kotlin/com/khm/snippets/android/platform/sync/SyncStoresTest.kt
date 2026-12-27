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
import com.khm.snippets.core.git.GitSetupForm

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

    @Test
    fun aLostConnectionIsToldUntilThereIsANewOne() {
        val memory = MemorySecretStore()
        assertFalse(services(memory).isConnectionLost)
        file.parentFile!!.mkdirs()
        file.writeText("{")
        val services = services(memory)
        assertNull(services.connection.coordinates())
        assertTrue(services.isConnectionLost)
        assertEquals("the file is replaced only by something new", "{", file.readText())
        val settings = FileGitSettingsStore(file)
        settings.load()
        assertTrue(settings.isLost)
        settings.save(mapOf("branch" to "main"))
        assertFalse(settings.isLost)
        assertEquals("main", FileGitSettingsStore(file).load()["branch"])
    }

    @Test
    fun aLostListOfHostsIsReplacedByTheNextConfirmation() {
        val hosts = File(folder.root, "ssh-hosts.json").apply { writeText("[]") }
        val keys = FileGitTrustedKeys(hosts)
        assertEquals(emptyMap<String, String>(), keys.load())
        assertTrue(keys.isLost)
        keys.save(mapOf("git.example" to "key"))
        assertTrue("the other hosts are still unknown for that reason", keys.isLost)
        val next = FileGitTrustedKeys(hosts)
        assertEquals(mapOf("git.example" to "key"), next.load())
        assertFalse(next.isLost)
    }

    @Test
    fun anAddressIsKeptWithoutWhatMayBeAPassword() {
        for ((typed, kept) in listOf(
            "https://github.com/me/library.git" to "https://github.com/me/library.git",
            "https://me:token@github.com/me/library" to "https://github.com/me/library",
            "https://token@github.com/me/library" to "https://github.com/me/library",
            "https://me:to@ken@github.com/me/library" to "https://github.com/me/library",
            "https://me:to/ken@github.com/me/library" to "",
            "https://me:token" to "",
            "https://git.example:8443/me/library?private_token=token#token" to "https://git.example:8443/me/library",
            "me:token@github.com/me/library" to "github.com/me/library",
            "git@github.com:me/library.git" to "git@github.com:me/library.git",
            "ssh://git:token@git.example:2222/me/library" to "ssh://git@git.example:2222/me/library",
            "https://[::1]:8443/me/library" to "https://[::1]:8443/me/library",
        )) assertEquals(typed, kept, GitFlowStore.withoutSecrets(typed))
    }

    @Test
    fun theUnseenCodeBelongsToOneLibrary() {
        fun id(address: String, branch: String = "main") = GitFlowStore.libraryId(GitSetupForm(address, branch, "", ""), false)!!
        val https = id("https://github.com/me/library.git")
        assertEquals(https, id("git@github.com:me/library"))
        assertTrue(https != id("https://github.com/me/library", "other") && https != id("https://github.com/me/second"))
        assertNull(GitFlowStore.libraryId(GitSetupForm("not an address", "main", "", ""), false))
        val file = File(folder.root, "setup.json")
        GitFlowStore(file).setCodeUnseen(https, true)
        val store = GitFlowStore(file)
        assertTrue(store.isCodeUnseen(https) && store.isCodeUnseen)
        assertFalse(store.isCodeUnseen(id("https://github.com/me/second")))
        assertFalse("the file names no repository", "library" in file.readText())
        store.setCodeUnseen(https, false)
        assertFalse(store.isCodeUnseen)
    }

    private fun services(secrets: SecretStore) = GitServices(secrets, file.parentFile!!, File(folder.root, "scratch"))

    /** What can never be read again is a sign-in to be reset by the user, and not a device that was never signed in. */
    @Test
    fun aDamagedCloudSignInIsNotNothing() {
        val secrets = MemorySecretStore()
        val cloud = AppCloudSecretStore(secrets)
        assertNull(cloud.load("account"))
        cloud.store("account", byteArrayOf(1, 2))
        assertArrayEquals(byteArrayOf(1, 2), cloud.load("account"))
        assertEquals(setOf("snippets-cloud.account"), secrets.names)

        secrets.damage()
        assertArrayEquals(ByteArray(0), cloud.load("account"))
        cloud.delete("account")
        assertNull(cloud.load("account"))

        secrets.isAvailable = false
        assertThrows(IOException::class.java) { cloud.load("account") }
        assertThrows(IOException::class.java) { cloud.store("account", byteArrayOf(1)) }
        assertThrows(IOException::class.java) { cloud.delete("account") }
    }
}
