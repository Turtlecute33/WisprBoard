// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.annotation.StringRes
import helium314.keyboard.compat.credentialProtectedDataDir
import helium314.keyboard.compat.isUserLocked
import helium314.keyboard.latin.BuildConfig
import helium314.keyboard.latin.R
import helium314.keyboard.latin.permissions.PermissionsUtil
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.InputTypeUtils
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.prefs
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * Orchestrates voice recording, transcription via the selected AI provider, and text insertion.
 * All state transitions happen on the main thread.
 */
class VoiceInputManager(
    private val context: Context,
    private val callbacks: Callbacks
) {
    companion object {
        private const val TAG = "VoiceInputManager"
        private const val MAX_TRANSCRIPTION_LENGTH = 10_000
        private const val AUDIO_CACHE_SUBDIR = "voice_audio"
        private const val MIN_RECORDING_DURATION_MS = 500L
        /**
         * Loudest chunk a clip must contain before we believe someone spoke. Gates on the peak
         * rather than the whole-clip mean, which silence dilutes linearly: 3 s of clear speech at
         * amplitude 900 inside a 60 s clip means 55, so a real dictation was deleted with "no
         * speech detected". Peak is >= mean by construction, so nothing that passes today can
         * start failing.
         */
        private const val MIN_SPEECH_PEAK_AMPLITUDE = 80.0
        // Only sweep recordings old enough that they cannot belong to an in-flight session — a
        // rapid stop→record could otherwise delete the previous recording's file mid-finalize.
        private const val ORPHAN_RECORDING_MAX_AGE_MS = 60_000L

        /**
         * Apps do not expose a reliable credit-card field flag, so voice input is restricted to
         * ordinary prose fields. An engine that gives the audio to a different component also fails
         * closed for editor privacy signals. Parakeet runs in the keyboard process, and those
         * signals forbid learning, not input, so it can write in such a field. A password field
         * stays blocked for each engine.
         */
        @JvmStatic
        @StringRes
        fun getBlockedErrorResId(
            engine: SpeechEngine,
            inputType: Int,
            isPasswordField: Boolean,
            noLearning: Boolean,
            incognitoModeEnabled: Boolean,
            imeOptions: Int,
        ): Int? {
            // TYPE_TEXT_FLAG_NO_SUGGESTIONS is deliberately NOT treated as a privacy signal. Apps
            // set it on ordinary prose fields (chat composers, search boxes) purely to suppress the
            // suggestion strip, so blocking on it made voice input unusable across a lot of apps
            // while protecting nothing: the real signals are the ones checked here.
            val privateField = noLearning || incognitoModeEnabled ||
                (imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
            if (isPasswordField || (privateField && engine != SpeechEngine.PARAKEET)) {
                return R.string.voice_error_sensitive_field
            }
            if ((inputType and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT ||
                InputTypeUtils.isUriOrEmailType(inputType)
            ) {
                return R.string.voice_error_unsupported_field
            }
            return null
        }
    }

    enum class State { IDLE, RECORDING, TRANSCRIBING }

    /**
     * Snapshot of text immediately adjacent to the cursor, used for spacing heuristics.
     * Values are Unicode code points (surrogate-pair safe), or null if no text on that side.
     */
    data class SpacingContext(val charBefore: Int?, val charAfter: Int?)

    interface Callbacks {
        @StringRes
        fun getBlockedErrorResId(engine: SpeechEngine): Int? = null
        fun onRecordingStarted()
        fun onTranscribing()
        fun onFinished()
        fun onTranscriptionResult(text: String)
        fun onError(message: String)
        fun onMaxDurationReached()
        /** Optional IME subtype locale; used as a hint to the transcription model. */
        fun getLocaleHint(): Locale? = null
        /** Optional surrounding-text snapshot; used to decide whether to insert spaces. */
        fun getSpacingContext(): SpacingContext? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // A placeholder that never records, so it needs no directory (no disk work at IME start).
    private var audioRecorder: AudioRecorder = AudioRecorder(outputFile = File(context.cacheDir, "rec_placeholder.wav"))
    @Volatile private var state = State.IDLE
    private var currentAudioFile: File? = null
    @Volatile private var transcriptionJob: Job? = null
    @Volatile private var transcriptionClient: OpenRouterClient? = null
    private val activeTranscriptionToken = AtomicLong(0L)
    @Volatile private var stopFinalizeJob: Job? = null
    @Volatile private var recordingWatchdogJob: Job? = null
    @Volatile private var isStopFinalizing = false
    @Volatile private var currentUseDedicatedStt = false
    /** Non-null only while the on-device engine owns the microphone; the cloud path never sets it. */
    @Volatile private var onDeviceRecognizer: OnDeviceRecognizer? = null
    /** The engine of this session, or of the last one. A change of the setting does not change it. */
    @Volatile var currentEngine = SpeechEngine.CLOUD
        private set

    init {
        // A process killed mid-recording leaves a partial rec_*.wav behind, and the only other
        // sweep runs when a recording starts — so a user who then switches to the on-device
        // engine, loses network, or removes their key would never sweep again. A new instance owns
        // no live file, so delete every clip from before this instance. The 60 s cutoff would keep
        // a clip from a process that was killed a few seconds ago.
        val createdAt = System.currentTimeMillis()
        backgroundScope.launch { sweepOrphanRecordings(createdAt) }
    }

    fun getState() = state

    /**
     * True only while the microphone is actually open and a stop hasn't been requested yet.
     *
     * Deliberately false during the post-stop WAV finalize window. [state] stays [State.RECORDING]
     * until the recorder drains, but [stopRecording] is already a no-op there, so callers that
     * "stop recording instead of typing" would swallow the keystroke and achieve nothing.
     */
    fun isCapturing(): Boolean = state == State.RECORDING && !isStopFinalizing

    /** Exposed so UI can render a live amplitude meter. */
    fun getCurrentAmplitude(): Double =
        onDeviceRecognizer?.currentAmplitude ?: audioRecorder.currentAmplitude

    /** Exposed so UI can render an elapsed-time counter. */
    fun getCurrentDurationMs(): Long =
        onDeviceRecognizer?.currentDurationMs ?: audioRecorder.currentDurationMs

    private fun speechEngine(prefs: SharedPreferences): SpeechEngine =
        SpeechEngine.fromPref(prefs.getString(Settings.PREF_VOICE_SPEECH_ENGINE, Defaults.PREF_VOICE_SPEECH_ENGINE))

    /** Maps the mic-sensitivity preference to a linear capture gain. "normal" leaves audio untouched. */
    private fun micSensitivityGain(value: String?): Float = when (value) {
        "high" -> 2f
        "max" -> 4f
        else -> 1f
    }

    private fun resolveRecordingModel(prefs: SharedPreferences, useDedicatedStt: Boolean): String? =
        if (useDedicatedStt) resolveVoiceSttModel(
            prefs.getString(Settings.PREF_VOICE_STT_MODEL, Defaults.PREF_VOICE_STT_MODEL) ?: Defaults.PREF_VOICE_STT_MODEL,
            prefs.getString(Settings.PREF_VOICE_STT_MODEL_CUSTOM, Defaults.PREF_VOICE_STT_MODEL_CUSTOM) ?: "")
        else resolveProviderModel(
            prefs.getString(Settings.PREF_VOICE_MODEL, Defaults.PREF_VOICE_MODEL) ?: Defaults.PREF_VOICE_MODEL,
            prefs.getString(Settings.PREF_VOICE_MODEL_CUSTOM, Defaults.PREF_VOICE_MODEL_CUSTOM) ?: "")

    @Synchronized
    fun startRecording(useDedicatedStt: Boolean = false) {
        if (state != State.IDLE) return
        currentUseDedicatedStt = useDedicatedStt

        val prefs = context.prefs()

        if (!prefs.getBoolean(Settings.PREF_VOICE_INPUT_ENABLED, Defaults.PREF_VOICE_INPUT_ENABLED)) {
            showImeToast(context, R.string.voice_error_not_enabled)
            return
        }

        val engine = speechEngine(prefs)
        currentEngine = engine
        callbacks.getBlockedErrorResId(engine)?.let {
            showImeToast(context, it)
            return
        }

        // The on-device engine needs neither a key nor a network, so it skips the whole provider
        // preflight below. The sensitive-field guard above still applies: the audio goes to the
        // speech service of the phone, which is a different app.
        if (engine == SpeechEngine.ON_DEVICE) {
            startOnDeviceRecording(prefs)
            return
        }

        // Before the first unlock, credential-encrypted storage is not available for the clip
        // (and for the Parakeet model).
        if (isUserLocked(context)) {
            showImeToast(context, R.string.voice_error_user_locked)
            return
        }

        // The Parakeet engine records the clip as the cloud engine does, but it needs no key and
        // no network: the model on the phone makes the text.
        val useParakeet = engine == SpeechEngine.PARAKEET
        blockedEngineErrorResId(prefs, useParakeet, useDedicatedStt)?.let {
            showImeToast(context, it, long = useParakeet)
            return
        }

        if (!PermissionsUtil.checkAllPermissionsGranted(context, Manifest.permission.RECORD_AUDIO)) {
            showImeToast(context, R.string.voice_error_no_permission)
            return
        }

        if (!useParakeet && !isNetworkAvailable(context)) {
            showImeToast(context, R.string.voice_error_no_network)
            return
        }

        val maxDurationSec = prefs.getInt(Settings.PREF_VOICE_MAX_DURATION_SECONDS, Defaults.PREF_VOICE_MAX_DURATION_SECONDS)
            .coerceIn(15, 300)
        val autoStopEnabled = prefs.getBoolean(Settings.PREF_VOICE_AUTO_STOP_SILENCE, Defaults.PREF_VOICE_AUTO_STOP_SILENCE)
        val autoStopSec = prefs.getInt(Settings.PREF_VOICE_AUTO_STOP_SILENCE_SECONDS, Defaults.PREF_VOICE_AUTO_STOP_SILENCE_SECONDS)
            .coerceIn(1, 10)
        val micGain = micSensitivityGain(
            prefs.getString(Settings.PREF_VOICE_MIC_SENSITIVITY, Defaults.PREF_VOICE_MIC_SENSITIVITY)
        )

        // Fresh cache file per recording. Sweeping older ones is pure IO with no bearing on this
        // recording (the 60 s age cutoff cannot touch a live file), so it runs off the main thread
        // rather than making the user wait for a directory listing before the mic opens.
        backgroundScope.launch { sweepOrphanRecordings(System.currentTimeMillis() - ORPHAN_RECORDING_MAX_AGE_MS) }
        val audioFile = File(cacheAudioDir(), "rec_${System.currentTimeMillis()}.wav")
        currentAudioFile = audioFile
        // Tear down the previous recorder (including the placeholder created at construction) so its
        // coroutine scope doesn't leak for the lifetime of the IME process.
        recordingWatchdogJob?.cancel()
        recordingWatchdogJob = null
        audioRecorder.release()
        audioRecorder = AudioRecorder(
            outputFile = audioFile,
            maxDurationMs = maxDurationSec * 1000L,
            autoStopSilenceMs = if (autoStopEnabled) autoStopSec * 1000L else 0L,
            inputGain = micGain,
        )
        audioRecorder.onMaxDurationReached = {
            mainHandler.post {
                callbacks.onMaxDurationReached()
                stopRecording()
            }
        }
        audioRecorder.onAutoStopSilence = {
            mainHandler.post { stopRecording() }
        }

        if (!audioRecorder.start()) {
            currentAudioFile?.takeIf { it.exists() }?.delete()
            currentAudioFile = null
            // Nothing was recorded or sent, so not "transcription failed" (R-20).
            showImeToast(context, R.string.voice_error_mic_unavailable)
            return
        }

        state = State.RECORDING
        callbacks.onRecordingStarted()
        watchForSelfAbortedRecording(audioRecorder)
        // The model loads while the user speaks, so the text comes sooner after the stop.
        if (useParakeet) {
            val dictionary = parakeetDictionary(prefs)
            backgroundScope.launch(CoroutineName("ParakeetWarmUp")) { ParakeetEngine.warmUp(context, dictionary) }
        }
    }

    /**
     * The reason why the selected clip engine cannot start, or null. For the cloud engine this also
     * sets [currentUseDedicatedStt] when the mic must use the dedicated STT route.
     */
    @StringRes
    private fun blockedEngineErrorResId(prefs: SharedPreferences, useParakeet: Boolean, useDedicatedStt: Boolean): Int? {
        if (useParakeet) {
            return when {
                !ParakeetEngine.isSupported(context) -> R.string.voice_error_parakeet_unsupported
                !ParakeetModel.isInstalled(context) -> R.string.voice_error_parakeet_no_model
                else -> null
            }
        }
        // The toolbar mic sends VOICE_INPUT also when the chat-audio button is off. Then use the
        // route that the settings show: dedicated STT, or no route.
        if (!useDedicatedStt && !prefs.getBoolean(
                Settings.PREF_VOICE_TRADITIONAL_BUTTON_ENABLED, Defaults.PREF_VOICE_TRADITIONAL_BUTTON_ENABLED)) {
            if (!prefs.getBoolean(Settings.PREF_VOICE_STT_ENABLED, Defaults.PREF_VOICE_STT_ENABLED)) {
                return R.string.voice_error_not_enabled
            }
            currentUseDedicatedStt = true
        }
        // A missing model is reported now, not after the user has spoken.
        if (resolveRecordingModel(prefs, currentUseDedicatedStt) == null) return R.string.voice_error_no_model
        if (!SecretStore.isSecureStorageAvailable(context)) return R.string.voice_error_secure_storage_unavailable
        val provider = AiProvider.fromPref(prefs.getString(Settings.PREF_AI_PROVIDER, Defaults.PREF_AI_PROVIDER))
        if (SecretStore.getApiKey(context, provider.apiKeyPrefKey(), provider.defaultApiKey()).isBlank()) {
            // No engine was selected and no key is there: the user did not set up voice input yet.
            return if (prefs.contains(Settings.PREF_VOICE_SPEECH_ENGINE)) R.string.voice_error_no_api_key
            else R.string.voice_error_no_engine
        }
        return null
    }

    /** The words that the user gave for the Parakeet model: names, brands, technical words. */
    private fun parakeetDictionary(prefs: SharedPreferences): List<String> = parseExpectedLanguages(
        prefs.getString(Settings.PREF_VOICE_PARAKEET_DICTIONARY, Defaults.PREF_VOICE_PARAKEET_DICTIONARY).orEmpty()
    )

    /** Makes the text of the clip with the Parakeet model. Nothing leaves the phone, so no auto-polish. */
    private fun transcribeWithParakeet(wavFile: File) {
        val prefs = context.prefs()
        val dictionary = parakeetDictionary(prefs)
        val spaceHeuristicEnabled = prefs.getBoolean(Settings.PREF_VOICE_SPACE_HEURISTIC, Defaults.PREF_VOICE_SPACE_HEURISTIC)
        val requestToken = activeTranscriptionToken.incrementAndGet()
        transcriptionJob = backgroundScope.launch(CoroutineName("VoiceParakeet")) {
            try {
                val text = sanitizeTranscription(runInterruptible { ParakeetEngine.transcribe(context, wavFile, dictionary) })
                if (text.isBlank()) {
                    finishTranscription(requestToken, error = context.getString(R.string.voice_error_silent))
                } else {
                    finishTranscription(requestToken, result = text, spaceHeuristicEnabled = spaceHeuristicEnabled)
                }
            } catch (e: CancellationException) {
                finishTranscription(requestToken)
            } catch (e: InterruptedException) {
                finishTranscription(requestToken)
            } catch (e: Throwable) {
                // Throwable: a missing native library is an Error. Only the class goes to the log.
                Log.e(TAG, "Parakeet transcription failed: ${e.javaClass.simpleName}")
                finishTranscription(requestToken, error = context.getString(R.string.voice_error_parakeet_failed))
            } finally {
                if (wavFile.exists()) wavFile.delete()
            }
        }
    }

    /**
     * The recording loop can end without anybody asking it to: the audio server dies, another app
     * takes the microphone, or writing a chunk to the cache fails. None of those paths reach
     * [stopRecording], so [state] would stay [State.RECORDING] with a dead microphone — the
     * overlay sits at "Recording…" forever and, because [isCapturing] is true, the next key press
     * is swallowed to "stop recording" instead of typing a character.
     *
     * Awaiting the recorder's own completion covers every exit, including the ones that throw,
     * without adding a callback per failure branch.
     */
    private fun watchForSelfAbortedRecording(recorder: AudioRecorder) {
        val completion = recorder.completionOrNull() ?: return
        recordingWatchdogJob = backgroundScope.launch(CoroutineName("VoiceRecordWatchdog")) {
            val file = completion.await()
            withContext(Dispatchers.Main.immediate) {
                // A normal stop() already owns the outcome; only step in when nothing did.
                if (audioRecorder !== recorder || state != State.RECORDING || isStopFinalizing) return@withContext
                if (file != null) {
                    onRecordingFinalized(file)
                } else {
                    currentAudioFile = null
                    currentUseDedicatedStt = false
                    state = State.IDLE
                    callbacks.onFinished()
                    callbacks.onError(context.getString(
                        if (recorder.startFailed) R.string.voice_error_mic_unavailable else R.string.voice_error_recording_interrupted
                    ))
                }
            }
        }
    }

    /**
     * Runs a whole dictation through Android's on-device recognizer. The platform owns the
     * microphone, so there is no WAV file, no upload, and no auto-polish pass — picking this engine
     * means nothing spoken leaves the device, and silently shipping the transcript to a cloud LLM
     * for cleanup would break exactly that promise.
     */
    private fun startOnDeviceRecording(prefs: SharedPreferences) {
        if (!PermissionsUtil.checkAllPermissionsGranted(context, Manifest.permission.RECORD_AUDIO)) {
            showImeToast(context, R.string.voice_error_no_permission)
            return
        }
        // The explicit SDK_INT check is what lets us construct the API 31+ recognizer below; the
        // availability call alone tells lint nothing.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !isOnDeviceRecognitionAvailable(context)) {
            showImeToast(context, R.string.voice_error_on_device_unavailable, long = true)
            return
        }

        val maxDurationSec = prefs.getInt(Settings.PREF_VOICE_MAX_DURATION_SECONDS, Defaults.PREF_VOICE_MAX_DURATION_SECONDS)
            .coerceIn(15, 300)
        val languageHintEnabled = prefs.getBoolean(Settings.PREF_VOICE_LANGUAGE_HINT, Defaults.PREF_VOICE_LANGUAGE_HINT)
        val spaceHeuristicEnabled = prefs.getBoolean(Settings.PREF_VOICE_SPACE_HEURISTIC, Defaults.PREF_VOICE_SPACE_HEURISTIC)
        val localeHint = if (languageHintEnabled) callbacks.getLocaleHint() else null

        val requestToken = activeTranscriptionToken.incrementAndGet()
        val recognizer = OnDeviceRecognizer(context)
        val listener = object : OnDeviceRecognizer.Listener {
            override fun onReadyForSpeech() = Unit

            override fun onEndOfSpeech() {
                isStopFinalizing = false
                if (state == State.RECORDING) {
                    state = State.TRANSCRIBING
                    callbacks.onTranscribing()
                }
            }

            override fun onMaxDurationReached() {
                callbacks.onMaxDurationReached()
            }

            override fun onResult(text: String) {
                val transcription = sanitizeTranscription(text)
                if (transcription.isBlank()) {
                    finishTranscription(requestToken, error = context.getString(R.string.voice_error_silent))
                    return
                }
                val spacingContext = if (spaceHeuristicEnabled) callbacks.getSpacingContext() else null
                finishTranscription(requestToken, result = applySpacing(transcription, spacingContext))
            }

            override fun onError(messageRes: Int) {
                finishTranscription(requestToken, error = context.getString(messageRes))
            }
        }

        // Enter RECORDING before handing over so a recognizer callback can never observe a stale
        // IDLE state and discard its own result.
        state = State.RECORDING
        isStopFinalizing = false
        onDeviceRecognizer = recognizer
        if (!recognizer.start(listener, localeHint, maxDurationSec * 1000L)) {
            onDeviceRecognizer = null
            state = State.IDLE
            showImeToast(context, R.string.voice_error_on_device_unavailable, long = true)
            return
        }
        callbacks.onRecordingStarted()
    }

    @Synchronized
    fun stopRecording() {
        if (state != State.RECORDING || isStopFinalizing) return
        isStopFinalizing = true

        onDeviceRecognizer?.let {
            // The recognizer decodes asynchronously; onEndOfSpeech moves us to TRANSCRIBING.
            it.stop()
            return
        }

        // Kicking the WAV finalization off the main thread: AudioRecorder.stop() returns a
        // Deferred that completes once the recording loop drains and the file header is
        // written. Awaiting it here on the IME main thread used to ANR for up to 2s.
        val deferred = audioRecorder.stop()
        stopFinalizeJob = backgroundScope.launch(CoroutineName("VoiceFinalize")) {
            val wavFile = deferred.await()
            withContext(Dispatchers.Main.immediate) { onRecordingFinalized(wavFile) }
        }
    }

    @Synchronized
    private fun onRecordingFinalized(wavFile: File?) {
        isStopFinalizing = false
        stopFinalizeJob = null
        // The user may have cancelled while we were waiting for the recorder to drain.
        if (state != State.RECORDING) {
            wavFile?.takeIf { it.exists() }?.delete()
            return
        }

        if (wavFile == null || !wavFile.exists() || wavFile.length() <= 44L) {
            wavFile?.delete()
            currentAudioFile = null
            currentUseDedicatedStt = false
            state = State.IDLE
            callbacks.onFinished()
            callbacks.onError(context.getString(R.string.voice_error_no_audio))
            return
        }
        if (BuildConfig.DEBUG) {
            Log.i(
                TAG,
                "Voice clip: durationMs=${audioRecorder.lastDurationMs}, meanAmplitude=${audioRecorder.lastMeanAmplitude}, peakAmplitude=${audioRecorder.lastPeakAmplitude}, bytes=${wavFile.length()}"
            )
        }
        if (audioRecorder.lastDurationMs < MIN_RECORDING_DURATION_MS) {
            wavFile.delete()
            currentAudioFile = null
            currentUseDedicatedStt = false
            state = State.IDLE
            callbacks.onFinished()
            callbacks.onError(context.getString(R.string.voice_error_too_short))
            return
        }
        if (audioRecorder.lastPeakAmplitude < MIN_SPEECH_PEAK_AMPLITUDE) {
            wavFile.delete()
            currentAudioFile = null
            currentUseDedicatedStt = false
            state = State.IDLE
            callbacks.onFinished()
            callbacks.onError(context.getString(R.string.voice_error_silent))
            return
        }

        state = State.TRANSCRIBING
        callbacks.onTranscribing()

        if (currentEngine == SpeechEngine.PARAKEET) {
            transcribeWithParakeet(wavFile)
            return
        }

        val prefs = context.prefs()
        val provider = AiProvider.fromPref(prefs.getString(Settings.PREF_AI_PROVIDER, Defaults.PREF_AI_PROVIDER))
        val apiKey = SecretStore.getApiKey(context, provider.apiKeyPrefKey(), provider.defaultApiKey())
        val useDedicatedStt = currentUseDedicatedStt
        // STT has its own prompt, dictionary, and expected-languages prefs so users can tune
        // the dedicated transcription endpoint independently of the chat-audio path. Falling
        // back to the chat-audio defaults would re-couple the two flows, so we read each set
        // from its own keys.
        val savedPrompt = if (useDedicatedStt) {
            prefs.getString(Settings.PREF_VOICE_STT_PROMPT, Defaults.PREF_VOICE_STT_PROMPT)
                ?: Defaults.PREF_VOICE_STT_PROMPT
        } else {
            prefs.getString(Settings.PREF_VOICE_TRANSCRIPTION_PROMPT, Defaults.PREF_VOICE_TRANSCRIPTION_PROMPT)
                ?: Defaults.PREF_VOICE_TRANSCRIPTION_PROMPT
        }
        val transcriptionDictionary = if (useDedicatedStt) {
            prefs.getString(Settings.PREF_VOICE_STT_DICTIONARY, Defaults.PREF_VOICE_STT_DICTIONARY)
                ?: Defaults.PREF_VOICE_STT_DICTIONARY
        } else {
            prefs.getString(Settings.PREF_VOICE_TRANSCRIPTION_DICTIONARY, Defaults.PREF_VOICE_TRANSCRIPTION_DICTIONARY)
                ?: Defaults.PREF_VOICE_TRANSCRIPTION_DICTIONARY
        }
        val expectedLanguages = if (useDedicatedStt) {
            prefs.getString(Settings.PREF_VOICE_STT_EXPECTED_LANGUAGES, Defaults.PREF_VOICE_STT_EXPECTED_LANGUAGES)
                ?: Defaults.PREF_VOICE_STT_EXPECTED_LANGUAGES
        } else {
            prefs.getString(Settings.PREF_VOICE_EXPECTED_LANGUAGES, Defaults.PREF_VOICE_EXPECTED_LANGUAGES)
                ?: Defaults.PREF_VOICE_EXPECTED_LANGUAGES
        }
        val languageHintEnabled = prefs.getBoolean(Settings.PREF_VOICE_LANGUAGE_HINT, Defaults.PREF_VOICE_LANGUAGE_HINT)
        val spaceHeuristicEnabled = prefs.getBoolean(Settings.PREF_VOICE_SPACE_HEURISTIC, Defaults.PREF_VOICE_SPACE_HEURISTIC)
        val useZdr = provider == AiProvider.OPENROUTER &&
            prefs.getBoolean(Settings.PREF_OPENROUTER_ZDR_ENABLED, Defaults.PREF_OPENROUTER_ZDR_ENABLED)

        // Wispr-Flow-style auto-polish: after the raw transcription comes back, optionally pipe it
        // through a second, text-only LLM call that cleans it up to the chosen level. Resolved
        // here on the main thread so the background job receives plain values.
        val polishEnabled = prefs.getBoolean(Settings.PREF_VOICE_AUTO_POLISH_ENABLED, Defaults.PREF_VOICE_AUTO_POLISH_ENABLED)
        val polishLevel = PolishLevel.fromPref(prefs.getString(Settings.PREF_VOICE_POLISH_LEVEL, Defaults.PREF_VOICE_POLISH_LEVEL))
        val polishSystemPrompt = polishPromptForLevel(polishLevel)
        val polishModelSelected = prefs.getString(Settings.PREF_VOICE_POLISH_MODEL, Defaults.PREF_VOICE_POLISH_MODEL) ?: Defaults.PREF_VOICE_POLISH_MODEL
        val polishModelCustom = prefs.getString(Settings.PREF_VOICE_POLISH_MODEL_CUSTOM, Defaults.PREF_VOICE_POLISH_MODEL_CUSTOM) ?: ""
        val polishModel = if (polishEnabled && polishSystemPrompt != null) {
            resolveProviderModel(polishModelSelected, polishModelCustom)
        } else null

        val model = resolveRecordingModel(prefs, useDedicatedStt)
        if (model == null) {
            wavFile.delete()
            currentUseDedicatedStt = false
            state = State.IDLE
            callbacks.onFinished()
            callbacks.onError(context.getString(R.string.voice_error_no_model))
            return
        }
        val localeHint = if (languageHintEnabled) callbacks.getLocaleHint() else null
        val prompt = resolveVoicePrompt(savedPrompt, localeHint, transcriptionDictionary, expectedLanguages)

        val allowReasoning = prefs.getBoolean(Settings.PREF_AI_ALLOW_REASONING, Defaults.PREF_AI_ALLOW_REASONING)
        val client = OpenRouterClient(
            apiKey = apiKey,
            model = model,
            systemPrompt = prompt.systemPrompt,
            runtimeInstruction = prompt.runtimeInstruction,
            provider = provider,
            useZeroDataRetention = useZdr,
            transcriptionMode = if (useDedicatedStt) VoiceTranscriptionMode.DEDICATED_STT else VoiceTranscriptionMode.CHAT_AUDIO,
            transcriptionLanguage = sttLanguageField(localeHint, expectedLanguages),
            disableReasoning = !allowReasoning,
            // The read clock only starts once the whole clip has been flushed, so this covers
            // server processing rather than upload. A clip up to 30 s keeps the historical 90 s;
            // a 5-minute clip gets 180 s instead of timing out at 90 s and being re-uploaded.
            readTimeoutMs = (30_000L + 2L * audioRecorder.lastDurationMs)
                .coerceIn(OpenRouterClient.DEFAULT_READ_TIMEOUT_MS.toLong(), 180_000L)
                .toInt(),
        )
        val requestToken = activeTranscriptionToken.incrementAndGet()
        transcriptionClient = client

        transcriptionJob = backgroundScope.launch(CoroutineName("VoiceTranscription")) {
            try {
                val transcription = sanitizeTranscription(runInterruptible { client.transcribe(wavFile) })
                if (client.didFallbackFromZdr) {
                    mainHandler.post { warnAfterZdrFallback(context, model) }
                }
                if (transcription.isBlank()) {
                    finishTranscription(
                        requestToken = requestToken,
                        error = context.getString(R.string.voice_error_transcription_failed),
                    )
                    return@launch
                }
                // Auto-polish stage. We swap transcriptionClient over so the manager-wide cancel
                // path tears down the polish connection if the user backs out. Any failure here
                // is non-fatal: we keep the raw transcription rather than dropping the user's
                // recording on the floor.
                val polished = if (polishEnabled && polishSystemPrompt != null && polishModel != null) {
                    val polishClient = OpenRouterClient(
                        apiKey = apiKey,
                        model = polishModel,
                        systemPrompt = polishSystemPrompt,
                        runtimeInstruction = null,
                        provider = provider,
                        useZeroDataRetention = useZdr,
                        disableReasoning = !allowReasoning,
                        totalBudgetMs = AI_TEXT_REQUEST_BUDGET_MS,
                    )
                    transcriptionClient = polishClient
                    try {
                        val raw = runInterruptible { polishClient.fixText(transcription) }
                        if (polishClient.didFallbackFromZdr) {
                            mainHandler.post { warnAfterZdrFallback(context, polishModel) }
                        }
                        sanitizeTranscription(raw).takeIf { it.isNotBlank() } ?: transcription
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (ie: InterruptedException) {
                        throw ie
                    } catch (pe: Exception) {
                        if (polishClient.didFallbackFromZdr) {
                            mainHandler.post { warnAfterZdrFallback(context, polishModel) }
                        }
                        if (BuildConfig.DEBUG) Log.w(TAG, "Polish failed; falling back to raw transcription", pe)
                        transcription
                    } finally {
                        transcriptionClient = client
                    }
                } else transcription
                // Spacing is decided from the text around the caret, so it has to be read when the
                // transcript is committed, not when the upload started. Typing during the upload is
                // allowed, so a snapshot taken before the request can easily describe a caret that
                // no longer exists and produce "andhello".
                finishTranscription(
                    requestToken = requestToken,
                    result = polished,
                    spaceHeuristicEnabled = spaceHeuristicEnabled,
                )
            } catch (e: CancellationException) {
                if (BuildConfig.DEBUG) Log.i(TAG, "Transcription cancelled")
                finishTranscription(requestToken = requestToken)
            } catch (e: InterruptedException) {
                if (BuildConfig.DEBUG) Log.i(TAG, "Transcription cancelled")
                finishTranscription(requestToken = requestToken)
            } catch (e: Exception) {
                if (client.didFallbackFromZdr) {
                    mainHandler.post { warnAfterZdrFallback(context, model) }
                }
                Log.e(TAG, "Transcription failed", e)
                finishTranscription(
                    requestToken = requestToken,
                    error = safeUserFacingError(context, e, R.string.voice_error_transcription_failed),
                )
            } finally {
                // Best-effort: delete the audio after the request, whether it succeeded or not.
                if (wavFile.exists()) wavFile.delete()
            }
        }
    }

    /** Cancel either a live recording or an in-flight upload. */
    @Synchronized
    fun cancelRecording() {
        onDeviceRecognizer?.let { recognizer ->
            recognizer.cancel()
            onDeviceRecognizer = null
            // Bump the token so a result already posted by the platform is dropped on arrival.
            activeTranscriptionToken.incrementAndGet()
            isStopFinalizing = false
            currentUseDedicatedStt = false
            state = State.IDLE
            callbacks.onFinished()
            return
        }
        when (state) {
            State.RECORDING -> {
                recordingWatchdogJob?.cancel()
                recordingWatchdogJob = null
                audioRecorder.cancel()
                // If a stop() was already in flight, its finalize callback will see state==IDLE
                // and discard the resulting file. Otherwise, the loop's finally deletes it.
                stopFinalizeJob?.cancel()
                stopFinalizeJob = null
                isStopFinalizing = false
                currentUseDedicatedStt = false
                currentAudioFile = null
                state = State.IDLE
                callbacks.onFinished()
            }
            State.TRANSCRIBING -> {
                activeTranscriptionToken.incrementAndGet()
                transcriptionClient?.cancel()
                transcriptionJob?.cancel()
                transcriptionJob = null
                transcriptionClient = null
                currentUseDedicatedStt = false
                // The transcription thread's finally block will handle file deletion; only
                // reach in here if it couldn't start.
                currentAudioFile?.takeIf { it.exists() }?.delete()
                currentAudioFile = null
                state = State.IDLE
                callbacks.onFinished()
            }
            State.IDLE -> Unit
        }
    }

    /** Cancel any in-flight work and tear down the background scope. Call from IME onDestroy. */
    fun release() {
        cancelRecording()
        recordingWatchdogJob?.cancel()
        recordingWatchdogJob = null
        audioRecorder.release()
        backgroundScope.cancel()
    }

    /**
     * Recordings go to credential-encrypted storage, so no clip is readable before the first
     * unlock (PRIV-002). If that dir is not available, the default cache dir is used, as before.
     */
    private fun cacheAudioDir(): File {
        credentialProtectedDataDir(context)?.let { File(it, "cache/$AUDIO_CACHE_SUBDIR") }
            ?.takeIf { it.isDirectory || it.mkdirs() }
            ?.let { return it }
        val dir = File(context.cacheDir, AUDIO_CACHE_SUBDIR)
        dir.mkdirs()
        return dir
    }

    /** Deletes the rec_*.wav clips that were last changed before [cutoff] (epoch ms). */
    private fun sweepOrphanRecordings(cutoff: Long) {
        runCatching {
            // Also sweep the old device-protected dir, so that no clip from an older version stays.
            listOf(File(context.cacheDir, AUDIO_CACHE_SUBDIR), cacheAudioDir()).distinct().forEach { dir ->
                dir.listFiles()?.forEach { file ->
                    if (file.name.startsWith("rec_") && file.extension.equals("wav", ignoreCase = true)
                        && file.lastModified() < cutoff
                    ) {
                        file.delete()
                    }
                }
            }
        }
    }

    private fun sanitizeTranscription(raw: String): String =
        sanitizeModelOutput(raw, MAX_TRANSCRIPTION_LENGTH)

    /**
     * @param spaceHeuristicEnabled when true, [applySpacing] is evaluated here — on the main
     *   thread, immediately before delivery — so the surrounding-text snapshot describes the caret
     *   as it is now rather than as it was before the network round trip.
     */
    private fun finishTranscription(
        requestToken: Long,
        result: String? = null,
        error: String? = null,
        spaceHeuristicEnabled: Boolean = false,
    ) {
        mainHandler.post {
            if (activeTranscriptionToken.get() != requestToken) {
                return@post
            }
            transcriptionJob = null
            transcriptionClient = null
            onDeviceRecognizer = null
            currentUseDedicatedStt = false
            isStopFinalizing = false
            state = State.IDLE
            callbacks.onFinished()
            if (!result.isNullOrEmpty()) {
                val spaced = if (spaceHeuristicEnabled) {
                    applySpacing(result, callbacks.getSpacingContext())
                } else {
                    result
                }
                callbacks.onTranscriptionResult(spaced)
            } else if (!error.isNullOrEmpty()) {
                callbacks.onError(error)
            }
        }
    }

}
