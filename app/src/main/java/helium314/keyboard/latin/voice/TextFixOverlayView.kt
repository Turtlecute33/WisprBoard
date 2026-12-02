// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import helium314.keyboard.event.HapticEvent
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.AudioAndHapticFeedbackManager
import helium314.keyboard.latin.R
import helium314.keyboard.latin.common.ColorType
import helium314.keyboard.latin.settings.Settings
import kotlin.reflect.KMutableProperty0

/**
 * Overlay shown in the suggestion strip during a text-fix round-trip.
 *
 * States:
 *  - working: shows "Fixing…" status while the request is in flight.
 *  - result: shows the proposed text plus Replace/Discard buttons. A tap on the text opens
 *    [TextFixPanelView] with the full text over the keys.
 */
class TextFixOverlayView(context: Context) : LinearLayout(context) {

    private val pulseView: AiPulseView
    private val statusText: TextView
    private val resultText: TextView
    private val replaceButton: TextView
    private val discardButton: TextView

    var onReplaceClick: (() -> Unit)? = null
    var onDiscardClick: (() -> Unit)? = null
    private var lastReplaceClickMs = 0L
    private var lastDiscardClickMs = 0L
    private var textColor = 0
    private var proposedText: String? = null
    private var panel: TextFixPanelView? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        setPadding(dp(12), 0, dp(12), 0)

        pulseView = AiPulseView(context).apply {
            layoutParams = LayoutParams(dp(44), dp(20)).apply { marginEnd = dp(12) }
            visibility = View.GONE
        }
        statusText = TextView(context).apply {
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            // Weighted like every sibling overlay's status line. With WRAP_CONTENT it was the only
            // weightless child in the error state, so a long provider message soaked up the whole
            // strip and squeezed Discard — the one button that state offers — to zero width.
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
            visibility = View.GONE
        }
        resultText = TextView(context).apply {
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(12)
            }
            // Two lines are not sufficient to read a long proposal (UX-002): a tap shows all of it.
            isClickable = true
            isFocusable = true
            setOnClickListener { togglePanel() }
            ViewCompat.replaceAccessibilityAction(
                this, AccessibilityActionCompat.ACTION_CLICK, context.getString(R.string.text_fix_show_full), null
            )
        }
        discardButton = makeDiscardButton()
        replaceButton = makeReplaceButton()

        addView(pulseView)
        addView(statusText)
        addView(resultText)
        addView(discardButton)
        addView(replaceButton)
    }

    private fun makeDiscardButton() = makePillButton(R.string.text_fix_discard, isPrimary = false) {
        debounceClick(::lastDiscardClickMs) { onDiscardClick?.invoke() }
    }

    private fun makeReplaceButton() = makePillButton(R.string.text_fix_replace, isPrimary = true) {
        debounceClick(::lastReplaceClickMs) { onReplaceClick?.invoke() }
    }

    private fun makePillButton(labelRes: Int, isPrimary: Boolean, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = context.getString(labelRes)
            textSize = 12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            isAllCaps = false
            // The click handler plays the keyboard feedback. No second system click sound.
            isSoundEffectsEnabled = false
            minHeight = dp(48)
            minWidth = dp(64)
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
            }
            background = bg
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                // Space between siblings; the left-most button gets gap from the text via its own
                // space, the primary button gets a small trailing margin from the strip edge.
                marginStart = dp(8)
            }
            setOnClickListener { onClick() }
        }
    }

    fun setColors(textColor: Int) {
        this.textColor = textColor
        pulseView.meterColor = textColor
        statusText.setTextColor(textColor)
        resultText.setTextColor(textColor)
        colorButtons(replaceButton, discardButton)
    }

    private fun colorButtons(replace: TextView, discard: TextView) {
        // Primary (Replace): strong filled background with full-opacity text.
        replace.setTextColor(textColor)
        (replace.background as? GradientDrawable)
            ?.setColor((textColor and 0x00FFFFFF) or 0x55000000)
        // Secondary (Discard): muted text, subtle fill to keep it clearly recessive.
        discard.setTextColor((textColor and 0x00FFFFFF) or 0xB0000000.toInt())
        (discard.background as? GradientDrawable)
            ?.setColor((textColor and 0x00FFFFFF) or 0x18000000)
    }

    /** Opens or closes the full proposal over the keys. */
    private fun togglePanel() {
        if (panel != null) {
            closePanel()
            return
        }
        val text = proposedText ?: return
        val keyboardArea = KeyboardSwitcher.getInstance().wrapperView as? ViewGroup ?: return
        if (keyboardArea.height == 0) return
        val discard = makeDiscardButton()
        val replace = makeReplaceButton()
        colorButtons(replace, discard)
        val background = Settings.getValues().mColors.get(ColorType.MAIN_BACKGROUND) or 0xFF000000.toInt()
        val newPanel = TextFixPanelView(context, text, keyboardArea.height, textColor, background, discard, replace)
        // The keyboard area is always LTR. The panel follows the strip, so the buttons keep their side.
        newPanel.layoutDirection = layoutDirection
        keyboardArea.addView(newPanel)
        panel = newPanel
    }

    private fun closePanel() {
        val current = panel ?: return
        panel = null
        (current.parent as? ViewGroup)?.removeView(current)
    }

    fun showWorking() {
        closePanel()
        proposedText = null
        statusText.text = context.getString(R.string.text_fix_working)
        // Something has to move while the provider thinks, or a multi-second wait behind static
        // text reads as a dead keyboard.
        pulseView.visibility = View.VISIBLE
        pulseView.resetToIdlePulse()
        statusText.visibility = View.VISIBLE
        resultText.visibility = View.GONE
        // INVISIBLE keeps the slot. Replace must not appear in the place of Discard.
        replaceButton.visibility = View.INVISIBLE
        discardButton.visibility = View.VISIBLE
        announceForAccessibility(statusText.text)
    }

    fun showResult(proposed: String) {
        closePanel()
        proposedText = proposed
        stopPulse()
        statusText.visibility = View.GONE
        resultText.text = proposed
        resultText.visibility = View.VISIBLE
        replaceButton.visibility = View.VISIBLE
        discardButton.visibility = View.VISIBLE
        announceForAccessibility(context.getString(R.string.text_fix_result_a11y, proposed))
    }

    fun showError(message: String) {
        closePanel()
        proposedText = null
        stopPulse()
        statusText.text = message
        statusText.visibility = View.VISIBLE
        resultText.visibility = View.GONE
        replaceButton.visibility = View.GONE
        discardButton.visibility = View.VISIBLE
        announceForAccessibility(message)
    }

    /** Every state that is not "waiting" must stop the animator, or the IME window never idles. */
    private fun stopPulse() {
        pulseView.stopPulse()
        pulseView.visibility = View.GONE
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        pulseView.stopPulse()
        // Each way that hides the overlay (Replace, Discard, typing, a hide) removes it from the
        // strip, so the panel closes with it and never stays over the keys alone.
        closePanel()
    }

    private fun debounceClick(lastClickMs: KMutableProperty0<Long>, action: () -> Unit) {
        // Replace and Discard both mutate persistent state (cancelling an in-flight request or
        // committing a text replacement). A double-tap should never fire the callback twice.
        // The window is per-button: a shared one let a tap on Replace swallow a deliberate tap on
        // Discard moments later, which is a different action, not a double-tap.
        val now = SystemClock.elapsedRealtime()
        if (now - lastClickMs.get() < 300L) return
        lastClickMs.set(now)
        // The same key feedback as the other strip buttons (R-24).
        AudioAndHapticFeedbackManager.getInstance().performHapticAndAudioFeedback(KeyCode.NOT_SPECIFIED, this, HapticEvent.KEY_PRESS)
        action()
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()
}
