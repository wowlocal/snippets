package com.khm.snippets.android.platform

import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.ui.model.CountdownUi
import com.khm.snippets.android.ui.theme.Motion
import com.khm.snippets.core.vault.SecureClipboard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the app knows about the device that changes behaviour. */
class PlatformInfo(val sdkInt: Int = android.os.Build.VERSION.SDK_INT) {
    /** Android 13+ confirms every copy with its own overlay, so the app adds no snackbar. */
    val showsSystemCopyConfirmation: Boolean get() = sdkInt >= ANDROID_13

    /** Material You colours exist from Android 12 on. */
    val hasDynamicColor: Boolean get() = sdkInt >= ANDROID_12

    private companion object {
        const val ANDROID_12 = 31
        const val ANDROID_13 = 33
    }
}

/**
 * Everything the app copies goes through here. Application-scoped: the secure-copy countdown
 * survives navigation between the library and the editor and keeps running while the app is in
 * the background (components.md §10).
 *
 * @param clock `SystemClock.elapsedRealtime` in production: the countdown row and the
 *   [backstop] alarm measure deadlines on it.
 * @param scope Application scope; owns the clearing timers.
 * @param backstop Clears a clip whose timer died with the process.
 * @param secureClipLifetimeMillis 60 s; a UI test shortens it.
 */
class ClipboardService(
    private val clipboard: SnippetClipboard,
    private val clock: MonotonicClock,
    private val scope: CoroutineScope,
    private val backstop: ClipClearScheduler,
    private val platform: PlatformInfo = PlatformInfo(),
    @Volatile var secureClipLifetimeMillis: Long = CountdownUi.SECURE_CLIP_LIFETIME_MILLIS,
) {
    /** For recovery material in place of the lifetime of each: only a UI test sets it. */
    @Volatile var secretClipLifetimeMillis: Long? = null

    private val countdownState = MutableStateFlow<CountdownUi?>(null)

    /** The clip this service has to clear, whichever kind it is. The next copy takes its place, timer and alarm included. */
    private var owned: ClipToken? = null
    private var timer: Job? = null
    private var expired: ClipToken? = null

    /** The countdown row to show, or null. Both the library and the editor draw it. */
    val countdown: StateFlow<CountdownUi?> = countdownState.asStateFlow()

    val showsSystemCopyConfirmation: Boolean get() = platform.showsSystemCopyConfirmation

    init {
        clipboard.addChangeListener {
            val token = owned
            if (token != null && clipboard.ownership(token) == ClipOwnership.Replaced) disown()
        }
    }

    /** The clipboard text, read now. Call only for an explicit user action. */
    fun readText(): String? = clipboard.readText()

    /** An ordinary copy. It replaces a clip that was to be cleared, so a running countdown leaves silently. */
    fun copyOrdinary(text: String) {
        disown()
        clipboard.write(text, sensitive = false)
    }

    /** A secure body: sensitive clip, countdown row, cleared at the deadline. */
    fun copySecure(name: String, text: String, lifetime: Long = secureClipLifetimeMillis) {
        val deadline = own(text, lifetime)
        countdownState.value = CountdownUi.Running(name, deadlineMillis = deadline, totalMillis = lifetime)
    }

    /** Recovery material: sensitive clip, cleared after [lifetimeMillis], no countdown row. */
    fun copySecret(text: String, lifetimeMillis: Long) {
        own(text, secretClipLifetimeMillis ?: lifetimeMillis)
    }

    /** `Clear Now` on the countdown row. */
    fun clearSecureNow() {
        val token = owned ?: return
        timer?.cancel()
        timer = scope.launch { clearOwned(token) }
    }

    /** @return when the clip is cleared, on [clock]. */
    private fun own(text: String, lifetime: Long): Long {
        disown()
        val token = clipboard.write(text, sensitive = true)
        val deadline = clock.nowMillis() + lifetime
        owned = token
        backstop.schedule(token, deadline)
        timer = scope.launch {
            delay(lifetime)
            clearOwned(token)
        }
        return deadline
    }

    /** Runs as the [timer], so a copy made meanwhile ends it. */
    private suspend fun clearOwned(token: ClipToken) {
        owned = null
        backstop.cancel()
        val isCleared = clearUnlessReplaced(token)
        if (isCleared && countdownState.value != null) {
            countdownState.value = CountdownUi.Cleared
            delay(Motion.COUNTDOWN_CLEARED_HOLD.toLong())
        }
        countdownState.value = null
    }

    /** False when another clip verifiably took ours: it is left alone. */
    private fun clearUnlessReplaced(token: ClipToken): Boolean {
        if (clipboard.ownership(token) == ClipOwnership.Replaced) return false
        clipboard.clear()
        expired = token
        return true
    }

    /**
     * The window has focus again, so the clipboard can be read: a clip whose clearing the
     * platform refused in the background (open-questions.md 2) is cleared now.
     */
    fun onForegrounded() {
        val token = expired ?: return
        expired = null
        if (clipboard.ownership(token) == ClipOwnership.Ours) clipboard.clear()
    }

    /**
     * This clipboard as `core.vault.SnippetCopier` uses it, for one copy of the snippet called
     * [displayName]: the countdown row names it, the clip never does. Use on the main thread.
     */
    fun forSnippet(displayName: String): SecureClipboard = object : SecureClipboard {
        override fun currentText(): String? = readText()
        override fun writeOrdinaryText(text: String) = copyOrdinary(text)
        override fun writeSecureText(text: String, lifetimeMillis: Long) = copySecure(displayName, text, lifetimeMillis)
    }

    /**
     * The clip is somebody else's now, or about to be. The alarm goes in any case: one that an
     * earlier process has set cannot tell in the background whose clip it clears.
     */
    private fun disown() {
        backstop.cancel()
        timer?.cancel()
        timer = null
        owned = null
        countdownState.value = null
    }
}
