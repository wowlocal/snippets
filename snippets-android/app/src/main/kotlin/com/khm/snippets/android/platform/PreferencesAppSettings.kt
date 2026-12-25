package com.khm.snippets.android.platform

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.khm.snippets.android.data.AppSettings
import com.khm.snippets.android.data.AppearanceSettings
import com.khm.snippets.android.data.HintSettings
import com.khm.snippets.android.data.ThemePreference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [AppSettings] in `SharedPreferences`: a handful of small values, read once at start so the
 * first frame already has the right theme. Writes reach the disk in the background.
 */
class PreferencesAppSettings(private val preferences: SharedPreferences) : AppSettings {
    constructor(context: Context) : this(context.getSharedPreferences(FILE, Context.MODE_PRIVATE))

    private val currentAppearance = MutableStateFlow(
        AppearanceSettings(
            theme = ThemePreference.entries.firstOrNull { it.name == preferences.getString(KEY_THEME, null) } ?: ThemePreference.System,
            useDynamicColor = preferences.getBoolean(KEY_DYNAMIC_COLOR, false),
        ),
    )
    private val currentHints = MutableStateFlow(HintSettings(swipeTipShown = preferences.getBoolean(KEY_SWIPE_TIP, false)))

    override val appearance: StateFlow<AppearanceSettings> = currentAppearance.asStateFlow()
    override val hints: StateFlow<HintSettings> = currentHints.asStateFlow()

    override suspend fun setTheme(theme: ThemePreference) {
        currentAppearance.value = currentAppearance.value.copy(theme = theme)
        preferences.edit { putString(KEY_THEME, theme.name) }
    }

    override suspend fun setDynamicColor(enabled: Boolean) {
        currentAppearance.value = currentAppearance.value.copy(useDynamicColor = enabled)
        preferences.edit { putBoolean(KEY_DYNAMIC_COLOR, enabled) }
    }

    override suspend fun markSwipeTipShown() {
        currentHints.value = currentHints.value.copy(swipeTipShown = true)
        preferences.edit { putBoolean(KEY_SWIPE_TIP, true) }
    }

    override suspend fun resetHints() {
        currentHints.value = HintSettings()
        preferences.edit { remove(KEY_SWIPE_TIP) }
    }

    private companion object {
        const val FILE = "settings"
        const val KEY_THEME = "appearance.theme"
        const val KEY_DYNAMIC_COLOR = "appearance.dynamic-color"
        const val KEY_SWIPE_TIP = "hints.swipe-tip-shown"
    }
}
