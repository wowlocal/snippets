package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.git.testing.FaultySecretStore
import com.khm.snippets.core.git.testing.FaultySettingsStore
import java.io.IOException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the saved connection hands to whom: `testTokenIsBoundToItsRepository…` in `GitSyncSettingsMacTests.swift`, and the key records of `GitSyncKeyStore.swift`. */
class GitLibraryConnectionTest {
    private val secrets = FaultySecretStore()
    private val settings = FaultySettingsStore()
    private val connection = GitLibraryConnection(settings, secrets)

    private fun coordinates(
        address: String = "https://git.example.com:8443/me/library.git", branch: String = "main", username: String = "me",
        dataset: UUID = DATASET, mode: GitLibraryMode = GitLibraryMode.ENCRYPTED,
    ) = GitCoordinates(GitRepositoryLocation.parse(address), branch, username, dataset, mode)

    @Test fun whatIsSavedIsReadBack() {
        assertNull(connection.coordinates())
        for (saved in listOf(
            coordinates(), coordinates(mode = GitLibraryMode.PLAIN_TEXT), coordinates("https://h.example/a%20b/\u00fc", "deep/branch"),
            coordinates("git@github.com:me/lib.git", username = ""), coordinates("ssh://me@h:2222/~/lib", username = ""),
        )) {
            connection.save(saved, "a \"token\" \\ with ünusual characters")
            assertEquals(saved, connection.coordinates())
            assertEquals(if (saved.usesSsh) null else "a \"token\" \\ with ünusual characters", connection.token(saved))
        }
        connection.remove()
        assertNull(connection.coordinates())
        assertEquals(emptySet(), secrets.names)
    }

    /** The token belongs to the exact address and user: not to another port, scheme spelling, repository or account. */
    @Test fun aTokenIsOnlyForItsExactAddressAndUser() {
        val saved = coordinates()
        connection.save(saved, "secret")
        for (other in listOf(
            coordinates("https://git.example.com/me/library.git"), coordinates("https://git.example.com:8443/me/library"),
            coordinates("https://git.example.com:8443/me/elsewhere.git"), coordinates("https://evil.example:8443/me/library.git"),
            coordinates(username = "you"), coordinates("git@git.example.com:me/library.git", username = ""),
        )) assertNull(connection.token(other), other.repository.spec)
        // The branch and the library do not matter to it.
        assertEquals("secret", connection.token(coordinates(branch = "other", dataset = UUID.randomUUID())))
    }

    /** The process died between the two writes, in either order of what matters: no credential reaches another host. */
    @Test fun aCrashBetweenTokenAndCoordinatesSendsNoCredentialElsewhere() {
        val old = coordinates()
        val new = coordinates("https://other.example/me/library")
        connection.save(old, "old-token")
        val before = settings.load()
        connection.save(new, "new-token")
        settings.save(before)
        assertEquals(old, connection.coordinates())
        assertNull(connection.token(old))
    }

    @Test fun aFailedSaveLeavesTheOldConnectionWorking() {
        val old = coordinates()
        connection.save(old, "old-token")
        settings.failSaving = true
        assertFailsWith<IOException> { connection.save(coordinates("https://other.example/me/library"), "new-token") }
        assertFailsWith<IOException> { connection.save(coordinates("git@other.example:me/library", username = ""), null) }
        assertEquals(old, connection.coordinates())
        assertEquals("old-token", connection.token(old))
        assertFailsWith<GitRemoteConfigurationException> { connection.save(old, null) }
    }

    @Test fun damagedSettingsAreNoConnection() {
        connection.save(coordinates(), "secret")
        val good = settings.load()
        assertEquals(setOf("repository", "branch", "username", "datasetID", "mode"), good.keys)
        for ((key, value) in listOf(
            "repository" to "https://GIT.example.com:8443/me/library.git", "repository" to "not an address", "branch" to "a..b",
            "username" to "", "datasetID" to "1234", "datasetID" to DATASET.toString().uppercase(), "mode" to "snippets-future-v9",
        )) {
            settings.save(good + (key to value))
            assertNull(connection.coordinates(), "$key = $value")
        }
        for (key in good.keys) {
            settings.save(good - key)
            assertNull(connection.coordinates(), "without $key")
        }
        // Plain http is a test seam this connection was not given.
        settings.save(good + ("repository" to "http://127.0.0.1:1/me/library"))
        assertNull(connection.coordinates())
    }

    /** HTTPS and SSH addresses of one repository are one scope; another branch, repository or dataset is another. */
    @Test fun aLibraryKeyIsForItsRepositoryBranchAndDataset() {
        val keys = connection.keys
        val scope = coordinates().keyScope
        val material = GitLibraryKeys.mint()
        assertEquals(64, material.size)
        keys.install(material, scope)
        assertContentEquals(material, keys.material(scope))
        assertContentEquals(material, keys.material(coordinates("git@GIT.example.com:me/library", username = "").keyScope))
        for (other in listOf(
            coordinates(branch = "other"), coordinates("https://git.example.com/me/other"), coordinates(dataset = UUID.randomUUID()),
        )) {
            assertNull(keys.material(other.keyScope))
            assertNotEquals(scope.account, other.keyScope.account)
        }
        assertFalse(secrets.names.any { it.contains("example") || it.contains("library.git") }, "names tell nothing")
        keys.forget(scope)
        assertFalse(keys.hasMaterial(scope))
    }

    /** A record that landed under another scope's name, or is damaged, is never handed out. */
    @Test fun aKeyRecordIsCheckedAgainstItsScope() {
        val keys = connection.keys
        val mine = coordinates().keyScope
        val other = coordinates(dataset = UUID.randomUUID()).keyScope
        keys.install(Bytes.random(64), other)
        val record = secrets.load(other.account)!!
        secrets.store(mine.account, record)
        assertNull(keys.material(mine))
        for (damaged in listOf(ByteArray(0), record.copyOf(record.size - 1), record + 1, "{}".toByteArray(), ByteArray(200) { 10 })) {
            secrets.store(other.account, damaged)
            assertNull(keys.material(other))
        }
        assertFailsWith<IllegalArgumentException> { keys.install(ByteArray(32), mine) }
        val material = Bytes.random(64)
        keys.install(material, mine)
        assertContentEquals(material, keys.material(mine))
        secrets.before = { throw IOException("locked") }
        assertFailsWith<IOException> { keys.material(mine) }
        assertFalse(keys.hasMaterial(mine))
    }

    @Test fun nothingPrintsAnAddress() {
        val saved = coordinates()
        for (text in listOf("$saved", "${saved.keyScope}", "$connection", "${GitSshHost("me", "git.example.com", null)}")) {
            assertTrue("redacted" in text, text)
            assertFalse("example" in text, text)
        }
    }

    private companion object {
        val DATASET: UUID = UUID.fromString("0b1c2d3e-0000-4000-8000-00000000abcd")
    }
}
