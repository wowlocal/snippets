package com.khm.snippets.android.feature.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.data.AppearanceSettings
import com.khm.snippets.android.data.ThemePreference
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.ui.components.SettingsSwitchRow
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import com.khm.snippets.android.ui.components.settingsFlash
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsPageStyles
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.launch

@Composable
fun AppearanceSettingsDestination(container: AppContainer, layout: WindowLayout, highlight: SettingsHighlight, onBack: () -> Unit) {
    val appearance by container.settings.appearance.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val haptics = rememberSnippetsHaptics()
    AppearanceSettingsScreen(
        appearance = appearance,
        hasDynamicColor = container.platform.hasDynamicColor,
        layout = layout,
        highlight = highlight,
        onThemeChange = { scope.launch { container.settings.setTheme(it) } },
        onDynamicColorChange = { enabled ->
            haptics.toggle(enabled)
            scope.launch { container.settings.setDynamicColor(enabled) }
        },
        onBack = onBack,
    )
}

/** Appearance (screens-settings-data.md §12). Both settings apply at once. */
@Composable
fun AppearanceSettingsScreen(
    appearance: AppearanceSettings,
    hasDynamicColor: Boolean,
    layout: WindowLayout,
    highlight: SettingsHighlight,
    onThemeChange: (ThemePreference) -> Unit,
    onDynamicColorChange: (Boolean) -> Unit,
    onBack: () -> Unit,
) {
    val rows = if (hasDynamicColor) setOf(SettingsRows.THEME, SettingsRows.DYNAMIC_COLOR) else setOf(SettingsRows.THEME)
    val flashed = rememberFlashedRow(highlight, SettingsPane.Appearance, rows)
    SettingsPaneScaffold(stringResource(R.string.settings_appearance), SettingsTags.APPEARANCE, layout, onBack) {
        FlashableRow(SettingsRows.THEME, flashed) { highlighted ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .settingsFlash(highlighted)
                    .testTag(TestTags.settingsRow(SettingsRows.THEME))
                    .padding(horizontal = Dimens.marginCompact, vertical = Spacing.m),
            ) {
                Text(
                    text = stringResource(R.string.appearance_theme),
                    modifier = Modifier.padding(bottom = Spacing.s),
                    style = SnippetsPageStyles.rowName,
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    ThemePreference.entries.forEachIndexed { index, theme ->
                        SegmentedButton(
                            selected = appearance.theme == theme,
                            onClick = { onThemeChange(theme) },
                            shape = SegmentedButtonDefaults.itemShape(index, ThemePreference.entries.size),
                            modifier = Modifier.testTag(SettingsTags.theme(theme.name)),
                        ) {
                            Text(stringResource(themeName(theme)))
                        }
                    }
                }
            }
        }
        if (hasDynamicColor) {
            FlashableRow(SettingsRows.DYNAMIC_COLOR, flashed) { highlighted ->
                SettingsSwitchRow(
                    key = SettingsRows.DYNAMIC_COLOR,
                    title = stringResource(R.string.appearance_dynamic),
                    checked = appearance.useDynamicColor,
                    onCheckedChange = onDynamicColorChange,
                    detail = stringResource(R.string.appearance_dynamic_detail),
                    highlighted = highlighted,
                )
            }
        }
    }
}
