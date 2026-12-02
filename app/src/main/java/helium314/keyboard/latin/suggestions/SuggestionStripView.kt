/*
 * Copyright (C) 2011 The Android Open Source Project
 * modified
 * SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
 */
package helium314.keyboard.latin.suggestions

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.GestureDetector.SimpleOnGestureListener
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.View.OnLongClickListener
import android.view.animation.DecelerateInterpolator
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.core.view.isVisible
import helium314.keyboard.compat.isDeviceLocked
import helium314.keyboard.event.HapticEvent
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.keyboard.internal.KeyboardIconsSet
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.AudioAndHapticFeedbackManager
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.R
import helium314.keyboard.latin.SuggestedWords
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo
import helium314.keyboard.latin.common.ColorType
import helium314.keyboard.latin.common.Colors
import helium314.keyboard.latin.common.Constants
import helium314.keyboard.latin.define.DebugFlags
import helium314.keyboard.latin.settings.DebugSettings
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.ToolbarKey
import helium314.keyboard.latin.utils.ToolbarMode
import helium314.keyboard.latin.utils.addPinnedKey
import helium314.keyboard.latin.utils.createToolbarKey
import helium314.keyboard.latin.utils.dpToPx
import helium314.keyboard.latin.utils.getCodeForToolbarKey
import helium314.keyboard.latin.utils.getCodeForToolbarKeyLongClick
import helium314.keyboard.latin.utils.getEnabledToolbarKeys
import helium314.keyboard.latin.utils.getPinnedToolbarKeys
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.utils.removeFirst
import helium314.keyboard.latin.utils.removePinnedKey
import helium314.keyboard.latin.utils.setToolbarButtonsActivatedStateOnPrefChange
import helium314.keyboard.latin.voice.RecordingOverlayView
import helium314.keyboard.latin.voice.TextFixOverlayView
import helium314.keyboard.latin.voice.TranslateOverlayView
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min
import androidx.core.view.isGone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@SuppressLint("InflateParams")
class SuggestionStripView(context: Context, attrs: AttributeSet?, defStyle: Int) :
    RelativeLayout(context, attrs, defStyle), View.OnClickListener, OnLongClickListener, OnSharedPreferenceChangeListener {

    /** Construct a [SuggestionStripView] for showing suggestions to be picked by the user. */
    constructor(context: Context, attrs: AttributeSet?) : this(context, attrs, R.attr.suggestionStripViewStyle)

    interface Listener {
        fun pickSuggestionManually(word: SuggestedWordInfo?)
        fun onCodeInput(primaryCode: Int, x: Int, y: Int, isKeyRepeat: Boolean)
        fun removeSuggestion(word: String?)
        fun removeExternalSuggestions()
        fun onSwipeDownOnToolbar()
    }

    private val moreSuggestionsContainer: View
    private val wordViews = ArrayList<TextView>()
    private val debugInfoViews = ArrayList<TextView>()
    private val dividerViews = ArrayList<View>()

    // View-scoped coroutines so updateKeys() callbacks don't outlive the view (avoids leaking
    // a strong reference to LatinIME via GlobalScope). Recreated on each attach so the view can
    // be reattached after detach.
    private var viewScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    init {
        val inflater = LayoutInflater.from(context)
        inflater.inflate(R.layout.suggestions_strip, this)
        moreSuggestionsContainer = inflater.inflate(R.layout.more_suggestions, null)

        val colors = Settings.getValues().mColors
        colors.setBackground(this, ColorType.STRIP_BACKGROUND)
        val customTypeface = Settings.getInstance().customTypeface
        repeat(SuggestedWords.MAX_SUGGESTIONS) {
            val word = TextView(context, null, R.attr.suggestionWordStyle)
            word.contentDescription = resources.getString(R.string.spoken_empty_suggestion)
            word.setOnClickListener(this)
            word.setOnLongClickListener(this)
            if (customTypeface != null)
                word.typeface = customTypeface
            colors.setBackground(word, ColorType.STRIP_BACKGROUND)
            wordViews.add(word)
            val divider = inflater.inflate(R.layout.suggestion_divider, null)
            dividerViews.add(divider)
            val info = TextView(context, null, R.attr.suggestionWordStyle)
            info.setTextColor(colors.get(ColorType.KEY_TEXT))
            info.setTextSize(TypedValue.COMPLEX_UNIT_DIP, DEBUG_INFO_TEXT_SIZE_IN_DIP)
            debugInfoViews.add(info)
        }

        DEBUG_SUGGESTIONS = context.prefs().getBoolean(DebugSettings.PREF_SHOW_SUGGESTION_INFOS, Defaults.PREF_SHOW_SUGGESTION_INFOS)
    }

    // toolbar views, drawables and setup
    private val toolbar: ViewGroup = findViewById(R.id.toolbar)
    private val toolbarContainer: View = findViewById(R.id.toolbar_container)
    private val pinnedKeys: ViewGroup = findViewById(R.id.pinned_keys)
    private val suggestionsStrip: ViewGroup = findViewById(R.id.suggestions_strip)
    private val toolbarExpandKey = findViewById<ImageButton>(R.id.suggestions_strip_toolbar_key)
    private val incognitoIcon = KeyboardIconsSet.instance.getNewDrawable(ToolbarKey.INCOGNITO.name, context)
    private val toolbarArrowIcon = KeyboardIconsSet.instance.getNewDrawable(KeyboardIconsSet.NAME_TOOLBAR_KEY, context)
    private val defaultToolbarBackground: Drawable = toolbarExpandKey.background
    private val enabledToolKeyBackground = GradientDrawable()
    private var direction = 1 // 1 if LTR, -1 if RTL

    /**
     * Cached lock-screen state. [isDeviceLocked] is a synchronous binder round trip to
     * system_server, and it was called once from [setToolbarVisibility] and once from [updateKeys]
     * on *every* suggestion refresh — up to two IPCs per keystroke at the strip's 100 ms cadence,
     * on the typing thread.
     *
     * Declared here rather than after the init blocks on purpose: `init` calls both of those
     * methods, and a field initialised later would read `false` during construction and hide the
     * toolbar on a locked device.
     *
     * Refreshed from [refreshLockedState], not on a TTL — the value gates a privacy check, so it
     * must never be allowed to go stale by accident.
     */
    private var deviceLocked = isDeviceLocked(context)
    /** Last requested toolbar visibility, so an unlock can restore what the user actually had. */
    private var toolbarWanted = false

    private val toolbarKeyLayoutParams = LinearLayout.LayoutParams(
        resources.getDimensionPixelSize(R.dimen.config_suggestions_strip_edge_key_width),
        LinearLayout.LayoutParams.MATCH_PARENT
    )

    init {
        val colors = Settings.getValues().mColors

        // expand key
        // weird way of setting size (default is config_suggestions_strip_edge_key_width)
        // but better not change it or people will complain
        val toolbarHeight = min(toolbarExpandKey.layoutParams.height, resources.getDimension(R.dimen.config_suggestions_strip_height).toInt())
        toolbarExpandKey.layoutParams.height = toolbarHeight
        toolbarExpandKey.layoutParams.width = toolbarHeight // we want it square
        colors.setBackground(toolbarExpandKey, ColorType.STRIP_BACKGROUND) // necessary because background is re-used for defaultToolbarBackground
        colors.setColor(toolbarExpandKey, ColorType.TOOL_BAR_EXPAND_KEY)
        colors.setColor(toolbarExpandKey.background, ColorType.TOOL_BAR_EXPAND_KEY_BACKGROUND)

        // background indicator for pinned keys
        val color = colors.get(ColorType.TOOL_BAR_KEY_ENABLED_BACKGROUND) or -0x1000000 // ignore alpha (in Java this is more readable 0xFF000000)
        enabledToolKeyBackground.colors = intArrayOf(color, Color.TRANSPARENT)
        enabledToolKeyBackground.gradientType = GradientDrawable.RADIAL_GRADIENT
        enabledToolKeyBackground.gradientRadius = resources.getDimensionPixelSize(R.dimen.config_suggestions_strip_height) / 2.1f

        val mToolbarMode = if (isGone) ToolbarMode.HIDDEN else Settings.getValues().mToolbarMode
        if (mToolbarMode == ToolbarMode.TOOLBAR_KEYS) {
            setToolbarVisibility(true)
        }

        // toolbar keys setup
        if (mToolbarMode == ToolbarMode.TOOLBAR_KEYS || mToolbarMode == ToolbarMode.EXPANDABLE) {
            for (key in getEnabledToolbarKeys(context.prefs())) {
                val button = createToolbarKey(context, key)
                button.layoutParams = toolbarKeyLayoutParams
                setupKey(button, colors)
                toolbar.addView(button)
            }
        }
        if (!isGone && !Settings.getValues().mSuggestionStripHiddenPerUserSettings) {
            for (pinnedKey in getPinnedToolbarKeys(context.prefs())) {
                val button = createToolbarKey(context, pinnedKey)
                button.layoutParams = toolbarKeyLayoutParams
                setupKey(button, colors)
                pinnedKeys.addView(button)
                val pinnedKeyInToolbar = toolbar.findViewWithTag<View>(pinnedKey)
                if (pinnedKeyInToolbar != null && Settings.getValues().mQuickPinToolbarKeys)
                    pinnedKeyInToolbar.background = enabledToolKeyBackground
            }
        }

        updateKeys()
    }

    private lateinit var listener: Listener
    private var suggestedWords = SuggestedWords.getEmptyInstance()
    private var startIndexOfMoreSuggestions = 0
    private var isExternalSuggestionVisible = false // Required to disable the more suggestions if other suggestions are visible
    private val layoutHelper = SuggestionStripLayoutHelper(context, attrs, defStyle, wordViews, dividerViews, debugInfoViews)
    private val moreSuggestionsView = moreSuggestionsContainer.findViewById<MoreSuggestionsView>(R.id.more_suggestions_view).apply {
        val slidingListener = object : SimpleOnGestureListener() {
            override fun onScroll(down: MotionEvent?, me: MotionEvent, deltaX: Float, deltaY: Float): Boolean {
                if (down == null) return false
                val dy = me.y - down.y
                val dx = me.x - down.x

                if (Settings.getValues().mToolbarSwipeDownToHide && dy > 50.dpToPx(resources) && abs(dy) > abs(dx)) {
                    listener.onSwipeDownOnToolbar()
                    return true
                }

                return if (!isExternalSuggestionVisible && toolbarContainer.visibility != VISIBLE && deltaY > 0 && dy < (-10).dpToPx(resources)) showMoreSuggestions()
                else false
            }
        }
        gestureDetector = GestureDetector(context, slidingListener)
    }

    // public stuff

    val isShowingMoreSuggestionPanel get() = moreSuggestionsView.isShowingInParent

    /** A connection back to the input method. */
    fun setListener(newListener: Listener, inputView: View) {
        listener = newListener
        moreSuggestionsView.listener = newListener
        moreSuggestionsView.mainKeyboardView = inputView.findViewById(R.id.keyboard_view)
    }

    fun setRtl(isRtlLanguage: Boolean) {
        val newLayoutDirection: Int
        if (!Settings.getValues().mVarToolbarDirection)
            newLayoutDirection = LAYOUT_DIRECTION_LOCALE
        else {
            newLayoutDirection = if (isRtlLanguage) LAYOUT_DIRECTION_RTL else LAYOUT_DIRECTION_LTR
            direction = if (isRtlLanguage) -1 else 1
            toolbarExpandKey.scaleX = (if (toolbarContainer.visibility != VISIBLE) 1f else -1f) * direction
        }
        layoutDirection = newLayoutDirection
        suggestionsStrip.layoutDirection = newLayoutDirection
    }

    /**
     * While an AI overlay shows, only remember the request: "auto show/hide toolbar" and the
     * pinned keys must not cover the overlay and its Cancel or Replace button (R-44).
     */
    fun setToolbarVisibility(toolbarVisible: Boolean) {
        if (hasOverlay) {
            toolbarVisibleBeforeOverlay = toolbarVisible
            return
        }
        applyToolbarVisibility(toolbarVisible)
    }

    private fun applyToolbarVisibility(toolbarVisible: Boolean) {
        toolbarWanted = toolbarVisible
        // avoid showing toolbar keys when locked
        val locked = deviceLocked
        pinnedKeys.isVisible = !locked && !toolbarVisible
        suggestionsStrip.isVisible = locked || !toolbarVisible
        toolbarContainer.isVisible = !locked && toolbarVisible

        if (DEBUG_SUGGESTIONS) {
            for (view in debugInfoViews) {
                view.visibility = suggestionsStrip.visibility
            }
        }

        toolbarExpandKey.scaleX = (if (toolbarVisible && !locked) -1f else 1f) * direction
    }

    fun setSuggestions(suggestions: SuggestedWords, isRtlLanguage: Boolean) {
        // A voice / text fix / translate overlay owns the strip until it is dismissed. Clearing it
        // for a routine suggestion refresh detached the overlay and left the feature running with
        // no visible indicator or button.
        if (hasOverlay) return
        clear()
        setRtl(isRtlLanguage)
        suggestedWords = suggestions
        startIndexOfMoreSuggestions = layoutHelper.layoutAndReturnStartIndexOfMoreSuggestions(
            context, suggestedWords, suggestionsStrip, this
        )
        isExternalSuggestionVisible = false
        updateKeys()
        // Typing refreshes the strip on every keystroke; fading each of those refreshes
        // allocates an animator plus a hardware layer in the most latency-sensitive path in
        // the app, and mostly animates flicker since every word changes anyway. Fade only
        // non-typing updates (predictions after commit, recorrection, batch results). The
        // gesture updates come about each 100 ms during a glide, so they do not fade (R-06).
        if (suggestions.mInputStyle != SuggestedWords.INPUT_STYLE_TYPING
            && suggestions.mInputStyle != SuggestedWords.INPUT_STYLE_UPDATE_BATCH) animateSuggestionsIn()
    }

    // Gentle, fast fade so refreshed suggestions ease in instead of hard-swapping on every keystroke.
    // Kept short and subtle to stay smooth during fast typing.
    private fun animateSuggestionsIn() {
        if (!suggestionsStrip.isVisible) return // don't animate while the toolbar covers the strip
        suggestionsStrip.animate().cancel()
        suggestionsStrip.alpha = SUGGESTIONS_FADE_IN_START_ALPHA
        suggestionsStrip.animate()
            .alpha(1f)
            .withLayer() // composite the strip once per frame instead of per child
            .setDuration(SUGGESTIONS_FADE_IN_DURATION)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction { suggestionsStrip.alpha = 1f } // a cancelled fade must not leave the strip translucent
            .start()
    }

    fun setExternalSuggestionView(view: View?, addCloseButton: Boolean) {
        if (hasOverlay) return // clipboard chips and inline autofill must not evict a live overlay
        attachExternalSuggestionView(view, addCloseButton)
    }

    private fun attachExternalSuggestionView(view: View?, addCloseButton: Boolean) {
        clear()
        isExternalSuggestionVisible = true

        if (addCloseButton) {
            val wrapper = LinearLayout(context)
            wrapper.layoutParams = LinearLayout.LayoutParams(suggestionsStrip.width - 30.dpToPx(resources), LayoutParams.MATCH_PARENT)
            wrapper.addView(view)
            suggestionsStrip.addView(wrapper)

            val closeButton = createToolbarKey(context, ToolbarKey.CLOSE_HISTORY)
            closeButton.layoutParams = toolbarKeyLayoutParams
            setupKey(closeButton, Settings.getValues().mColors)
            closeButton.setOnClickListener {
                listener.removeExternalSuggestions()
            }
            suggestionsStrip.addView(closeButton)
        } else {
            suggestionsStrip.addView(view)
        }

        if (Settings.getValues().mAutoHideToolbar) setToolbarVisibility(false)
    }

    // --- Shared overlay plumbing (voice, text fix, translate) ---

    /** Toolbar state to put back once the overlay goes; null while no overlay is installed. */
    private var toolbarVisibleBeforeOverlay: Boolean? = null

    private val hasOverlay get() = recordingOverlay != null || textFixOverlay != null || translateOverlay != null

    /**
     * Installs an overlay and makes sure it is actually on screen. These overlays are the only
     * surface their feature has, so — unlike a clipboard chip — they must show even when the
     * toolbar is expanded, which hides [suggestionsStrip] entirely.
     */
    private fun showOverlay(view: View) {
        // Not toolbarContainer.isVisible: on a locked device it is false, and the restore would
        // then keep the toolbar hidden after the unlock.
        if (toolbarVisibleBeforeOverlay == null) toolbarVisibleBeforeOverlay = toolbarWanted
        applyToolbarVisibility(false)
        pinnedKeys.isVisible = false // an unweighted sibling would squeeze the overlay off-screen
        attachExternalSuggestionView(view, false)
    }

    private fun hideOverlay() {
        clear()
        isExternalSuggestionVisible = false
        toolbarVisibleBeforeOverlay?.let { applyToolbarVisibility(it) }
        toolbarVisibleBeforeOverlay = null
        // Refill the strip that clear() emptied. Updates were dropped while the overlay was up.
        if (!hasOverlay) listener.removeExternalSuggestions()
    }

    private var recordingOverlay: RecordingOverlayView? = null
    private var onStopRecording: Runnable? = null
    private var onCancelRecording: Runnable? = null
    private var voiceTelemetryProvider: (() -> Pair<Double, Long>)? = null

    fun setOnStopRecording(callback: Runnable?) {
        onStopRecording = callback
    }

    fun setOnCancelRecording(callback: Runnable?) {
        onCancelRecording = callback
    }

    fun setVoiceTelemetryProvider(provider: (() -> Pair<Double, Long>)?) {
        voiceTelemetryProvider = provider
    }

    // The overlay is attached before its state is set: announceForAccessibility is a no-op on a
    // detached view, so TalkBack never heard "recording started" the other way round.
    fun showRecordingOverlay() {
        ensureRecordingOverlay().showRecording()
    }

    fun showTranscribingOverlay() {
        // The overlay may be absent if the strip was recreated while the upload was in flight
        // (theme reload, configuration change) — create it so the transcribing state still shows.
        ensureRecordingOverlay().showTranscribing()
    }

    private fun ensureRecordingOverlay(): RecordingOverlayView {
        val overlay = recordingOverlay ?: RecordingOverlayView(context).also {
            it.setColors(Settings.getValues().mColors.get(ColorType.KEY_TEXT))
            it.onStopClick = { onStopRecording?.run() }
            it.onCancelClick = { onCancelRecording?.run() }
            it.telemetryProvider = voiceTelemetryProvider
            recordingOverlay = it
        }
        if (overlay.parent == null) showOverlay(overlay)
        return overlay
    }

    fun hideRecordingOverlay() {
        val overlay = recordingOverlay ?: return
        overlay.stopAnimation()
        recordingOverlay = null
        hideOverlay()
    }

    // --- Text fix overlay ---

    private var textFixOverlay: TextFixOverlayView? = null
    private var onReplaceTextFix: Runnable? = null
    private var onDiscardTextFix: Runnable? = null

    fun setOnReplaceTextFix(callback: Runnable?) {
        onReplaceTextFix = callback
    }

    fun setOnDiscardTextFix(callback: Runnable?) {
        onDiscardTextFix = callback
    }

    fun showTextFixWorking() {
        ensureTextFixOverlay().showWorking()
    }

    fun showTextFixResult(proposed: String) {
        // The overlay may be absent if the strip was recreated with a proposal still pending
        // (theme reload, configuration change) — create it so the proposal is still shown.
        ensureTextFixOverlay().showResult(proposed)
    }

    fun showTextFixError(message: String) {
        ensureTextFixOverlay().showError(message)
    }

    private fun ensureTextFixOverlay(): TextFixOverlayView {
        val overlay = textFixOverlay ?: TextFixOverlayView(context).also {
            it.setColors(Settings.getValues().mColors.get(ColorType.KEY_TEXT))
            it.onReplaceClick = { onReplaceTextFix?.run() }
            it.onDiscardClick = { onDiscardTextFix?.run() }
            textFixOverlay = it
        }
        if (overlay.parent == null) showOverlay(overlay)
        return overlay
    }

    fun hideTextFixOverlay() {
        if (textFixOverlay == null) return
        textFixOverlay = null
        hideOverlay()
    }

    // --- Translate overlay ---

    private var translateOverlay: TranslateOverlayView? = null
    private var onPickTranslateLanguage: ((String) -> Unit)? = null
    private var onCancelTranslate: Runnable? = null
    private var onRetryTranslate: Runnable? = null

    fun setOnPickTranslateLanguage(callback: ((String) -> Unit)?) {
        onPickTranslateLanguage = callback
    }

    fun setOnCancelTranslate(callback: Runnable?) {
        onCancelTranslate = callback
    }

    fun setOnRetryTranslate(callback: Runnable?) {
        onRetryTranslate = callback
    }

    fun showTranslateLanguages(languages: List<String>, fromClipboard: Boolean) {
        ensureTranslateOverlay().showLanguages(languages, fromClipboard)
    }

    fun showTranslateWorking() {
        ensureTranslateOverlay().showWorking()
    }

    fun showTranslateError(message: String, canRetry: Boolean) {
        ensureTranslateOverlay().showError(message, canRetry)
    }

    private fun ensureTranslateOverlay(): TranslateOverlayView {
        val overlay = translateOverlay ?: TranslateOverlayView(context).also {
            it.setColors(Settings.getValues().mColors.get(ColorType.KEY_TEXT))
            it.onLanguageClick = { language -> onPickTranslateLanguage?.invoke(language) }
            it.onCancelClick = { onCancelTranslate?.run() }
            it.onRetryClick = { onRetryTranslate?.run() }
            translateOverlay = it
        }
        if (overlay.parent == null) showOverlay(overlay)
        return overlay
    }

    fun hideTranslateOverlay() {
        if (translateOverlay == null) return
        translateOverlay = null
        hideOverlay()
    }

    fun setMoreSuggestionsHeight(remainingHeight: Int) {
        layoutHelper.setMoreSuggestionsHeight(remainingHeight)
    }

    fun dismissMoreSuggestionsPanel() {
        moreSuggestionsView.dismissPopupKeysPanel()
    }

    // overrides: necessarily public, but not used from outside

    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        setToolbarButtonsActivatedStateOnPrefChange(pinnedKeys, key)
        setToolbarButtonsActivatedStateOnPrefChange(toolbar, key)
        if (key == Settings.PREF_ALWAYS_INCOGNITO_MODE)
            viewScope.launch { delay(10); updateKeys() }
    }

    override fun onVisibilityChanged(view: View, visibility: Int) {
        super.onVisibilityChanged(view, visibility)
        // workaround for a bug with inline suggestions views that just keep showing up otherwise, https://github.com/HeliBorg/HeliBoard/pull/386
        if (view === this)
            suggestionsStrip.visibility = visibility
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!viewScope.isActive) viewScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        dismissMoreSuggestionsPanel()
        viewScope.cancel()
        // a fade cancelled by detaching must not leave the strip translucent on reattach
        suggestionsStrip.animate().cancel()
        suggestionsStrip.alpha = 1f
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Called by the framework when the size is known. Show the important notice if applicable.
        // This may be overridden by showing suggestions later, if applicable.
    }

    override fun dispatchPopulateAccessibilityEvent(event: AccessibilityEvent): Boolean {
        // Don't populate accessibility event with suggested words and voice key.
        return true
    }

    override fun onInterceptTouchEvent(motionEvent: MotionEvent): Boolean {
        // Detecting sliding up finger to show MoreSuggestionsView.
        return moreSuggestionsView.shouldInterceptTouchEvent(motionEvent)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(motionEvent: MotionEvent): Boolean {
        moreSuggestionsView.touchEvent(motionEvent)
        return true
    }

    override fun onClick(view: View) {
        AudioAndHapticFeedbackManager.getInstance().performHapticAndAudioFeedback(KeyCode.NOT_SPECIFIED, this, HapticEvent.KEY_PRESS)
        val tag = view.tag
        if (tag is ToolbarKey) {
            val code = getCodeForToolbarKey(tag)
            if (code != KeyCode.UNSPECIFIED) {
                // Toolbar keys reach the clipboard, selection and text of a possibly locked device,
                // so the lock state is re-checked here rather than trusted from the cache.
                if (refuseToolbarActionWhenLocked()) return
                Log.d(TAG, "click toolbar key $tag")
                listener.onCodeInput(code, Constants.SUGGESTION_STRIP_COORDINATE, Constants.SUGGESTION_STRIP_COORDINATE, false)
                return
            }
        }
        if (view === toolbarExpandKey) {
            if (refuseToolbarActionWhenLocked()) return
            setToolbarVisibility(toolbarContainer.visibility != VISIBLE)
        }

        // tag for word views is set in SuggestionStripLayoutHelper (setupWordViewsTextAndColor, layoutPunctuationSuggestions)
        if (tag is Int) {
            if (tag >= suggestedWords.size()) {
                return
            }
            val wordInfo = suggestedWords.getInfo(tag)
            listener.pickSuggestionManually(wordInfo)
        }
    }

    override fun onLongClick(view: View): Boolean {
        if (view.tag is ToolbarKey) {
            onLongClickToolbarKey(view)
            return true
        }
        return if (view is TextView && wordViews.contains(view)) {
            onLongClickSuggestion(view)
        } else {
            showMoreSuggestions()
        }
    }

    // actually private stuff

    private fun onLongClickToolbarKey(view: View) {
        val tag = view.tag as? ToolbarKey ?: return
        if (refuseToolbarActionWhenLocked()) return
        if (!Settings.getValues().mQuickPinToolbarKeys || view.parent === pinnedKeys) {
            val longClickCode = getCodeForToolbarKeyLongClick(tag)
            if (longClickCode != KeyCode.UNSPECIFIED) {
                listener.onCodeInput(longClickCode, Constants.SUGGESTION_STRIP_COORDINATE, Constants.SUGGESTION_STRIP_COORDINATE, false)
            }
        } else if (view.parent === toolbar) {
            val pinnedKeyView = pinnedKeys.findViewWithTag<View>(tag)
            if (pinnedKeyView == null) {
                addKeyToPinnedKeys(tag)
                toolbar.findViewWithTag<View>(tag).background = enabledToolKeyBackground
                addPinnedKey(context.prefs(), tag)
            } else {
                removePinnedKey(context.prefs(), tag)
                toolbar.findViewWithTag<View>(tag).background = defaultToolbarBackground.constantState?.newDrawable(resources)
                pinnedKeys.removeView(pinnedKeyView)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility") // no need for View#performClick, we only return false mostly anyway
    private fun onLongClickSuggestion(wordView: TextView): Boolean {
        var showIcon = true
        if (wordView.tag is Int) {
            val index = wordView.tag as Int
            if (index < suggestedWords.size() && suggestedWords.getInfo(index).mSourceDict == Dictionary.DICTIONARY_USER_TYPED)
                showIcon = false
        }
        if (showIcon) {
            val icon = KeyboardIconsSet.instance.getNewDrawable(KeyboardIconsSet.NAME_BIN, context)!!
            Settings.getValues().mColors.setColor(icon, ColorType.REMOVE_SUGGESTION_ICON)
            val w = icon.intrinsicWidth
            val h = icon.intrinsicHeight
            wordView.setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
            wordView.ellipsize = TextUtils.TruncateAt.END
            val downOk = AtomicBoolean(false)
            wordView.setOnTouchListener { _, motionEvent ->
                if (motionEvent.action == MotionEvent.ACTION_UP && downOk.get()) {
                    val x = motionEvent.x
                    val y = motionEvent.y
                    if (0 < x && x < w && 0 < y && y < h) {
                        removeSuggestion(wordView)
                        wordView.cancelLongPress()
                        wordView.isPressed = false
                        return@setOnTouchListener true
                    }
                } else if (motionEvent.action == MotionEvent.ACTION_DOWN) {
                    val x = motionEvent.x
                    val y = motionEvent.y
                    if (0 < x && x < w && 0 < y && y < h) {
                        downOk.set(true)
                    }
                }
                false
            }
        }
        if (DebugFlags.DEBUG_ENABLED && (isShowingMoreSuggestionPanel || !showMoreSuggestions())) {
            showSourceDict(wordView)
            return true
        }
        // Consume the long press when the bin shows. If not, the release picks the word.
        return showMoreSuggestions() || showIcon
    }

    private fun showMoreSuggestions(): Boolean {
        if (suggestedWords.size() <= startIndexOfMoreSuggestions) {
            return false
        }
        if (!moreSuggestionsView.show(
                suggestedWords, startIndexOfMoreSuggestions, moreSuggestionsContainer, layoutHelper, this
        ))
            return false
        for (i in 0..<startIndexOfMoreSuggestions) {
            wordViews[i].isPressed = false
        }
        return true
    }

    private fun showSourceDict(wordView: TextView) {
        val word = wordView.text.toString()
        val index = wordView.tag as? Int ?: return
        if (index >= suggestedWords.size()) return
        val info = suggestedWords.getInfo(index)
        if (info.word != word) return

        val text = info.mSourceDict.mDictType + ":" + info.mSourceDict.mLocale
        if (isShowingMoreSuggestionPanel) {
            moreSuggestionsView.dismissPopupKeysPanel()
        }
        KeyboardSwitcher.getInstance().showToast(text, true)
    }

    private fun removeSuggestion(wordView: TextView) {
        // Not wordView.text: the layout can shorten it with an ellipsis.
        val index = wordView.tag as? Int ?: return
        if (index >= suggestedWords.size()) return
        val word = suggestedWords.getInfo(index).word
        listener.removeSuggestion(word)
        moreSuggestionsView.dismissPopupKeysPanel()
        // show suggestions, but without the removed word
        val suggestedWordInfos = ArrayList<SuggestedWordInfo>()
        for (i in 0..<suggestedWords.size()) {
            val info = suggestedWords.getInfo(i)
            if (info.word != word) suggestedWordInfos.add(info)
        }
        suggestedWords.mRawSuggestions?.removeFirst { it.word == word }

        val newSuggestedWords = SuggestedWords(
            suggestedWordInfos, suggestedWords.mRawSuggestions, suggestedWords.typedWordInfo, suggestedWords.mTypedWordValid,
            suggestedWords.mWillAutoCorrect, suggestedWords.mIsObsoleteSuggestions, suggestedWords.mInputStyle, suggestedWords.mSequenceNumber
        )
        setSuggestions(newSuggestedWords, direction != 1)
        suggestionsStrip.isVisible = true

        // Show the toolbar if no suggestions are left and the "Auto show toolbar" setting is enabled
        if (this.suggestedWords.isEmpty && Settings.getValues().mAutoShowToolbar) {
            setToolbarVisibility(true)
        }
    }

    private fun clear() {
        suggestionsStrip.removeAllViews()
        if (DEBUG_SUGGESTIONS) removeAllDebugInfoViews()
        if (!toolbarContainer.isVisible)
            suggestionsStrip.isVisible = true
        dismissMoreSuggestionsPanel()
        for (word in wordViews) {
            word.setOnTouchListener(null)
        }
    }

    private fun removeAllDebugInfoViews() {
        for (debugInfoView in debugInfoViews) {
            val parent = debugInfoView.parent
            if (parent is ViewGroup) {
                parent.removeView(debugInfoView)
            }
        }
    }

    fun updateVoiceKey() {
        val show = Settings.getValues().mShowsVoiceInputKey
        toolbar.findViewWithTag<View>(ToolbarKey.VOICE)?.isVisible = show
        pinnedKeys.findViewWithTag<View>(ToolbarKey.VOICE)?.isVisible = show
    }

    private fun updateKeys() {
        updateVoiceKey()
        val settingsValues = Settings.getValues()

        val toolbarIsExpandable = settingsValues.mToolbarMode == ToolbarMode.EXPANDABLE
        if (settingsValues.mIncognitoModeEnabled) {
            toolbarExpandKey.setImageDrawable(incognitoIcon)
            toolbarExpandKey.isVisible = true
        } else {
            toolbarExpandKey.setImageDrawable(toolbarArrowIcon)
            toolbarExpandKey.isVisible = toolbarIsExpandable
        }

        // hide pinned keys if device is locked, and avoid expanding toolbar
        val hideToolbarKeys = deviceLocked
        toolbarExpandKey.setOnClickListener(if (hideToolbarKeys || !toolbarIsExpandable) null else this)
        pinnedKeys.visibility = if (hideToolbarKeys) GONE else suggestionsStrip.visibility
        isExternalSuggestionVisible = false
    }

    /**
     * Re-reads the lock-screen state. Called from `LatinIME.onWindowShown`, which is the only
     * moment the keyguard can change while this view is alive — it covers replying from the lock
     * screen and then unlocking.
     */
    fun refreshLockedState() {
        val locked = isDeviceLocked(context)
        if (locked == deviceLocked) return
        deviceLocked = locked
        // An AI overlay owns the strip while it is installed; re-applying visibility underneath it
        // would tear it down. The flag above is still updated, so the next repaint is correct.
        if (hasOverlay) return
        setToolbarVisibility(toolbarWanted)
        updateKeys()
    }

    /**
     * Re-reads the lock state at the moment a toolbar key is actually used.
     *
     * The cache is refreshed on window-show, which covers locking and unlocking the device — but
     * not a trust agent revoking trust *while* the user is replying from the lock screen, where the
     * reply field keeps focus and the IME window is never hidden. There is no broadcast for that,
     * so the check happens at the tap. One binder call per toolbar press, which is rare; keystrokes
     * stay IPC-free, which was the point of the cache.
     *
     * @return true when the device is locked and the action must not proceed.
     */
    private fun refuseToolbarActionWhenLocked(): Boolean {
        refreshLockedState()
        return deviceLocked
    }

    private fun addKeyToPinnedKeys(pinnedKey: ToolbarKey) {
        val original = toolbar.findViewWithTag<ImageButton>(pinnedKey) ?: return
        // copy the original key to a new ImageButton
        val copy = ImageButton(context, null, R.attr.suggestionWordStyle)
        copy.tag = pinnedKey
        copy.scaleType = original.scaleType
        copy.scaleX = original.scaleX
        copy.scaleY = original.scaleY
        copy.contentDescription = original.contentDescription
        copy.setImageDrawable(original.drawable)
        copy.layoutParams = original.layoutParams
        copy.isActivated = original.isActivated
        setupKey(copy, Settings.getValues().mColors)
        pinnedKeys.addView(copy)
    }

    private fun setupKey(view: ImageButton, colors: Colors) {
        view.setOnClickListener(this)
        view.setOnLongClickListener(this)
        colors.setColor(view, ColorType.TOOL_BAR_KEY)
        colors.setBackground(view, ColorType.STRIP_BACKGROUND)
    }

    companion object {
        @JvmField
        var DEBUG_SUGGESTIONS = false
        private const val DEBUG_INFO_TEXT_SIZE_IN_DIP = 6.5f
        private const val SUGGESTIONS_FADE_IN_DURATION = 80L
        private const val SUGGESTIONS_FADE_IN_START_ALPHA = 0.65f
        private val TAG = SuggestionStripView::class.java.simpleName
    }
}
