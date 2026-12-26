package com.khm.snippets.android.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.khm.snippets.android.data.AppSettings
import com.khm.snippets.android.data.AppearanceSettings
import com.khm.snippets.android.data.HintSettings
import com.khm.snippets.android.data.ThemePreference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * [AppSettings] in `SharedPreferences`: a handful of small values, read once at start on [io]. The
 * splash stays until they are here, so the first frame already has the right theme. Writes reach
 * the disk in the background.
 */
class PreferencesAppSettings(context: Context, scope: CoroutineScope, private val io: CoroutineDispatcher) : AppSettings {
    private val currentAppearance = MutableStateFlow(AppearanceSettings())
    private val currentHints = MutableStateFlow(HintSettings())
    private val loaded = MutableStateFlow(false)

    private val stored: Deferred<SharedPreferences> = scope.async(io) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).also(::read)
    }

    override val isLoaded: StateFlow<Boolean> = loaded.asStateFlow()
    override val appearance: StateFlow<AppearanceSettings> = currentAppearance.asStateFlow()
    override val hints: StateFlow<HintSettings> = currentHints.asStateFlow()

    private fun read(preferences: SharedPreferences) {
        currentAppearance.value = AppearanceSettings(
            theme = ThemePreference.entries.firstOrNull { it.name == preferences.getString(KEY_THEME, null) } ?: ThemePreference.System,
            useDynamicColor = preferences.getBoolean(KEY_DYNAMIC_COLOR, false),
        )
        currentHints.value = HintSettings(swipeTipShown = preferences.getBoolean(KEY_SWIPE_TIP, false))
        loaded.value = true
    }

    override suspend fun setTheme(theme: ThemePreference) = change {
        currentAppearance.update { it.copy(theme = theme) }
        putString(KEY_THEME, theme.name)
    }

    override suspend fun setDynamicColor(enabled: Boolean) = change {
        currentAppearance.update { it.copy(useDynamicColor = enabled) }
        putBoolean(KEY_DYNAMIC_COLOR, enabled)
    }

    override suspend fun markSwipeTipShown() = change {
        currentHints.update { it.copy(swipeTipShown = true) }
        putBoolean(KEY_SWIPE_TIP, true)
    }

    override suspend fun resetHints() = change {
        currentHints.value = HintSettings()
        remove(KEY_SWIPE_TIP)
    }

    /** Never before the stored values are here: they would win over the change. */
    private suspend fun change(edit: SharedPreferences.Editor.() -> Unit) {
        stored.await().edit(action = edit)
    }

    private companion object {
        const val FILE = "settings"
        const val KEY_THEME = "appearance.theme"
        const val KEY_DYNAMIC_COLOR = "appearance.dynamic-color"
        const val KEY_SWIPE_TIP = "hints.swipe-tip-shown"
    }
}
