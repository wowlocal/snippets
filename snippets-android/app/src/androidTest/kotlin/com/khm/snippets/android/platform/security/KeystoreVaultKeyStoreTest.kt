package com.khm.snippets.android.platform.security

import android.app.KeyguardManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.data.fake.FakeDiagnosticsArchive
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticStorageArea
import com.khm.snippets.core.diagnostics.DiagnosticStorageState
import com.khm.snippets.core.vault.KeyPresence
import com.khm.snippets.core.vault.KeyStorageAvailability
import com.khm.snippets.core.vault.VaultKeyStoreException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The vault key store on the emulator's real Keystore, with a real screen lock. */
@RunWith(AndroidJUnit4::class)
class KeystoreVaultKeyStoreTest {
    @get:Rule val screenLock = ScreenLock()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(context.noBackupFilesDir, "keys-test")
    private val keys = KeystoreKeys()
    private val diagnostics = FakeDiagnosticsArchive()
    private val key = ByteArray(32) { (it * 7).toByte() }
    private val other = ByteArray(32) { (it * 3 + 1).toByte() }

    private fun store(binding: AuthenticationBinding = AuthenticationBinding.forSdk()) = KeystoreVaultKeyStore(
        folder, { context.getSystemService(KeyguardManager::class.java).isDeviceSecure }, diagnostics, binding, keys,
    )

    @After
    fun removeEverything() {
        folder.deleteRecursively()
        keys.aliases(KeystoreVaultKeyStore.ALIAS_ROOT).forEach(keys::delete)
    }

    /** Longer than the key accepts an authentication for. */
    private fun outliveTheAuthentication() = Thread.sleep((KeystoreKeys.AUTHENTICATION_VALIDITY_SECONDS + 2) * 1_000L)

    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun storingNeedsNoAuthenticationAndReadingDoes() {
        outliveTheAuthentication()
        store().store(key, KID)
        assertEquals(KeyPresence.PRESENT, store().presence(KID))
        assertThrows(VaultKeyStoreException.AuthenticationRequired::class.java) { store().load(KID) }
        screenLock.authenticate()
        assertArrayEquals(key, store().load(KID))
        outliveTheAuthentication()
        assertThrows(VaultKeyStoreException.AuthenticationRequired::class.java) { store().load(KID) }
        // Presence never needs the owner.
        assertEquals(KeyPresence.PRESENT, store().presence(KID))
    }

    /** API 28-29: the prompt of the vault session is the only gate, and the file says so for the upgrade. */
    @Test
    @SdkSuppress(maxSdkVersion = 29)
    fun beforeAndroid11TheKeyIsNotBoundToAnAuthentication() {
        store().store(key, KID)
        outliveTheAuthentication()
        assertArrayEquals(key, store().load(KID))
        assertEquals(KeystoreVaultKeyStore.VERSION_APP_GATE, folder.listFiles()!!.single().readBytes().first().toInt())
    }

    /** And so it outlives the screen lock, without which nothing is stored and the session opens nothing. */
    @Test
    @SdkSuppress(maxSdkVersion = 29)
    fun beforeAndroid11TheKeyOutlivesTheScreenLock() {
        store().store(key, KID)
        screenLock.clear()
        assertEquals(KeyStorageAvailability.NO_DEVICE_CREDENTIAL, store().availability())
        assertThrows(VaultKeyStoreException.Unavailable::class.java) { store().store(other, KID) }
        screenLock.set()
        assertEquals(KeyStorageAvailability.AVAILABLE, store().availability())
        assertEquals(KeyPresence.PRESENT, store().presence(KID))
        assertArrayEquals(key, store().load(KID))
    }

    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun removingTheScreenLockMakesTheKeyAbsentForGood() {
        store().store(key, KID)
        screenLock.clear()
        assertEquals(KeyStorageAvailability.NO_DEVICE_CREDENTIAL, store().availability())
        assertEquals(KeyPresence.ABSENT, store().presence(KID))
        assertThrows(VaultKeyStoreException.NotFound::class.java) { store().load(KID) }
        assertThrows(VaultKeyStoreException.Unavailable::class.java) { store().store(key, KID) }
        assertTrue(DiagnosticEvent.StorageState(DiagnosticStorageArea.VAULT_KEY, DiagnosticStorageState.INVALIDATED) in diagnostics.events)

        // A new lock does not bring the old key back; storing it again (recovery) does.
        screenLock.set()
        assertEquals(KeyStorageAvailability.AVAILABLE, store().availability())
        assertEquals(KeyPresence.ABSENT, store().presence(KID))
        store().store(key, KID)
        screenLock.authenticate()
        assertArrayEquals(key, store().load(KID))
        assertEquals("the pair of the lost key is gone", 2, keys.aliases(KeystoreVaultKeyStore.ALIAS_ROOT).size)
    }

    @Test
    fun storeReplacesInPlaceAndAddIfAbsentKeepsTheFirst() {
        screenLock.authenticate()
        assertArrayEquals(key, store().addIfAbsent(key, KID))
        assertArrayEquals(key, store().addIfAbsent(other, KID))
        store().store(other, KID)
        assertArrayEquals(other, store().load(KID))
        assertEquals(1, folder.listFiles().orEmpty().size)
        assertEquals(2, keys.aliases(KeystoreVaultKeyStore.ALIAS_ROOT).size)
    }

    @Test
    fun keysOfDifferentVaultsDoNotTouchEachOther() {
        screenLock.authenticate()
        store().store(key, KID)
        store().store(other, "another-vault")
        store().delete(KID)
        store().delete(KID)
        assertEquals(KeyPresence.ABSENT, store().presence(KID))
        assertThrows(VaultKeyStoreException.NotFound::class.java) { store().load(KID) }
        assertArrayEquals(other, store().load("another-vault"))
    }

    @Test
    fun aFreshInstallHasNoKeyAndDeletingOneSucceeds() {
        folder.deleteRecursively()
        assertEquals(KeyPresence.ABSENT, store().presence(KID))
        store().delete(KID)
    }

    @Test
    fun anAlteredFileIsPresentAndUnavailableNeverAbsent() {
        store().store(key, KID)
        screenLock.authenticate()
        val file = folder.listFiles()!!.single()
        val original = file.readBytes()
        // The last byte is the tag; byte 1 names the generation; a short file is no file of ours.
        for (altered in listOf(original.flipped(original.lastIndex), original.copyOf(20))) {
            file.writeBytes(altered)
            assertThrows(VaultKeyStoreException.Unavailable::class.java) { store().load(KID) }
            assertFalse(store().presence(KID) == KeyPresence.ABSENT)
        }
        // The key in hand replaces a damaged file.
        store().store(key, KID)
        assertArrayEquals(key, store().load(KID))
    }

    @Test
    fun aFileMovedToAnotherVaultDoesNotOpen() {
        screenLock.authenticate()
        store().store(key, KID)
        store().store(other, "another-vault")
        val files = folder.listFiles()!!.sortedBy { it.name }
        val first = files[0].readBytes()
        files[0].writeBytes(files[1].readBytes())
        files[1].writeBytes(first)
        for (id in listOf(KID, "another-vault")) {
            // The generation it names belongs to the other vault: that key is not this vault's.
            assertThrows(VaultKeyStoreException::class.java) { store().load(id) }
        }
    }

    @Test
    fun aFolderThatCannotBeReadIsUnknown() {
        folder.deleteRecursively()
        folder.writeText("in the way")
        assertEquals(KeyPresence.UNKNOWN, store().presence(KID))
        assertThrows(VaultKeyStoreException.Unavailable::class.java) { store().load(KID) }
    }

    @Test
    fun onlyThirtyTwoBytesAreAKey() {
        assertThrows(VaultKeyStoreException.InvalidKeyLength::class.java) { store().store(ByteArray(31), KID) }
        assertThrows(VaultKeyStoreException.InvalidKeyLength::class.java) { store().addIfAbsent(ByteArray(33), KID) }
        assertEquals(KeyPresence.ABSENT, store().presence(KID))
    }

    /** What API 28-29 write, and the upgrade to API 30 that binds it. */
    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun anUnboundKeyIsBoundWhenItIsFirstOpenedAfterAnUpgrade() {
        val old = store(AuthenticationBinding.AppGate)
        old.store(key, KID)
        outliveTheAuthentication()
        assertArrayEquals(key, old.load(KID))
        assertArrayEquals(key, store().load(KID))
        assertThrows(VaultKeyStoreException.AuthenticationRequired::class.java) { store().load(KID) }
        screenLock.authenticate()
        assertArrayEquals(key, store().load(KID))
    }

    @Test
    fun theFileHoldsNeitherTheKeyNorItsName() {
        store().store(key, KID)
        val file = folder.listFiles()!!.single()
        val bytes = file.readBytes()
        assertFalse((0..bytes.size - 32).any { bytes.copyOfRange(it, it + 32).contentEquals(key) })
        assertFalse(KID in file.name)
        assertTrue(keys.aliases(KeystoreVaultKeyStore.ALIAS_ROOT).none { KID in it })
    }

    private fun ByteArray.flipped(index: Int) = copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }

    private companion object {
        const val KID = "vault-under-test"
    }
}
