package com.khm.snippets.android.data

import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/** The theme choice of Settings › Appearance. */
enum class ThemePreference { System, Light, Dark }

/** @param useDynamicColor Material You; honoured on Android 12+ only, off by default. */
data class AppearanceSettings(
    val theme: ThemePreference = ThemePreference.System,
    val useDynamicColor: Boolean = false,
)

/** One-time hints that were already shown on this install. */
data class HintSettings(val swipeTipShown: Boolean = false)

/**
 * What an editor had to say while nobody could see it. It outlives the process, so it holds no name
 * and no text of a snippet.
 */
sealed interface EditorNotice {
    /** Text typed for a snippet that was made secure elsewhere is the ordinary snippet [copyId] now, readable by anybody. */
    data class KeptAsOrdinary(val copyId: UUID) : EditorNotice

    /** Secure text could not be saved and was dropped from memory. Kept once, for however many snippets: see `EditorNotices`. */
    data object SecureEditDropped : EditorNotice
}

/** Preferences that are not part of the library. Everything is observable and main-safe. */
interface AppSettings {
    /** False while the values below are still the defaults because the stored ones are being read. */
    val isLoaded: StateFlow<Boolean>
    val appearance: StateFlow<AppearanceSettings>
    val hints: StateFlow<HintSettings>

    /** In the order they came; each until the user has seen it. See `EditorNotices`. */
    val editorNotices: StateFlow<List<EditorNotice>>

    suspend fun setTheme(theme: ThemePreference)
    suspend fun setDynamicColor(enabled: Boolean)

    /** The swipe tip was shown; it never shows again. */
    suspend fun markSwipeTipShown()

    suspend fun addEditorNotice(notice: EditorNotice)
    suspend fun removeEditorNotice(notice: EditorNotice)

    /** Shows every one-time hint again (UI-test reset). */
    suspend fun resetHints()
}
