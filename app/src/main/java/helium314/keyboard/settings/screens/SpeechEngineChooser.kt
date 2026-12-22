// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.text.format.Formatter
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.latin.R
import helium314.keyboard.latin.common.Links
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.voice.AiProvider
import helium314.keyboard.latin.voice.ParakeetEngine
import helium314.keyboard.latin.voice.ParakeetModel
import helium314.keyboard.latin.voice.SecretStore
import helium314.keyboard.latin.voice.SpeechEngine
import helium314.keyboard.latin.voice.apiKeyPrefKey
import helium314.keyboard.latin.voice.defaultApiKey
import helium314.keyboard.latin.voice.isOnDeviceRecognitionAvailable
import helium314.keyboard.settings.Setting
import helium314.keyboard.settings.dialogs.ConfirmationDialog
import helium314.keyboard.settings.dialogs.ThreeButtonAlertDialog
import helium314.keyboard.settings.preferences.rememberStringPreferenceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What an engine needs before it can make text. Each row of the chooser shows one. */
internal enum class EngineStatus(@StringRes val textRes: Int) {
    READY(R.string.voice_engine_status_ready),
    CLOUD_NO_KEY(R.string.voice_engine_status_no_key),
    ANDROID_MISSING(R.string.voice_engine_status_android_missing),
    PARAKEET_UNSUPPORTED(R.string.voice_engine_status_parakeet_unsupported),
    PARAKEET_NO_MODEL(R.string.voice_engine_status_no_model),
    PARAKEET_DOWNLOADING(R.string.voice_engine_status_downloading),
}

internal fun engineStatus(
    engine: SpeechEngine,
    hasApiKey: Boolean,
    onDeviceAvailable: Boolean,
    parakeetSupported: Boolean,
    model: ParakeetModel.State,
): EngineStatus = when (engine) {
    SpeechEngine.CLOUD -> if (hasApiKey) EngineStatus.READY else EngineStatus.CLOUD_NO_KEY
    SpeechEngine.ON_DEVICE -> if (onDeviceAvailable) EngineStatus.READY else EngineStatus.ANDROID_MISSING
    SpeechEngine.PARAKEET -> when {
        !parakeetSupported -> EngineStatus.PARAKEET_UNSUPPORTED
        model is ParakeetModel.State.Ready -> EngineStatus.READY
        model is ParakeetModel.State.Downloading -> EngineStatus.PARAKEET_DOWNLOADING
        else -> EngineStatus.PARAKEET_NO_MODEL
    }
}

/**
 * Whether [engine] may be selected. An engine that the phone cannot run stays out: with it, each
 * dictation would fail at the microphone. The Parakeet engine can be selected before its model is
 * there, because the selection shows the download.
 */
internal fun canSelectSpeechEngine(
    engine: SpeechEngine,
    onDeviceAvailable: Boolean,
    parakeetSupported: Boolean = true,
): Boolean = when (engine) {
    SpeechEngine.CLOUD -> true
    SpeechEngine.ON_DEVICE -> onDeviceAvailable
    SpeechEngine.PARAKEET -> parakeetSupported
}

/**
 * The engine that the chooser shows as selected. No engine is the suggestion of the app: a new user
 * sees no selection ([storedPref] is empty and no API key is there). A user from before the chooser
 * has a key and no stored value, and stays on the cloud engine.
 */
internal fun selectedEngine(storedPref: String, hasApiKey: Boolean): SpeechEngine? =
    if (storedPref.isEmpty() && !hasApiKey) null else SpeechEngine.fromPref(storedPref.ifEmpty { Defaults.PREF_VOICE_SPEECH_ENGINE })

internal fun downloadPercent(doneBytes: Long, totalBytes: Long): Int =
    if (totalBytes <= 0L) 0 else (doneBytes.coerceIn(0L, totalBytes) * 100 / totalBytes).toInt()

@StringRes
private fun SpeechEngine.titleRes(): Int = when (this) {
    SpeechEngine.CLOUD -> R.string.voice_speech_engine_cloud
    SpeechEngine.ON_DEVICE -> R.string.voice_engine_android
    SpeechEngine.PARAKEET -> R.string.voice_engine_parakeet
}

/**
 * The speech engine of voice input: one row for each engine with the same three facts (where the
 * audio goes, what the engine needs, the languages) and its state, then the next step for the
 * selected engine. The rows have the same weight: the user selects, the app does not suggest.
 */
@Composable
internal fun SpeechEngineChooser(setting: Setting) {
    val ctx = LocalContext.current
    val prefs = ctx.prefs()
    val stored by rememberStringPreferenceState(setting.key, "")
    val providerPref by rememberStringPreferenceState(Settings.PREF_AI_PROVIDER, Defaults.PREF_AI_PROVIDER)
    val provider = AiProvider.fromPref(providerPref)
    // The read can open the vault (a KeyStore call), so it is off the UI thread.
    val hasApiKey by produceState(false, provider, apiKeyEdits.intValue) {
        value = withContext(Dispatchers.IO) {
            SecretStore.getApiKey(ctx, provider.apiKeyPrefKey(), provider.defaultApiKey()).isNotBlank()
        }
    }
    // Probed again on each return to the screen: the user can come back from the system speech settings.
    var probe by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        probe++
        onPauseOrDispose { }
    }
    val onDeviceAvailable = remember(probe) { isOnDeviceRecognitionAvailable(ctx) }
    val parakeetSupported = remember { ParakeetEngine.isSupported(ctx) }
    val model by ParakeetModel.state.collectAsState()
    LaunchedEffect(probe) { withContext(Dispatchers.IO) { ParakeetModel.refresh(ctx) } }
    var showSetupGuide by rememberSaveable { mutableStateOf(false) }

    val selected = selectedEngine(stored, hasApiKey)
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Column(Modifier.padding(horizontal = 16.dp)) {
            Text(setting.title, style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(if (selected == null) R.string.voice_engine_none else R.string.voice_speech_engine_summary),
                modifier = Modifier.padding(top = 2.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = if (selected == null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Column(Modifier.selectableGroup().padding(top = 4.dp)) {
            SpeechEngine.entries.forEach { engine ->
                val status = engineStatus(engine, hasApiKey, onDeviceAvailable, parakeetSupported, model)
                EngineRow(
                    engine = engine,
                    status = status,
                    statusText = if (status == EngineStatus.PARAKEET_DOWNLOADING) {
                        val done = (model as? ParakeetModel.State.Downloading)?.doneBytes ?: 0L
                        stringResource(status.textRes, downloadPercent(done, ParakeetModel.TOTAL_BYTES))
                    } else stringResource(status.textRes),
                    selected = engine == selected,
                    // The row of the Android engine stays active: a tap shows how to install it.
                    enabled = engine != SpeechEngine.PARAKEET || parakeetSupported,
                ) {
                    // Probed at the tap, not from the remembered value: the answer decides what is stored.
                    if (!canSelectSpeechEngine(engine, isOnDeviceRecognitionAvailable(ctx), parakeetSupported)) {
                        probe++
                        showSetupGuide = engine == SpeechEngine.ON_DEVICE
                        return@EngineRow
                    }
                    if (engine == selected && stored.isNotEmpty()) return@EngineRow
                    prefs.edit { putString(setting.key, engine.prefValue) }
                    // The engine decides which voice buttons the long-press Return menu offers.
                    KeyboardSwitcher.getInstance().setThemeNeedsReload()
                }
            }
        }
        when {
            selected == SpeechEngine.CLOUD && !hasApiKey -> NextStep(stringResource(R.string.voice_engine_step_cloud))
            selected == SpeechEngine.ON_DEVICE && !onDeviceAvailable -> NextStep(stringResource(R.string.voice_engine_step_android)) {
                TextButton(onClick = { showSetupGuide = true }) { Text(stringResource(R.string.voice_engine_step_android_button)) }
            }
        }
        // Also when a different engine is selected, if model files are on the phone: the way to delete them.
        if ((parakeetSupported && selected == SpeechEngine.PARAKEET) || model != ParakeetModel.State.Idle()) {
            ParakeetPanel(model)
        }
    }
    if (showSetupGuide) AndroidEngineGuide { showSetupGuide = false }
}

@Composable
private fun EngineRow(
    engine: SpeechEngine,
    status: EngineStatus,
    statusText: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .alpha(if (enabled) 1f else 0.5f)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(engine.titleRes()), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(if (engine.offline) R.string.voice_engine_offline else R.string.voice_engine_online),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                when (engine) {
                    SpeechEngine.CLOUD -> stringResource(R.string.voice_engine_cloud_facts)
                    SpeechEngine.ON_DEVICE -> stringResource(R.string.voice_engine_android_facts)
                    SpeechEngine.PARAKEET -> stringResource(
                        R.string.voice_engine_parakeet_facts,
                        Formatter.formatShortFileSize(LocalContext.current, ParakeetModel.TOTAL_BYTES),
                    )
                },
                modifier = Modifier.padding(top = 2.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                statusText,
                modifier = Modifier.padding(top = 4.dp),
                style = MaterialTheme.typography.labelLarge,
                color = when {
                    status == EngineStatus.READY || status == EngineStatus.PARAKEET_DOWNLOADING -> MaterialTheme.colorScheme.primary
                    // The selected engine cannot make text: this is what the user must correct.
                    selected -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

/** The box below the rows: what the user does next for the selected engine. */
@Composable
private fun NextStep(text: String, actions: @Composable () -> Unit = { }) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
            actions()
        }
    }
}

/** Download, progress, pause, continue and delete of the Parakeet model. */
@Composable
private fun ParakeetPanel(model: ParakeetModel.State) {
    val ctx = LocalContext.current
    val total = Formatter.formatShortFileSize(ctx, ParakeetModel.TOTAL_BYTES)
    var confirmMetered by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    fun download() {
        if (isMeteredNetwork(ctx)) confirmMetered = true else ParakeetModel.download(ctx)
    }
    // A long download: the screen stays on while the user looks at the progress.
    val view = LocalView.current
    val downloading = model is ParakeetModel.State.Downloading
    DisposableEffect(downloading) {
        view.keepScreenOn = downloading
        onDispose { view.keepScreenOn = false }
    }

    val text = when (model) {
        is ParakeetModel.State.Ready -> stringResource(R.string.voice_parakeet_ready, total)
        is ParakeetModel.State.Downloading -> stringResource(
            R.string.voice_parakeet_progress, Formatter.formatShortFileSize(ctx, model.doneBytes), total)
        is ParakeetModel.State.Idle -> when {
            model.error != null -> stringResource(model.error)
            model.partialBytes > 0L -> stringResource(
                R.string.voice_parakeet_paused, Formatter.formatShortFileSize(ctx, model.partialBytes), total)
            else -> stringResource(R.string.voice_parakeet_step_download, total)
        }
    }
    NextStep(text) {
        if (model is ParakeetModel.State.Downloading) {
            LinearProgressIndicator(
                progress = { model.doneBytes.toFloat() / ParakeetModel.TOTAL_BYTES },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            when (model) {
                is ParakeetModel.State.Ready ->
                    TextButton(onClick = { confirmDelete = true }) { Text(stringResource(R.string.voice_parakeet_delete)) }
                is ParakeetModel.State.Downloading ->
                    OutlinedButton(onClick = { ParakeetModel.pause() }) { Text(stringResource(R.string.voice_parakeet_pause)) }
                is ParakeetModel.State.Idle -> {
                    Button(onClick = ::download) {
                        Text(
                            if (model.partialBytes > 0L) stringResource(R.string.voice_parakeet_continue)
                            else stringResource(R.string.voice_parakeet_download, total)
                        )
                    }
                    if (model.partialBytes > 0L) {
                        TextButton(onClick = { confirmDelete = true }) { Text(stringResource(R.string.voice_parakeet_delete)) }
                    }
                }
            }
        }
        Text(
            stringResource(R.string.voice_parakeet_source),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (confirmMetered) {
        ConfirmationDialog(
            onDismissRequest = { confirmMetered = false },
            onConfirmed = {
                confirmMetered = false
                ParakeetModel.download(ctx)
            },
            title = { Text(stringResource(R.string.voice_parakeet_metered_title)) },
            content = { Text(stringResource(R.string.voice_parakeet_metered_message, total)) },
            confirmButtonText = stringResource(R.string.voice_parakeet_download, total),
        )
    }
    if (confirmDelete) {
        ConfirmationDialog(
            onDismissRequest = { confirmDelete = false },
            onConfirmed = {
                confirmDelete = false
                ParakeetModel.delete(ctx)
            },
            title = { Text(stringResource(R.string.voice_parakeet_delete_title)) },
            content = { Text(stringResource(R.string.voice_parakeet_delete_message)) },
            confirmButtonText = stringResource(R.string.voice_parakeet_delete),
        )
    }
}

private fun isMeteredNetwork(ctx: Context): Boolean =
    (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.isActiveNetworkMetered == true

/** The steps that give the phone a speech service with an offline model, with the two links. */
@Composable
private fun AndroidEngineGuide(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val noSettingsScreenMessage = stringResource(R.string.voice_on_device_settings_unavailable)
    // ThreeButtonAlertDialog rather than ConfirmationDialog: the setup steps are long enough to
    // clip on a short screen without scrollContent. "Get the app" deliberately leaves the dialog
    // open, so the user can come straight back for the settings step.
    ThreeButtonAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.voice_on_device_unavailable_title)) },
        content = { Text(stringResource(R.string.voice_on_device_unavailable_message)) },
        scrollContent = true,
        confirmButtonText = stringResource(R.string.voice_on_device_open_settings),
        onConfirmed = {
            // Package visibility makes resolveActivity unreliable for another app's settings
            // screen, so just try it and report the miss.
            runCatching {
                ctx.startActivity(Intent(android.provider.Settings.ACTION_VOICE_INPUT_SETTINGS))
            }.onFailure {
                Toast.makeText(ctx, noSettingsScreenMessage, Toast.LENGTH_LONG).show()
            }
        },
        neutralButtonText = stringResource(R.string.voice_on_device_get_app),
        onNeutral = {
            runCatching {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Links.ON_DEVICE_SPEECH_SERVICE.toUri()))
            }.onFailure {
                Toast.makeText(ctx, noSettingsScreenMessage, Toast.LENGTH_LONG).show()
            }
        },
    )
}
