package com.khm.snippets.android.platform.security

import android.net.Uri
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.data.fake.FakeDiagnosticsArchive
import com.khm.snippets.android.testing.SecretProbeProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class KeystoreSecretStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val folder = File(context.noBackupFilesDir, "secrets-test")
    private val keys = KeystoreKeys()
    private val secret = "token-value-for-tests".toByteArray()

    private fun store() = KeystoreSecretStore(folder, FakeDiagnosticsArchive(), keys, ALIAS)
    private fun SecretStore.value(name: String) = (read(name) as SecretRead.Found).value

    @After
    fun removeEverything() {
        folder.deleteRecursively()
        keys.delete(ALIAS)
        KeystoreSecretStore(context).remove(PROBE)
    }

    @Test
    fun aSecretIsWrittenReplacedAndRemoved() {
        assertEquals(SecretRead.Absent, store().read("a"))
        store().write("a", secret)
        assertArrayEquals(secret, store().value("a"))
        store().write("a", ByteArray(0))
        assertEquals(0, store().value("a").size)
        store().write("b", secret)
        store().remove("a")
        store().remove("a")
        assertEquals(SecretRead.Absent, store().read("a"))
        assertArrayEquals(secret, store().value("b"))
        assertTrue(folder.listFiles()!!.none { "b" == it.nameWithoutExtension })
    }

    @Test
    fun theProcessThatWroteItMayDie() {
        val uri = Uri.parse("content://${context.packageName}.secret-probe")
        fun probe(method: String, extras: Bundle? = null) = context.contentResolver.call(uri, method, PROBE, extras)!!
        val writer = probe(SecretProbeProvider.METHOD_WRITE, Bundle().apply { putByteArray(SecretProbeProvider.KEY_VALUE, secret) })
            .getInt(SecretProbeProvider.KEY_PID)
        assertNotEquals(Process.myPid(), writer)
        Process.killProcess(writer)
        val deadline = System.currentTimeMillis() + 5_000
        while (File("/proc/$writer").exists() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        val reader = probe(SecretProbeProvider.METHOD_READ)
        assertNotEquals("a new process read it", writer, reader.getInt(SecretProbeProvider.KEY_PID))
        assertArrayEquals(secret, reader.getByteArray(SecretProbeProvider.KEY_VALUE))
        assertArrayEquals(secret, KeystoreSecretStore(context).value(PROBE))
    }

    @Test
    fun aLostKeystoreKeyIsDamageAndWritingStartsOver() {
        store().write("a", secret)
        keys.delete(ALIAS)
        assertEquals(SecretRead.Damaged, store().read("a"))
        store().write("a", secret)
        assertArrayEquals(secret, store().value("a"))
    }

    @Test
    fun anotherKeyOrAnAlteredFileDoesNotOpen() {
        store().write("a", secret)
        keys.delete(ALIAS)
        keys.generateUnbound(ALIAS)
        assertEquals(SecretRead.Damaged, store().read("a"))
        store().write("a", secret)
        val file = folder.listFiles()!!.single()
        val data = file.readBytes()
        for (index in listOf(0, 5, data.lastIndex)) {
            file.writeBytes(data.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() })
            assertEquals(SecretRead.Damaged, store().read("a"))
        }
        file.writeBytes(ByteArray(0))
        assertEquals(SecretRead.Damaged, store().read("a"))
    }

    @Test
    fun aFileUnderAnotherNameDoesNotOpen() {
        store().write("a", secret)
        val first = folder.listFiles()!!.single().readBytes()
        store().write("b", "other".toByteArray())
        folder.listFiles()!!.forEach { it.writeBytes(first) }
        assertArrayEquals(secret, store().value("a"))
        assertEquals(SecretRead.Damaged, store().read("b"))
    }

    @Test
    fun aFolderThatCannotBeReadIsUnavailableNotAbsent() {
        folder.writeText("in the way")
        assertEquals(SecretRead.Unavailable, store().read("a"))
        folder.delete()
    }

    @Test
    fun theFileHoldsNoPlaintext() {
        store().write("a", secret)
        assertFalse(String(folder.listFiles()!!.single().readBytes(), Charsets.ISO_8859_1).contains("token-value"))
    }

    private companion object {
        const val ALIAS = "snippets.secrets.test"
        const val PROBE = "probe"
    }
}
