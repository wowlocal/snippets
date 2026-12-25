package com.khm.snippets.android.platform.security

import android.app.KeyguardManager
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.ExternalResource

/** The PIN tests set on the emulator. Always cleared again. */
internal const val TEST_PIN = "1111"

/** Runs a shell command as `adb shell` would and returns what it printed. */
internal fun shell(command: String): String {
    val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    return ParcelFileDescriptor.AutoCloseInputStream(descriptor).bufferedReader().use { it.readText() }
}

/** Gives the device a PIN for one test and takes it away afterwards, however the test ended. */
class ScreenLock : ExternalResource() {
    private val keyguard get() = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(KeyguardManager::class.java)

    override fun before() = set()

    override fun after() = clear()

    fun set() {
        if (!keyguard.isDeviceSecure) shell("locksettings set-pin $TEST_PIN")
        await(secure = true)
    }

    fun clear() {
        if (keyguard.isDeviceSecure) shell("locksettings clear --old $TEST_PIN")
        await(secure = false)
    }

    /** Verifies the PIN with the system, which is an authentication the Keystore accepts. */
    fun authenticate() {
        val answer = shell("locksettings verify --old $TEST_PIN")
        check("successfully" in answer) { "the PIN was not verified: $answer" }
    }

    private fun await(secure: Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        while (keyguard.isDeviceSecure != secure) {
            check(System.currentTimeMillis() < deadline) { "the screen lock did not change" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private companion object {
        const val TIMEOUT_MILLIS = 10_000L
        const val POLL_MILLIS = 50L
    }
}
