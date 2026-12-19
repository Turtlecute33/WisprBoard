// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import helium314.keyboard.latin.BuildConfig
import helium314.keyboard.latin.R
import helium314.keyboard.latin.utils.JniUtils
import helium314.keyboard.latin.utils.SubtypeLocaleUtils.displayName
import helium314.keyboard.latin.utils.SubtypeSettings
import helium314.keyboard.latin.utils.NextScreenIcon
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.latin.utils.Theme
import helium314.keyboard.settings.initPreview
import helium314.keyboard.settings.preferences.Preference
import helium314.keyboard.settings.preferences.PreferenceGroupSurface
import helium314.keyboard.settings.preferences.PreferenceListVerticalPadding
import helium314.keyboard.settings.preferences.preferenceGroupPositions
import helium314.keyboard.latin.utils.previewDark
import helium314.keyboard.settings.screens.gesturedata.END_DATE_EPOCH_MILLIS
import helium314.keyboard.settings.screens.gesturedata.TWO_WEEKS_IN_MILLIS
import helium314.keyboard.settings.SettingsDestination
import helium314.keyboard.settings.SettingsWithoutKey
import helium314.keyboard.settings.Setting
import android.content.Context
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer

/** One row on the main settings screen: a screen to open, its icon, and an optional summary. */
private class MainEntry(
    @StringRes val title: Int,
    @DrawableRes val icon: Int,
    val onClick: () -> Unit,
    val description: String? = null,
)

@Composable
fun MainSettingsScreen(
    onClickLanguage: () -> Unit,
    onClickTyping: () -> Unit,
    onClickKeys: () -> Unit,
    onClickLook: () -> Unit,
    onClickToolbar: () -> Unit,
    onClickAi: () -> Unit,
    onClickAbout: () -> Unit,
    onClickBack: () -> Unit,
) {
    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = stringResource(R.string.ime_settings),
        settings = emptyList(),
    ) {
        val enabledSubtypes = SubtypeSettings.getEnabledSubtypes(true)
        // Three cards: the keyboard, the AI features, the app. null is the gap between two cards.
        val entries = listOf(
            MainEntry(R.string.settings_screen_languages, R.drawable.ic_settings_languages, onClickLanguage,
                enabledSubtypes.joinToString(", ") { it.displayName() }),
            MainEntry(R.string.settings_screen_typing, R.drawable.ic_settings_correction, onClickTyping,
                stringResource(R.string.settings_screen_typing_summary)),
            MainEntry(R.string.settings_screen_keys, R.drawable.ic_settings_preferences, onClickKeys,
                stringResource(R.string.settings_screen_keys_summary)),
            MainEntry(R.string.settings_screen_look, R.drawable.ic_settings_appearance, onClickLook,
                stringResource(R.string.settings_screen_look_summary)),
            MainEntry(R.string.settings_screen_toolbar_clipboard, R.drawable.ic_settings_toolbar, onClickToolbar),
            null,
            MainEntry(R.string.settings_screen_ai, R.drawable.ic_text_fix, onClickAi,
                stringResource(R.string.settings_screen_ai_summary)),
            null,
            MainEntry(R.string.settings_screen_backup_about, R.drawable.ic_settings_about, onClickAbout),
        )
        val positions = preferenceGroupPositions(entries) { it == null }
        Scaffold(contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) { innerPadding ->
            Column(
                Modifier.verticalScroll(rememberScrollState())
                    .then(Modifier.padding(innerPadding))
                    // Clears the app bar above and the bottom edge below, matching the padding the
                    // other settings screens get from their LazyColumn.
                    .padding(vertical = PreferenceListVerticalPadding)
            ) {
                entries.forEachIndexed { index, entry ->
                    if (entry == null) {
                        Spacer(Modifier.height(PreferenceListVerticalPadding))
                    } else PreferenceGroupSurface(positions[index]) {
                        Preference(
                            name = stringResource(entry.title),
                            description = entry.description,
                            onClick = entry.onClick,
                            icon = entry.icon,
                        ) { NextScreenIcon() }
                    }
                }
            }
        }
    }
}

/** Rows in the "More options" of a screen that open a different screen. */
fun createLinkSettings(context: Context) = listOfNotNull(
    Setting(context, SettingsWithoutKey.SECONDARY_LAYOUTS, R.string.settings_screen_secondary_layouts) {
        Preference(
            name = it.title,
            onClick = { SettingsDestination.navigateTo(SettingsDestination.Layouts) },
        ) { NextScreenIcon() }
    },
    if (JniUtils.sHaveGestureLib)
        Setting(context, SettingsWithoutKey.GESTURE_TYPING, R.string.settings_screen_gesture) {
            Preference(
                name = it.title,
                onClick = { SettingsDestination.navigateTo(SettingsDestination.GestureTyping) },
            ) { NextScreenIcon() }
        }
    else null,
    // the screen is only in the builds that gather gesture data
    if (BuildConfig.ENABLE_GESTURE_DATA_GATHERING && JniUtils.sHaveGestureLib)
        Setting(context, SettingsWithoutKey.GESTURE_DATA, R.string.gesture_data_screen) {
            Preference(
                name = it.title,
                onClick = { SettingsDestination.navigateTo(SettingsDestination.DataGathering) },
            ) { NextScreenIcon() }
        }
    else null,
)

@Preview
@Composable
private fun PreviewScreen() {
    initPreview(LocalContext.current)
    Theme(previewDark) {
        Surface {
            MainSettingsScreen({}, {}, {}, {}, {}, {}, {}, {})
        }
    }
}
