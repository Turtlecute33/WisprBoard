/*
 * Copyright (C) 2008 The Android Open Source Project
 * modified
 * SPDX-License-Identifier: Apache-2.0 AND GPL-3.0-only
 */

package helium314.keyboard.latin;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.inputmethodservice.InputMethodService;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Message;
import android.os.Process;
import android.util.PrintWriterPrinter;
import android.util.Printer;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.inputmethod.CompletionInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InlineSuggestion;
import android.view.inputmethod.InlineSuggestionsRequest;
import android.view.inputmethod.InlineSuggestionsResponse;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodSubtype;

import helium314.keyboard.accessibility.AccessibilityUtils;
import helium314.keyboard.compat.ConfigurationCompatKt;
import helium314.keyboard.compat.EditorInfoCompatUtils;
import helium314.keyboard.compat.ImeCompat;
import helium314.keyboard.compat.IsLockedCompatKt;
import helium314.keyboard.event.HapticEvent;
import helium314.keyboard.keyboard.KeyboardActionListener;
import helium314.keyboard.keyboard.KeyboardActionListenerImpl;
import helium314.keyboard.keyboard.emoji.EmojiPalettesView;
import helium314.keyboard.keyboard.emoji.EmojiSearchActivity;
import helium314.keyboard.keyboard.internal.KeyboardIconsSet;
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode;
import helium314.keyboard.latin.common.InsetsOutlineProvider;
import helium314.keyboard.dictionarypack.DictionaryPackConstants;
import helium314.keyboard.event.Event;
import helium314.keyboard.event.InputTransaction;
import helium314.keyboard.keyboard.Keyboard;
import helium314.keyboard.keyboard.KeyboardId;
import helium314.keyboard.keyboard.KeyboardLayoutSet;
import helium314.keyboard.keyboard.KeyboardSwitcher;
import helium314.keyboard.keyboard.MainKeyboardView;
import helium314.keyboard.latin.SuggestedWords.SuggestedWordInfo;
import helium314.keyboard.latin.common.ColorType;
import helium314.keyboard.latin.common.Constants;
import helium314.keyboard.latin.common.CoordinateUtils;
import helium314.keyboard.latin.common.InputPointers;
import helium314.keyboard.latin.common.ViewOutlineProviderUtilsKt;
import helium314.keyboard.latin.define.DebugFlags;
import helium314.keyboard.latin.inputlogic.InputLogic;
import helium314.keyboard.latin.personalization.PersonalizationHelper;
import helium314.keyboard.latin.settings.Defaults;
import helium314.keyboard.latin.settings.Settings;
import helium314.keyboard.latin.utils.DeviceProtectedUtils;
import helium314.keyboard.latin.settings.SettingsValues;
import helium314.keyboard.latin.suggestions.SuggestionStripView;
import helium314.keyboard.latin.suggestions.SuggestionStripViewAccessor;
import helium314.keyboard.latin.touchinputconsumer.GestureConsumer;
import helium314.keyboard.latin.utils.ColorUtilKt;
import helium314.keyboard.latin.utils.GestureDataGatheringKt;
import helium314.keyboard.latin.utils.InlineAutofillUtils;
import helium314.keyboard.latin.utils.InputMethodPickerKt;
import helium314.keyboard.latin.utils.JniUtils;
import helium314.keyboard.latin.utils.KtxKt;
import helium314.keyboard.latin.utils.LeakGuardHandlerWrapper;
import helium314.keyboard.latin.utils.Log;
import helium314.keyboard.latin.utils.RecapitalizeMode;
import helium314.keyboard.latin.utils.StatsUtils;
import helium314.keyboard.latin.utils.StatsUtilsManager;
import helium314.keyboard.latin.utils.SubtypeLocaleUtils;
import helium314.keyboard.latin.utils.SubtypeSettings;
import helium314.keyboard.latin.utils.SubtypeState;
import helium314.keyboard.latin.utils.ToolbarMode;
import helium314.keyboard.latin.voice.AiProvider;
import helium314.keyboard.latin.voice.OpenRouterClient;
import helium314.keyboard.latin.voice.SpeechEngine;
import helium314.keyboard.latin.voice.TextFixManager;
import helium314.keyboard.latin.voice.TranslateManager;
import helium314.keyboard.latin.voice.TranslateManagerKt;
import helium314.keyboard.latin.voice.VoiceDestinationGuard;
import helium314.keyboard.latin.voice.VoiceInputManager;
import helium314.keyboard.settings.SettingsActivity2;
import kotlin.Unit;

import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

/**
 * Input method implementation for Qwerty'ish keyboard.
 */
public class LatinIME extends InputMethodService implements
        SuggestionStripView.Listener, SuggestionStripViewAccessor,
        DictionaryFacilitator.DictionaryInitializationListener {
    static final String TAG = LatinIME.class.getSimpleName();
    private static final boolean TRACE = false;

    private static final int EXTENDED_TOUCHABLE_REGION_HEIGHT = 100;
    private static final int PERIOD_FOR_AUDIO_AND_HAPTIC_FEEDBACK_IN_KEY_REPEAT = 2;
    private static final int PENDING_IMS_CALLBACK_DURATION_MILLIS = 800;
    static final long DELAY_WAIT_FOR_DICTIONARY_LOAD_MILLIS = TimeUnit.SECONDS.toMillis(2);
    static final long DELAY_DEALLOCATE_MEMORY_MILLIS = TimeUnit.SECONDS.toMillis(10);

    /**
     * The name of the scheme used by the Package Manager to warn of a new package installation,
     * replacement or removal.
     */
    private static final String SCHEME_PACKAGE = "package";

    final Settings mSettings;
    public final KeyboardActionListener mKeyboardActionListener;
    private int mOriginalNavBarColor = 0;
    private int mOriginalNavBarFlags = 0;

    // UIHandler is needed when creating InputLogic
    public final UIHandler mHandler = new UIHandler(this);
    // volatile + synchronized swap below: gesture data gathering replaces this on the main
    // thread while suggestion workers read it from the IME pipeline on another thread. Field
    // stays non-final for the duration of the gesture data gathering phase (end of 2026).
    private volatile DictionaryFacilitator mDictionaryFacilitator =
            DictionaryFacilitatorProvider.getDictionaryFacilitator(false);
    private final DictionaryFacilitator mOriginalDictionaryFacilitator = mDictionaryFacilitator;
    final InputLogic mInputLogic = new InputLogic(this, this, mDictionaryFacilitator);

    // TODO: Move these {@link View}s to {@link KeyboardSwitcher}.
    private View mInputView;
    private InsetsOutlineProvider mInsetsUpdater;
    private SuggestionStripView mSuggestionStripView;
    private VoiceInputManager mVoiceInputManager;
    private TextFixManager mTextFixManager;
    private String mPendingTextFixOriginal;
    private String mPendingTextFixProposed;
    private TranslateManager mTranslateManager;
    /** Text captured when the Translate key was pressed, kept until the request settles. */
    private String mPendingTranslateSource;
    /** Target language of the pending request, kept so a failure can offer Retry. */
    private String mPendingTranslateLanguage;
    /** True when the pending source came from the clipboard, so the result is inserted, not replaced. */
    private boolean mPendingTranslateFromClipboard;
    /** The field that was focused when Translate was pressed. The result goes only into this field. */
    private String mTranslateTargetEditorId;
    private long mTranslateTargetSession;
    private InputConnection mTranslateTargetConnection;
    /** True while the language middle menu is on screen, so a recreated strip can restore it. */
    private boolean mTranslateMenuOpen;
    /**
     * Identity of the editor a voice recording was started against, or null when there is nothing
     * in flight. Compared against the current editor before a transcription is inserted so audio
     * dictated into one field can never land in another.
     */
    private String mVoiceTargetEditorId;
    /** Monotonically identifies non-restarting input sessions, including fields with no view id. */
    private long mInputSessionGeneration;
    private long mVoiceTargetSessionGeneration = -1L;
    private InputConnection mVoiceTargetInputConnection;
    /**
     * The selection as it was when recording started. Needed to tell "the selection the user
     * deliberately dictated over" from "a selection made while the upload was in flight" — the
     * commit-time refusal cannot distinguish those from a bare hasSelection() check, and refusing
     * both means select-then-dictate never works at all.
     */
    private int mVoiceTargetSelectionStart = Constants.NOT_A_CURSOR_POSITION;
    private int mVoiceTargetSelectionEnd = Constants.NOT_A_CURSOR_POSITION;
    private boolean mVoiceTargetSelectionChanged;
    /** True when the recording started in a no-learning field or in incognito mode. */
    private boolean mVoiceTargetIncognito;
    private final android.os.Handler mTextFixOverlayHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable mTextFixErrorOverlayHideRunnable;
    private Runnable mTranslateErrorOverlayHideRunnable;

    private RichInputMethodManager mRichImm;
    final KeyboardSwitcher mKeyboardSwitcher;
    private final SubtypeState mSubtypeState = new SubtypeState((InputMethodSubtype subtype) -> { switchToSubtype(subtype); return Unit.INSTANCE; });
    private final StatsUtilsManager mStatsUtilsManager;
    // Working variable for {@link #startShowingInputView()} and
    // {@link #onEvaluateInputViewShown()}.
    private boolean mIsExecutingStartShowingInputView;

    // Used for re-initialize keyboard layout after onConfigurationChange.
    @Nullable
    private Context mDisplayContext;

    // Object for reacting to adding/removing a dictionary pack.
    private final BroadcastReceiver mDictionaryPackInstallReceiver =
            new DictionaryPackInstallBroadcastReceiver(this);

    private final BroadcastReceiver mDictionaryDumpBroadcastReceiver =
            new DictionaryDumpBroadcastReceiver(this);

    final static class RestartAfterDeviceUnlockReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            final String action = intent.getAction();
            // Restart the keyboard if credential encrypted storage is unlocked. This reloads the
            // dictionary and other data from credential-encrypted storage (with the onCreate()
            // method).
            if (Intent.ACTION_USER_UNLOCKED.equals(action)) {
                final int myPid = Process.myPid();
                Log.i(TAG, "Killing my process: pid=" + myPid);
                Process.killProcess(myPid);
            } else {
                Log.e(TAG, "Unexpected intent " + intent);
            }
        }
    }
    final RestartAfterDeviceUnlockReceiver mRestartAfterDeviceUnlockReceiver = new RestartAfterDeviceUnlockReceiver();

    private AlertDialog mOptionsDialog;

    private final boolean mIsHardwareAcceleratedDrawingEnabled;

    private GestureConsumer mGestureConsumer = GestureConsumer.NULL_GESTURE_CONSUMER;

    private final ClipboardHistoryManager mClipboardHistoryManager = new ClipboardHistoryManager(this);

    public static final class UIHandler extends LeakGuardHandlerWrapper<LatinIME> {
        private static final int MSG_UPDATE_SHIFT_STATE = 0;
        private static final int MSG_PENDING_IMS_CALLBACK = 1;
        private static final int MSG_UPDATE_SUGGESTION_STRIP = 2;
        private static final int MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS = 3;
        private static final int MSG_RESUME_SUGGESTIONS = 4;
        private static final int MSG_REOPEN_DICTIONARIES = 5;
        private static final int MSG_UPDATE_TAIL_BATCH_INPUT_COMPLETED = 6;
        private static final int MSG_RESET_CACHES = 7;
        private static final int MSG_WAIT_FOR_DICTIONARY_LOAD = 8;
        private static final int MSG_DEALLOCATE_MEMORY = 9;
        private static final int MSG_SWITCH_LANGUAGE_AUTOMATICALLY = 10;
        // Update this when adding new messages
        private static final int MSG_LAST = MSG_SWITCH_LANGUAGE_AUTOMATICALLY;

        private static final int ARG1_NOT_GESTURE_INPUT = 0;
        private static final int ARG1_DISMISS_GESTURE_FLOATING_PREVIEW_TEXT = 1;
        private static final int ARG1_SHOW_GESTURE_FLOATING_PREVIEW_TEXT = 2;
        private static final int ARG2_UNUSED = 0;
        private static final int ARG1_TRUE = 1;

        private int mDelayInMillisecondsToUpdateSuggestions;
        private int mDelayInMillisecondsToUpdateShiftState;
        private int mSuggestionStripSequenceNumber;

        public UIHandler(@NonNull final LatinIME ownerInstance) {
            super(ownerInstance);
        }

        public void onCreate() {
            final LatinIME latinIme = getOwnerInstance();
            if (latinIme == null) {
                return;
            }
            final Resources res = latinIme.getResources();
            mDelayInMillisecondsToUpdateSuggestions = res.getInteger(
                    R.integer.config_delay_in_milliseconds_to_update_suggestions);
            mDelayInMillisecondsToUpdateShiftState = res.getInteger(
                    R.integer.config_delay_in_milliseconds_to_update_shift_state);
        }

        @Override
        public void handleMessage(@NonNull final Message msg) {
            final LatinIME latinIme = getOwnerInstance();
            if (latinIme == null) {
                return;
            }
            switch (msg.what) {
                case MSG_UPDATE_SUGGESTION_STRIP:
                    removeMessages(MSG_UPDATE_SUGGESTION_STRIP);
                    if (msg.arg2 != mSuggestionStripSequenceNumber) {
                        break;
                    }
                    latinIme.mInputLogic.performUpdateSuggestionStripAsync(
                            latinIme.mSettings.getCurrent(), msg.arg1 /* inputStyle */, msg.arg2);
                    break;
                case MSG_UPDATE_SHIFT_STATE:
                    latinIme.mKeyboardSwitcher.requestUpdatingShiftState(latinIme.getCurrentAutoCapsState(),
                            latinIme.getCurrentRecapitalizeState());
                    break;
                case MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS:
                    if (msg.arg1 == ARG1_NOT_GESTURE_INPUT) {
                        final SuggestedWords suggestedWords = (SuggestedWords) msg.obj;
                        if (msg.arg2 != ARG2_UNUSED && msg.arg2 != mSuggestionStripSequenceNumber) {
                            break;
                        }
                        if (!(suggestedWords.mInputStyle == SuggestedWords.INPUT_STYLE_BEGINNING_OF_SENTENCE_PREDICTION
                                && latinIme.tryShowClipboardSuggestion())) {
                            latinIme.setSuggestions(suggestedWords);
                        }
                        if (!suggestedWords.isEmpty()
                                && latinIme.mSettings.getCurrent().isSuggestionsEnabledPerUserSettings()
                                && latinIme.mInputLogic.isInlineEmojiSearchAction()) {
                            latinIme.showSuggestionStrip();
                        }
                    } else {
                        latinIme.showGesturePreviewAndSetSuggestions((SuggestedWords) msg.obj,
                                msg.arg1 == ARG1_DISMISS_GESTURE_FLOATING_PREVIEW_TEXT);
                    }
                    break;
                case MSG_RESUME_SUGGESTIONS:
                    latinIme.mInputLogic.restartSuggestionsOnWordTouchedByCursor(
                            latinIme.mSettings.getCurrent(),
                            latinIme.mKeyboardSwitcher.getCurrentKeyboardScript());
                    break;
                case MSG_REOPEN_DICTIONARIES:
                    // We need to re-evaluate the currently composing word in case the script has
                    // changed.
                    postWaitForDictionaryLoad();
                    latinIme.resetDictionaryFacilitatorIfNecessary();
                    break;
                case MSG_UPDATE_TAIL_BATCH_INPUT_COMPLETED:
                    final SuggestedWords suggestedWords = (SuggestedWords) msg.obj;
                    latinIme.mInputLogic.onUpdateTailBatchInputCompleted(
                            latinIme.mSettings.getCurrent(),
                            suggestedWords, latinIme.mKeyboardSwitcher);
                    latinIme.onTailBatchInputResultShown(suggestedWords);
                    break;
                case MSG_RESET_CACHES:
                    final SettingsValues settingsValues = latinIme.mSettings.getCurrent();
                    if (latinIme.mInputLogic.retryResetCachesAndReturnSuccess(
                            msg.arg1 == ARG1_TRUE /* tryResumeSuggestions */,
                            msg.arg2 /* remainingTries */, this /* handler */)) {
                        // If we were able to reset the caches, then we can reload the keyboard.
                        // Otherwise, we'll do it when we can.
                        latinIme.mKeyboardSwitcher.reloadMainKeyboard();
                    }
                    break;
                case MSG_WAIT_FOR_DICTIONARY_LOAD:
                    Log.i(TAG, "Timeout waiting for dictionary load");
                    break;
                case MSG_DEALLOCATE_MEMORY:
                    latinIme.deallocateMemory();
                    break;
                case MSG_SWITCH_LANGUAGE_AUTOMATICALLY:
                    latinIme.switchToSubtype((InputMethodSubtype) msg.obj);
                    break;
            }
        }

        public void postUpdateSuggestionStrip(final int inputStyle) {
            final int updateSequenceNumber = ++mSuggestionStripSequenceNumber;
            // Drop any older pending update before enqueuing this one. Without this, typing faster
            // than the debounce delay leaves several messages queued: the oldest one fires first,
            // removes the newer ones (see MSG_UPDATE_SUGGESTION_STRIP), then discards itself on the
            // sequence check — so the strip stops updating until some other event kicks it.
            removeMessages(MSG_UPDATE_SUGGESTION_STRIP);
            sendMessageDelayed(obtainMessage(MSG_UPDATE_SUGGESTION_STRIP, inputStyle,
                    updateSequenceNumber), mDelayInMillisecondsToUpdateSuggestions);
        }

        public void postReopenDictionaries() {
            sendMessage(obtainMessage(MSG_REOPEN_DICTIONARIES));
        }

        public void postResumeSuggestions(final boolean shouldDelay) {
            final LatinIME latinIme = getOwnerInstance();
            if (latinIme == null) {
                return;
            }
            if (!latinIme.mSettings.getCurrent().needsToLookupSuggestions()) {
                return;
            }
            removeMessages(MSG_RESUME_SUGGESTIONS);
            final int message = MSG_RESUME_SUGGESTIONS;
            if (shouldDelay) {
                sendMessageDelayed(obtainMessage(message),
                        mDelayInMillisecondsToUpdateSuggestions);
            } else {
                sendMessage(obtainMessage(message));
            }
        }

        public void postResetCaches(final boolean tryResumeSuggestions, final int remainingTries) {
            removeMessages(MSG_RESET_CACHES);
            sendMessage(obtainMessage(MSG_RESET_CACHES, tryResumeSuggestions ? 1 : 0,
                    remainingTries, null));
        }

        public void postWaitForDictionaryLoad() {
            sendMessageDelayed(obtainMessage(MSG_WAIT_FOR_DICTIONARY_LOAD),
                    DELAY_WAIT_FOR_DICTIONARY_LOAD_MILLIS);
        }

        public void cancelWaitForDictionaryLoad() {
            removeMessages(MSG_WAIT_FOR_DICTIONARY_LOAD);
        }

        public boolean hasPendingWaitForDictionaryLoad() {
            return hasMessages(MSG_WAIT_FOR_DICTIONARY_LOAD);
        }

        public void cancelUpdateSuggestionStrip() {
            ++mSuggestionStripSequenceNumber;
            removeMessages(MSG_UPDATE_SUGGESTION_STRIP);
        }

        public void cancelResumeSuggestions() {
            removeMessages(MSG_RESUME_SUGGESTIONS);
        }

        public boolean hasPendingUpdateSuggestions() {
            return hasMessages(MSG_UPDATE_SUGGESTION_STRIP);
        }

        /**
         * True while a suggestion result computed on the worker thread is queued for this thread
         * but has not been applied yet.
         *
         * The in-flight counter that {@code commitCurrentAutoCorrection} also consults is
         * decremented by the worker as soon as it posts, so it does not cover this interval — and
         * input events are dispatched ahead of queued messages, so a fast space really can land
         * inside it and commit the raw typed word instead of the correction.
         */
        public boolean hasPendingSetSuggestions() {
            return hasMessages(MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS);
        }

        public boolean hasPendingResumeSuggestions() {
            return hasMessages(MSG_RESUME_SUGGESTIONS);
        }

        public boolean hasPendingReopenDictionaries() {
            return hasMessages(MSG_REOPEN_DICTIONARIES);
        }

        public void postUpdateShiftState() {
            removeMessages(MSG_UPDATE_SHIFT_STATE);
            sendMessageDelayed(obtainMessage(MSG_UPDATE_SHIFT_STATE),
                    mDelayInMillisecondsToUpdateShiftState);
        }

        public void postDeallocateMemory() {
            sendMessageDelayed(obtainMessage(MSG_DEALLOCATE_MEMORY),
                    DELAY_DEALLOCATE_MEMORY_MILLIS);
        }

        public void cancelDeallocateMemory() {
            removeMessages(MSG_DEALLOCATE_MEMORY);
        }

        public boolean hasPendingDeallocateMemory() {
            return hasMessages(MSG_DEALLOCATE_MEMORY);
        }

        public void removeAllMessages() {
            ++mSuggestionStripSequenceNumber;
            for (int i = 0; i <= MSG_LAST; ++i) {
                removeMessages(i);
            }
        }

        public void showGesturePreviewAndSetSuggestions(final SuggestedWords suggestedWords,
                                                        final boolean dismissGestureFloatingPreviewText) {
            removeMessages(MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS);
            final int arg1 = dismissGestureFloatingPreviewText
                    ? ARG1_DISMISS_GESTURE_FLOATING_PREVIEW_TEXT
                    : ARG1_SHOW_GESTURE_FLOATING_PREVIEW_TEXT;
            obtainMessage(MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS, arg1,
                    ARG2_UNUSED, suggestedWords).sendToTarget();
        }

        public void setSuggestions(final SuggestedWords suggestedWords) {
            setSuggestions(suggestedWords, ARG2_UNUSED);
        }

        public void setSuggestions(final SuggestedWords suggestedWords,
                                   final int suggestionStripSequenceNumber) {
            removeMessages(MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS);
            obtainMessage(MSG_SHOW_GESTURE_PREVIEW_AND_SET_SUGGESTIONS,
                    ARG1_NOT_GESTURE_INPUT, suggestionStripSequenceNumber, suggestedWords).sendToTarget();
        }

        public void showTailBatchInputResult(final SuggestedWords suggestedWords) {
            obtainMessage(MSG_UPDATE_TAIL_BATCH_INPUT_COMPLETED, suggestedWords).sendToTarget();
        }

        public void postSwitchLanguage(final InputMethodSubtype subtype) {
            obtainMessage(MSG_SWITCH_LANGUAGE_AUTOMATICALLY, subtype).sendToTarget();
        }

        // Working variables for the following methods.
        private boolean mIsOrientationChanging;
        private boolean mPendingSuccessiveImsCallback;
        private boolean mHasPendingStartInput;
        private boolean mHasPendingFinishInputView;
        private boolean mHasPendingFinishInput;
        private EditorInfo mAppliedEditorInfo;

        public void startOrientationChanging() {
            removeMessages(MSG_PENDING_IMS_CALLBACK);
            resetPendingImsCallback();
            mIsOrientationChanging = true;
            final LatinIME latinIme = getOwnerInstance();
            if (latinIme == null) {
                return;
            }
            if (latinIme.isInputViewShown()) {
                latinIme.mKeyboardSwitcher.saveKeyboardState();
            }
        }

        private void resetPendingImsCallback() {
            mHasPendingFinishInputView = false;
            mHasPendingFinishInput = false;
            mHasPendingStartInput = false;
        }

        private void executePendingImsCallback(final LatinIME latinIme, final EditorInfo editorInfo,
                                               boolean restarting) {
            if (mHasPendingFinishInputView) {
                latinIme.onFinishInputViewInternal(mHasPendingFinishInput);
            }
            if (mHasPendingFinishInput) {
                latinIme.onFinishInputInternal();
            }
            if (mHasPendingStartInput) {
                latinIme.onStartInputInternal(editorInfo, restarting);
            }
            resetPendingImsCallback();
        }

        public void onStartInput(final EditorInfo editorInfo, final boolean restarting) {
            if (hasMessages(MSG_PENDING_IMS_CALLBACK)) {
                // Typically this is the second onStartInput after orientation changed.
                mHasPendingStartInput = true;
            } else {
                if (mIsOrientationChanging && restarting) {
                    // This is the first onStartInput after orientation changed.
                    mIsOrientationChanging = false;
                    mPendingSuccessiveImsCallback = true;
                }
                final LatinIME latinIme = getOwnerInstance();
                if (latinIme != null) {
                    executePendingImsCallback(latinIme, editorInfo, restarting);
                    latinIme.onStartInputInternal(editorInfo, restarting);
                }
            }
        }

        public void onStartInputView(final EditorInfo editorInfo, final boolean restarting) {
            if (hasMessages(MSG_PENDING_IMS_CALLBACK)
                    && KeyboardId.equivalentEditorInfoForKeyboard(editorInfo, mAppliedEditorInfo)) {
                // Typically this is the second onStartInputView after orientation changed.
                resetPendingImsCallback();
            } else {
                if (mPendingSuccessiveImsCallback) {
                    // This is the first onStartInputView after orientation changed.
                    mPendingSuccessiveImsCallback = false;
                    resetPendingImsCallback();
                    sendMessageDelayed(obtainMessage(MSG_PENDING_IMS_CALLBACK),
                            PENDING_IMS_CALLBACK_DURATION_MILLIS);
                }
                final LatinIME latinIme = getOwnerInstance();
                if (latinIme != null) {
                    executePendingImsCallback(latinIme, editorInfo, restarting);
                    latinIme.onStartInputViewInternal(editorInfo, restarting);
                    mAppliedEditorInfo = editorInfo;
                }
                cancelDeallocateMemory();
            }
        }

        public void onFinishInputView(final boolean finishingInput) {
            if (hasMessages(MSG_PENDING_IMS_CALLBACK)) {
                // Typically this is the first onFinishInputView after orientation changed.
                mHasPendingFinishInputView = true;
            } else {
                final LatinIME latinIme = getOwnerInstance();
                if (latinIme != null) {
                    latinIme.onFinishInputViewInternal(finishingInput);
                    mAppliedEditorInfo = null;
                }
                if (!hasPendingDeallocateMemory()) {
                    postDeallocateMemory();
                }
            }
        }

        public void onFinishInput() {
            if (hasMessages(MSG_PENDING_IMS_CALLBACK)) {
                // Typically this is the first onFinishInput after orientation changed.
                mHasPendingFinishInput = true;
            } else {
                final LatinIME latinIme = getOwnerInstance();
                if (latinIme != null) {
                    executePendingImsCallback(latinIme, null, false);
                    latinIme.onFinishInputInternal();
                }
            }
        }
    }

    // Loading the native library eagerly to avoid unexpected UnsatisfiedLinkError at the initial
    // JNI call as much as possible.
    static {
        JniUtils.loadNativeLibrary();
    }

    public LatinIME() {
        super();
        mSettings = Settings.getInstance();
        mKeyboardSwitcher = KeyboardSwitcher.getInstance();
        mStatsUtilsManager = StatsUtilsManager.getInstance();
        mKeyboardActionListener = new KeyboardActionListenerImpl(this, mInputLogic);
        mIsHardwareAcceleratedDrawingEnabled = this.enableHardwareAcceleration();
        Log.i(TAG, "Hardware accelerated drawing: " + mIsHardwareAcceleratedDrawingEnabled);
    }

    @Override
    public void onCreate() {
        mSettings.startListener();
        KeyboardIconsSet.Companion.getInstance().loadIcons(this);
        mRichImm = RichInputMethodManager.getInstance();
        AudioAndHapticFeedbackManager.init(this);
        AccessibilityUtils.init(this);
        mStatsUtilsManager.onCreate(this, mDictionaryFacilitator);
        mDisplayContext = KtxKt.getDisplayContext(this);
        KeyboardSwitcher.init(this);
        super.onCreate();

        loadSettings();
        mClipboardHistoryManager.onCreate();
        mHandler.onCreate();

        // Register to receive ringer mode change.
        final IntentFilter filter = new IntentFilter();
        filter.addAction(AudioManager.RINGER_MODE_CHANGED_ACTION);
        registerReceiver(mRingerModeChangeReceiver, filter);

        // Register to receive installation and removal of a dictionary pack.
        final IntentFilter packageFilter = new IntentFilter();
        packageFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        packageFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        packageFilter.addDataScheme(SCHEME_PACKAGE);
        registerReceiver(mDictionaryPackInstallReceiver, packageFilter);

        final IntentFilter newDictFilter = new IntentFilter();
        newDictFilter.addAction(DictionaryPackConstants.NEW_DICTIONARY_INTENT_ACTION);
        // Keep dictionary refresh broadcasts internal to the app to avoid exposing a public
        // dictionary-reset trigger to other packages.
        ContextCompat.registerReceiver(this, mDictionaryPackInstallReceiver, newDictFilter, ContextCompat.RECEIVER_NOT_EXPORTED);

        final IntentFilter dictDumpFilter = new IntentFilter();
        dictDumpFilter.addAction(DictionaryDumpBroadcastReceiver.DICTIONARY_DUMP_INTENT_ACTION);
        ContextCompat.registerReceiver(this, mDictionaryDumpBroadcastReceiver, dictDumpFilter, ContextCompat.RECEIVER_NOT_EXPORTED);

        final IntentFilter restartAfterUnlockFilter = new IntentFilter();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N)
            restartAfterUnlockFilter.addAction(Intent.ACTION_USER_UNLOCKED);
        registerReceiver(mRestartAfterDeviceUnlockReceiver, restartAfterUnlockFilter);

        StatsUtils.onCreate(mSettings.getCurrent(), mRichImm);

        mVoiceInputManager = new VoiceInputManager(this, new VoiceInputManager.Callbacks() {
            @Nullable
            @Override
            public Integer getBlockedErrorResId(@NonNull final SpeechEngine engine) {
                final SettingsValues settingsValues = mSettings.getCurrent();
                if (settingsValues == null) return R.string.voice_error_unsupported_field;
                final EditorInfo ei = getCurrentInputEditorInfo();
                final int imeOptions = ei != null ? ei.imeOptions : 0;
                return VoiceInputManager.getBlockedErrorResId(
                        engine,
                        settingsValues.mInputAttributes.mInputType,
                        settingsValues.mInputAttributes.mIsPasswordField,
                        settingsValues.mInputAttributes.mNoLearning,
                        settingsValues.mIncognitoModeEnabled,
                        imeOptions);
            }

            @Override
            public void onRecordingStarted() {
                // Cancel the other AI features only now, after all voice checks passed.
                clearPendingTextFixState();
                clearPendingTranslateState();
                mVoiceTargetEditorId = currentEditorIdentity();
                mVoiceTargetSessionGeneration = mInputSessionGeneration;
                mVoiceTargetInputConnection = getCurrentInputConnection();
                mVoiceTargetSelectionStart = mInputLogic.mConnection.getExpectedSelectionStart();
                mVoiceTargetSelectionEnd = mInputLogic.mConnection.getExpectedSelectionEnd();
                mVoiceTargetSelectionChanged = false;
                mVoiceTargetIncognito = isIncognitoField();
                if (isVoiceHapticEnabled()) AudioAndHapticFeedbackManager.getInstance().vibrate(25L);
                if (mSuggestionStripView != null) {
                    mSuggestionStripView.setVoiceTelemetryProvider(() ->
                        new kotlin.Pair<>(mVoiceInputManager.getCurrentAmplitude(),
                            mVoiceInputManager.getCurrentDurationMs()));
                    mSuggestionStripView.showRecordingOverlay();
                }
                // The strip can exist and be hidden (emoji keyboard). Then the overlay is not
                // visible, and the toast is the only sign that the microphone is on.
                if (!isSuggestionStripShown()) mKeyboardSwitcher.showToast(R.string.voice_recording, true);
            }

            @Override
            public void onTranscribing() {
                if (isVoiceHapticEnabled()) AudioAndHapticFeedbackManager.getInstance().vibrate(15L);
                if (mSuggestionStripView != null) mSuggestionStripView.showTranscribingOverlay();
                if (!isSuggestionStripShown()) mKeyboardSwitcher.showToast(R.string.voice_transcribing, true);
            }

            @Override
            public void onFinished() {
                if (mSuggestionStripView != null) {
                    mSuggestionStripView.setVoiceTelemetryProvider(null);
                    mSuggestionStripView.hideRecordingOverlay();
                }
            }

            @Override
            public void onTranscriptionResult(@NonNull final String text) {
                // Everything below re-validates the destination. The sensitive-field and
                // supported-field checks ran when recording started, but insertion targets whatever
                // InputConnection is current *now* — and focus can move to another field, including
                // a password box, while the upload is in flight. Committing blind there would leak
                // dictated text into a field the user never authorised, so drop it instead.
                final String target = mVoiceTargetEditorId;
                final long targetSession = mVoiceTargetSessionGeneration;
                final InputConnection targetConnection = mVoiceTargetInputConnection;
                final boolean selectionChanged = mVoiceTargetSelectionChanged;
                final int targetSelStart = mVoiceTargetSelectionStart;
                final int targetSelEnd = mVoiceTargetSelectionEnd;
                final boolean targetIncognito = mVoiceTargetIncognito;
                clearVoiceTarget();
                final String current = currentEditorIdentity();
                // The InputConnection identity check stays. In Compose apps every text field shares
                // one host View, so EditorInfo.fieldId is identical between them, restartInput()
                // does not bump the session generation, and onFinishInput never fires — without
                // this the dictation would commit into the wrong field.
                if (targetConnection == null || targetConnection != getCurrentInputConnection()
                        || !VoiceDestinationGuard.isUnchanged(
                        target, current, targetSession, mInputSessionGeneration, selectionChanged)) {
                    Log.i(TAG, "Discarding transcription: editor changed since recording started");
                    rescueTranscription(text, targetIncognito);
                    return;
                }
                // Refuse only the case that actually destroys work: committing over a selection
                // that is not the one the recording started against. Dictating over a selection to
                // replace it is a deliberate, supported action, so the positions have to be
                // compared — a plain hasSelection() check refuses that too, and would also wrongly
                // accept a selection the IME itself made mid-upload (Select All, shift+arrow), for
                // which the move is "expected" and never arms mVoiceTargetSelectionChanged.
                if (mInputLogic.mConnection.hasSelection()
                        && (mInputLogic.mConnection.getExpectedSelectionStart() != targetSelStart
                        || mInputLogic.mConnection.getExpectedSelectionEnd() != targetSelEnd)) {
                    Log.i(TAG, "Discarding transcription: a different selection exists now");
                    rescueTranscription(text, targetIncognito);
                    return;
                }
                final Integer blocked = getBlockedErrorResId(mVoiceInputManager.getCurrentEngine());
                if (blocked != null) {
                    Log.i(TAG, "Discarding transcription: editor no longer accepts voice input");
                    mKeyboardSwitcher.showToast(blocked, false);
                    return;
                }
                if (isVoiceHapticEnabled())
                    AudioAndHapticFeedbackManager.getInstance().vibrateVoiceSuccess();
                onTextInput(text);
            }

            @Override
            public void onError(@NonNull final String message) {
                clearVoiceTarget();
                if (isVoiceHapticEnabled())
                    AudioAndHapticFeedbackManager.getInstance().vibrateVoiceError();
                mKeyboardSwitcher.showToast(message, false);
            }

            @Override
            public void onMaxDurationReached() {
                if (isVoiceHapticEnabled()) AudioAndHapticFeedbackManager.getInstance().vibrate(50L);
                mKeyboardSwitcher.showToast(R.string.voice_max_duration_reached, false);
            }

            @Nullable
            @Override
            public Locale getLocaleHint() {
                try {
                    final Locale locale = mRichImm.getCurrentSubtypeLocale();
                    // "zz" is the No language layout, not a spoken language. Recognizers reject it.
                    return SubtypeLocaleUtils.NO_LANGUAGE.equals(locale.getLanguage()) ? null : locale;
                } catch (Exception e) {
                    return null;
                }
            }

            @Nullable
            @Override
            public VoiceInputManager.SpacingContext getSpacingContext() {
                try {
                    final int cp = mInputLogic.mConnection.getCodePointBeforeCursor();
                    final Integer before = cp <= 0 ? null : Integer.valueOf(cp);
                    // Fetch up to 2 chars so we can reconstruct a surrogate pair if present.
                    final CharSequence after = mInputLogic.mConnection.getTextAfterCursor(2, 0);
                    final Integer afterCp;
                    if (after != null && after.length() > 0) {
                        afterCp = Integer.valueOf(Character.codePointAt(after, 0));
                    } else {
                        afterCp = null;
                    }
                    return new VoiceInputManager.SpacingContext(before, afterCp);
                } catch (Exception e) {
                    return null;
                }
            }
        });

        mTextFixManager = new TextFixManager(this, new TextFixManager.Callbacks() {
            @Nullable
            @Override
            public Integer getBlockedErrorResId() {
                return currentFieldBlockedErrorResId();
            }

            @Nullable
            @Override
            public CharSequence getSelectedText() {
                try {
                    return mInputLogic.mConnection.getSelectedText(0);
                } catch (Exception e) {
                    return null;
                }
            }

            @Override
            public boolean selectAllText() {
                final RichInputConnection connection = mInputLogic.mConnection;
                // With a selection, "select all" is a toggle and would remove it.
                if (connection.hasSelection()) return false;
                final CharSequence before = connection.getTextBeforeCursor(1, 0);
                if ((before == null || before.length() == 0) && !connection.hasTextAfterCursor()) {
                    return false;
                }
                // The same path as the toolbar key, so that a word in composition is handled the same way.
                onCodeInput(KeyCode.CLIPBOARD_SELECT_ALL, Constants.NOT_A_COORDINATE, Constants.NOT_A_COORDINATE, false);
                return true;
            }

            @Override
            public void onWorking() {
                // Cancel the other AI features only now, after all Text Fix checks passed.
                cancelVoiceRecordingIfCapturing();
                clearPendingTranslateState();
                cancelPendingTextFixErrorOverlayHide();
                if (mSuggestionStripView != null) {
                    mSuggestionStripView.setOnReplaceTextFix(LatinIME.this::commitTextFixReplacement);
                    mSuggestionStripView.setOnDiscardTextFix(LatinIME.this::discardTextFix);
                    mSuggestionStripView.showTextFixWorking();
                }
            }

            @Override
            public void onFinished() {
                // Keep overlay visible until the user replaces or discards — only hide on error/cancel.
            }

            @Override
            public void onResult(@NonNull final String originalText, @NonNull final String proposedText) {
                cancelPendingTextFixErrorOverlayHide();
                mPendingTextFixOriginal = originalText;
                mPendingTextFixProposed = proposedText;
                if (mSuggestionStripView != null) mSuggestionStripView.showTextFixResult(proposedText);
            }

            @Override
            public void onError(@NonNull final String message) {
                cancelPendingTextFixErrorOverlayHide();
                // The overlay is the surface the user watches. A toast only when the strip is not
                // shown: both together made TalkBack say the error two times (R-24). Auto-hide a
                // few seconds later so it doesn't linger after they move on.
                if (!isSuggestionStripShown()) {
                    mKeyboardSwitcher.showToast(message, false);
                    // Remove the working overlay from the hidden strip. If it stays, it blocks the
                    // suggestions when the strip shows again.
                    clearPendingTextFixState();
                } else {
                    mSuggestionStripView.showTextFixError(message);
                    final SuggestionStripView strip = mSuggestionStripView;
                    final Runnable hideRunnable = new Runnable() {
                        @Override
                        public void run() {
                            if (mTextFixErrorOverlayHideRunnable != this) return;
                            mTextFixErrorOverlayHideRunnable = null;
                            if (mSuggestionStripView == strip) {
                                mSuggestionStripView.hideTextFixOverlay();
                            }
                        }
                    };
                    mTextFixErrorOverlayHideRunnable = hideRunnable;
                    mTextFixOverlayHandler.postDelayed(hideRunnable, TEXT_FIX_ERROR_OVERLAY_HIDE_MS);
                }
            }
        });

        // Translation writes into the same editor as Text Fix, so it is gated by the same field
        // check — only the wording of the refusal differs.
        mTranslateManager = new TranslateManager(this, () -> {
            final Integer blocked = currentFieldBlockedErrorResId();
            if (blocked == null) return null;
            if (blocked == R.string.text_fix_error_sensitive_field) {
                return R.string.translate_error_sensitive_field;
            }
            return R.string.translate_error_unsupported_field;
        });
    }

    /**
     * A string resource explaining why the focused editor must not receive AI-generated text
     * (password field, incognito, unsupported input type, …), or null when it may.
     */
    @Nullable
    private Integer currentFieldBlockedErrorResId() {
        final SettingsValues settingsValues = mSettings.getCurrent();
        if (settingsValues == null) {
            return R.string.text_fix_error_unsupported_field;
        }
        final EditorInfo ei = getCurrentInputEditorInfo();
        final int imeOptions = ei != null ? ei.imeOptions : 0;
        return TextFixManager.getBlockedErrorResId(
                settingsValues.mInputAttributes.mInputType,
                settingsValues.mInputAttributes.mIsPasswordField,
                settingsValues.mInputAttributes.mNoLearning,
                settingsValues.mIncognitoModeEnabled,
                imeOptions);
    }

    private static final long TEXT_FIX_ERROR_OVERLAY_HIDE_MS = 3500L;

    private void cancelPendingTextFixErrorOverlayHide() {
        if (mTextFixErrorOverlayHideRunnable == null) return;
        mTextFixOverlayHandler.removeCallbacks(mTextFixErrorOverlayHideRunnable);
        mTextFixErrorOverlayHideRunnable = null;
    }

    // region Translate

    /** The clipboard panel drives its own translations through this same manager. */
    @Nullable
    public TranslateManager getTranslateManager() {
        return mTranslateManager;
    }

    /**
     * Long-press Return → Translate. Opens the language middle menu, or closes it (cancelling an
     * in-flight request) when it is already up, so the key toggles like the voice key does.
     *
     * <p>The source is the selection when there is one, and the clipboard otherwise: with "ciao"
     * selected the field becomes "hello", and with an empty field and "albero" on the clipboard
     * the translation "tree" is written at the cursor.
     */
    private void onTranslateKeyPressed() {
        if (mTranslateManager == null) return;
        if (mTranslateMenuOpen || mTranslateManager.getState() == TranslateManager.State.WORKING) {
            clearPendingTranslateState();
            return;
        }
        // No paid AI request on a locked device (same rule as the toolbar and the clipboard).
        if (IsLockedCompatKt.isDeviceLocked(this)) return;
        // The language menu shows only in the strip. Check before the clipboard is read.
        if (!isSuggestionStripShown()) {
            mKeyboardSwitcher.showToast(R.string.ai_needs_suggestion_strip, false);
            return;
        }
        final String reason = mTranslateManager.unavailableReason();
        if (reason != null) {
            mKeyboardSwitcher.showToast(reason, false);
            return;
        }
        CharSequence source = null;
        final boolean fromClipboard = !mInputLogic.mConnection.hasSelection();
        if (fromClipboard) {
            source = mClipboardHistoryManager.retrieveClipboardContentForAi();
        } else {
            // With a selection, the selection is the only source: an unreadable selection must
            // not silently send the clipboard instead. A too long selection is refused before the
            // read, which is a binder call on this thread (R-16).
            final int selectionLength = Math.abs(mInputLogic.mConnection.getExpectedSelectionEnd()
                    - mInputLogic.mConnection.getExpectedSelectionStart());
            if (selectionLength > TranslateManagerKt.TRANSLATE_MAX_INPUT_LENGTH) {
                mKeyboardSwitcher.showToast(R.string.translate_error_too_long, false);
                return;
            }
            try {
                source = mInputLogic.mConnection.getSelectedText(0);
            } catch (Exception e) {
                source = null;
            }
        }
        if (source == null || source.toString().trim().isEmpty()) {
            mKeyboardSwitcher.showToast(R.string.translate_error_no_selection, false);
            return;
        }
        // Voice, Text Fix and Translate all take over the suggestion strip; make them mutually
        // exclusive instead of letting the newest one stomp the previous one's overlay.
        cancelVoiceRecordingIfCapturing();
        clearPendingTextFixState();
        clearPendingTranslateState();
        mPendingTranslateSource = source.toString();
        mPendingTranslateFromClipboard = fromClipboard;
        mTranslateTargetEditorId = currentEditorIdentity();
        mTranslateTargetSession = mInputSessionGeneration;
        mTranslateTargetConnection = getCurrentInputConnection();
        // Every precondition has passed, so a request is committed bar the language choice. Use
        // the seconds the user spends reading the chips to get the TCP+TLS handshake out of the
        // way — it is 10-30% of a text-only translation.
        OpenRouterClient.prewarm(AiProvider.fromPref(
                DeviceProtectedUtils.getSharedPreferences(this)
                        .getString(Settings.PREF_AI_PROVIDER, Defaults.PREF_AI_PROVIDER)));
        showTranslateLanguageMenu();
    }

    private void showTranslateLanguageMenu() {
        if (mSuggestionStripView == null || mTranslateManager == null) return;
        mTranslateMenuOpen = true;
        mSuggestionStripView.setOnPickTranslateLanguage(language -> {
            startTranslate(language);
            return Unit.INSTANCE;
        });
        mSuggestionStripView.setOnCancelTranslate(this::clearPendingTranslateState);
        mSuggestionStripView.showTranslateLanguages(mTranslateManager.languages(), mPendingTranslateFromClipboard);
    }

    private void startTranslate(@NonNull final String language) {
        if (mTranslateManager == null) return;
        if (mPendingTranslateSource == null) {
            clearPendingTranslateState();
            return;
        }
        mTranslateMenuOpen = false;
        mPendingTranslateLanguage = language;
        mTranslateManager.startTranslate(mPendingTranslateSource, language, new TranslateManager.Callbacks() {
            /** An error before onWorking (too long, no key, blocked field) does not pass on Retry (R-26). */
            private boolean mSent;

            @Override
            public void onWorking() {
                mSent = true;
                cancelPendingTranslateErrorOverlayHide();
                if (mSuggestionStripView != null) {
                    mSuggestionStripView.setOnCancelTranslate(LatinIME.this::clearPendingTranslateState);
                    mSuggestionStripView.showTranslateWorking();
                }
            }

            @Override
            public void onFinished() {
                // The overlay is dismissed by whichever of onResult / onError follows.
            }

            @Override
            public void onResult(@NonNull final String originalText, @NonNull final String translatedText) {
                commitTranslation(translatedText);
            }

            @Override
            public void onError(@NonNull final String message) {
                showTranslateError(message, mSent);
            }
        });
    }

    /**
     * Writes the translation into the field. A translation made from a selection replaces it, and
     * the selection is re-read first: the user may have tapped elsewhere while the request was in
     * flight, and overwriting whatever they selected in the meantime would silently destroy
     * unrelated text. A translation made from the clipboard is inserted at the cursor, like a
     * paste, and is refused if the user has selected something since. The target field is checked
     * again: if focus moved to a different field, the result goes to the clipboard.
     */
    private void commitTranslation(@NonNull final String translated) {
        final String original = mPendingTranslateSource;
        final boolean fromClipboard = mPendingTranslateFromClipboard;
        final String targetId = mTranslateTargetEditorId;
        final long targetSession = mTranslateTargetSession;
        final InputConnection targetConn = mTranslateTargetConnection;
        clearPendingTranslateState();
        // The field can have changed while the request was in flight. Do the field check again,
        // and drop the text in a blocked field (no clipboard rescue, like the voice path).
        final Integer blocked = currentFieldBlockedErrorResId();
        if (blocked != null) {
            mKeyboardSwitcher.showToast(blocked == R.string.text_fix_error_sensitive_field
                    ? R.string.translate_error_sensitive_field
                    : R.string.translate_error_unsupported_field, false);
            return;
        }
        // Compose apps share one InputConnection host, so also compare the connection itself.
        if (targetConn == null || targetConn != getCurrentInputConnection()
                || !VoiceDestinationGuard.isUnchanged(targetId, currentEditorIdentity(),
                        targetSession, mInputSessionGeneration, false)) {
            rescueTranslation(translated);
            return;
        }
        if (original == null) {
            rescueTranslation(translated);
            return;
        }
        if (fromClipboard) {
            if (mInputLogic.mConnection.hasSelection()) {
                rescueTranslation(translated);
                return;
            }
            onTextInput(translated);
            return;
        }
        final CharSequence selected;
        try {
            selected = mInputLogic.mConnection.getSelectedText(0);
        } catch (Exception e) {
            rescueTranslation(translated);
            return;
        }
        if (selected == null || !original.contentEquals(selected)) {
            rescueTranslation(translated);
            return;
        }
        mInputLogic.mConnection.commitText(keepEdgeWhitespace(original, translated), 1);
    }

    /** The AI reply is trimmed, so put back the edge whitespace of the replaced selection. */
    private static String keepEdgeWhitespace(@NonNull final String original, @NonNull final String result) {
        int start = 0;
        while (start < original.length() && isEdgeSpace(original.charAt(start))) start++;
        if (start == original.length()) return result;
        int end = original.length();
        while (isEdgeSpace(original.charAt(end - 1))) end--;
        return original.substring(0, start) + result + original.substring(end);
    }

    /** The same test as Kotlin trim(), which also removes no-break spaces. */
    private static boolean isEdgeSpace(final char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    /**
     * The dictation equivalent of {@link #rescueTranslation}: the user has already paid for this
     * transcription, so a destination that can no longer accept it should not mean the words are
     * simply deleted. The old message ("the text field changed, try again") also asserted
     * something the user cannot act on — re-recording produces the same refusal.
     *
     * Not used for the sensitive-field refusal, and not for a dictation that started in an
     * incognito field: such text must not be quietly parked on the clipboard.
     */
    private void rescueTranscription(@NonNull final String text, final boolean incognito) {
        if (incognito) {
            mKeyboardSwitcher.showToast(R.string.voice_discarded_field_changed, false);
            return;
        }
        mClipboardHistoryManager.copyToSystemClipboard(text);
        mKeyboardSwitcher.showToast(R.string.voice_copied_field_changed, false);
    }

    /**
     * Last resort for a translation the user has already paid for but that can no longer be
     * written where it was meant to go — they moved the caret, changed the selection, or the host
     * replaced the editor while the request was in flight. The clipboard keeps the work for one
     * paste. Deliberately not marked EXTRA_IS_SENSITIVE: that would also keep the text out of
     * clipboard history, which is the whole recovery mechanism.
     */
    private void rescueTranslation(@NonNull final String translated) {
        mClipboardHistoryManager.copyToSystemClipboard(translated);
        mKeyboardSwitcher.showToast(R.string.translate_copied_selection_changed, false);
    }

    /**
     * Reports a failed translation and, when the source text and target language are still known,
     * offers Retry. Most translate failures are transient — a rate limit, a provider hiccup — and
     * throwing the source away meant the only way to try again was to reselect the text and walk
     * the long-press-Return menu a second time.
     *
     * The pending state is deliberately kept alive for the 3.5 s the overlay is up, and cleared by
     * the hide runnable through {@link #clearPendingTranslateState()} rather than by hiding the
     * overlay directly: leaving {@code mTranslateMenuOpen} true would make the next Translate press
     * a dead key, which is exactly the 6.8.x bug class.
     */
    private void showTranslateError(@NonNull final String message, final boolean retryable) {
        cancelPendingTranslateErrorOverlayHide();
        mTranslateMenuOpen = false;
        final boolean canRetry = retryable && mPendingTranslateSource != null && mPendingTranslateLanguage != null;
        // The strip is unavailable in ToolbarMode.HIDDEN, during emoji search, and while the
        // clipboard panel owns the view, so a toast is the only channel there.
        if (!isSuggestionStripShown()) {
            mKeyboardSwitcher.showToast(message, false);
            clearPendingTranslateState();
            return;
        }
        mSuggestionStripView.setOnRetryTranslate(this::retryTranslate);
        mSuggestionStripView.showTranslateError(message, canRetry);
        final SuggestionStripView strip = mSuggestionStripView;
        final Runnable hideRunnable = new Runnable() {
            @Override
            public void run() {
                if (mTranslateErrorOverlayHideRunnable != this) return;
                mTranslateErrorOverlayHideRunnable = null;
                if (mSuggestionStripView == strip) {
                    clearPendingTranslateState();
                }
            }
        };
        mTranslateErrorOverlayHideRunnable = hideRunnable;
        mTextFixOverlayHandler.postDelayed(hideRunnable, TEXT_FIX_ERROR_OVERLAY_HIDE_MS);
    }

    private void retryTranslate() {
        cancelPendingTranslateErrorOverlayHide();
        final String language = mPendingTranslateLanguage;
        if (language == null || mPendingTranslateSource == null) {
            clearPendingTranslateState();
            return;
        }
        startTranslate(language);
    }

    private void cancelPendingTranslateErrorOverlayHide() {
        if (mTranslateErrorOverlayHideRunnable == null) return;
        mTextFixOverlayHandler.removeCallbacks(mTranslateErrorOverlayHideRunnable);
        mTranslateErrorOverlayHideRunnable = null;
    }

    private void clearPendingTranslateState() {
        cancelPendingTranslateErrorOverlayHide();
        mPendingTranslateSource = null;
        mPendingTranslateLanguage = null;
        mPendingTranslateFromClipboard = false;
        mTranslateTargetEditorId = null;
        mTranslateTargetConnection = null;
        mTranslateMenuOpen = false;
        if (mTranslateManager != null) mTranslateManager.cancel();
        if (mSuggestionStripView != null) mSuggestionStripView.hideTranslateOverlay();
    }

    // endregion

    /**
     * Applies the proposal behind the Replace button.
     *
     * The pending state is cleared only once the replacement actually lands. Clearing it up front
     * — as this used to — made a failed Replace unrecoverable: the toast told the user to reselect
     * and try again, but the proposal they had already paid for was gone, so Replace was a
     * one-shot button that silently armed itself into a dead state. Note the overlay is left up on
     * failure on purpose, so Replace stays available after the user restores the selection.
     */
    private void commitTextFixReplacement() {
        final String original = mPendingTextFixOriginal;
        final String proposed = mPendingTextFixProposed;
        if (proposed == null || original == null) {
            cancelPendingTextFixErrorOverlayHide();
            mPendingTextFixOriginal = null;
            mPendingTextFixProposed = null;
            if (mSuggestionStripView != null) mSuggestionStripView.hideTextFixOverlay();
            return;
        }
        final CharSequence selected;
        try {
            selected = mInputLogic.mConnection.getSelectedText(0);
        } catch (Exception e) {
            mKeyboardSwitcher.showToast(R.string.text_fix_error_selection_changed, false);
            return;
        }
        if (selected == null || !original.contentEquals(selected)) {
            mKeyboardSwitcher.showToast(R.string.text_fix_error_selection_changed, false);
            return;
        }
        cancelPendingTextFixErrorOverlayHide();
        mPendingTextFixOriginal = null;
        mPendingTextFixProposed = null;
        if (mSuggestionStripView != null) mSuggestionStripView.hideTextFixOverlay();
        // Selection is still live at this point — commitText replaces it.
        mInputLogic.mConnection.commitText(keepEdgeWhitespace(original, proposed), 1);
    }

    private void discardTextFix() {
        clearPendingTextFixState();
    }

    /**
     * A supplemental fingerprint of the focused editor. It is deliberately combined with an input
     * session generation and selection snapshot because field ids may be missing or reused.
     */
    @Nullable
    private String currentEditorIdentity() {
        final EditorInfo editorInfo = getCurrentInputEditorInfo();
        if (editorInfo == null) return null;
        return editorInfo.packageName + '/' + editorInfo.fieldId + '/' + editorInfo.inputType;
    }

    private void clearPendingTextFixState() {
        cancelPendingTextFixErrorOverlayHide();
        mPendingTextFixOriginal = null;
        mPendingTextFixProposed = null;
        if (mTextFixManager != null) mTextFixManager.cancel();
        if (mSuggestionStripView != null) mSuggestionStripView.hideTextFixOverlay();
    }

    private boolean isVoiceHapticEnabled() {
        try {
            return DeviceProtectedUtils.getSharedPreferences(this)
                .getBoolean(Settings.PREF_VOICE_HAPTIC_FEEDBACK, Defaults.PREF_VOICE_HAPTIC_FEEDBACK);
        } catch (Exception e) {
            return true;
        }
    }

    private void loadSettings() {
        final Locale locale = mRichImm.getCurrentSubtypeLocale();
        final EditorInfo editorInfo = getCurrentInputEditorInfo();
        final InputAttributes inputAttributes = new InputAttributes(
                editorInfo, isFullscreenMode(), getPackageName());
        mSettings.loadSettings(this, locale, inputAttributes);
        final SettingsValues currentSettingsValues = mSettings.getCurrent();
        AudioAndHapticFeedbackManager.getInstance().onSettingsChanged(currentSettingsValues);
        // This method is called on startup and language switch, before the new layout has
        // been displayed. Opening dictionaries never affects responsivity as dictionaries are
        // asynchronously loaded.
        if (!mHandler.hasPendingReopenDictionaries()) {
            resetDictionaryFacilitatorIfNecessary();
        }
        refreshPersonalizationDictionarySession(currentSettingsValues);
        mInputLogic.mSuggest.clearNextWordSuggestionsCache();
        mInputLogic.updateEmojiDictionary(locale);
        mStatsUtilsManager.onLoadSettings(this, currentSettingsValues);
    }

    private void refreshPersonalizationDictionarySession(
            final SettingsValues currentSettingsValues) {
        if (!currentSettingsValues.mUsePersonalizedDicts) {
            // Remove user history dictionaries.
            PersonalizationHelper.removeAllUserHistoryDictionaries(this);
            mDictionaryFacilitator.clearUserHistoryDictionary(this);
        }
    }

    // Note that this method is called from a non-UI thread.
    @Override
    public void onUpdateMainDictionaryAvailability(final boolean isMainDictionaryAvailable) {
        final MainKeyboardView mainKeyboardView = mKeyboardSwitcher.getMainKeyboardView();
        if (mainKeyboardView != null) {
            mainKeyboardView.setMainDictionaryAvailability(isMainDictionaryAvailable);
        }
        if (mHandler.hasPendingWaitForDictionaryLoad()) {
            mHandler.cancelWaitForDictionaryLoad();
            mHandler.postResumeSuggestions(false /* shouldDelay */);
        }
    }

    void resetDictionaryFacilitatorIfNecessary() {
        final Locale subtypeSwitcherLocale = mRichImm.getCurrentSubtypeLocale();
        final Locale subtypeLocale;
        if (subtypeSwitcherLocale == null) {
            // This happens in very rare corner cases - for example, immediately after a switch
            // to LatinIME has been requested, about a frame later another switch happens. In this
            // case, we are about to go down but we still don't know it, however the system tells
            // us there is no current subtype.
            Log.e(TAG, "System is reporting no current subtype.");
            subtypeLocale = ConfigurationCompatKt.locale(getResources().getConfiguration());
        } else {
            subtypeLocale = subtypeSwitcherLocale;
        }
        final ArrayList<Locale> locales = new ArrayList<>();
        locales.add(subtypeLocale);
        locales.addAll(mSettings.getCurrent().mSecondaryLocales);
        if (mDictionaryFacilitator.usesSameSettings(
                locales,
                mSettings.getCurrent().mUseContactsDictionary,
                mSettings.getCurrent().mUseAppsDictionary,
                mSettings.getCurrent().mUsePersonalizedDicts
        )) {
            return;
        }
        resetDictionaryFacilitator(subtypeLocale);
    }

    /**
     * Reset the facilitator by loading dictionaries for the given locale and
     * the current settings values.
     *
     * @param locale the locale
     */
    // TODO: make sure the current settings always have the right locales, and read from them.
    private void resetDictionaryFacilitator(@NonNull final Locale locale) {
        final SettingsValues settingsValues = mSettings.getCurrent();
        try {
            mDictionaryFacilitator.resetDictionaries(this, locale,
                settingsValues.mUseContactsDictionary, settingsValues.mUseAppsDictionary,
                settingsValues.mUsePersonalizedDicts, false, "", this);
        } catch (Throwable e) {
            // this should not happen, but in case it does we at least want to show a keyboard
            Log.e(TAG, "Could not reset dictionary facilitator, please fix ASAP", e);
        }
        mInputLogic.mSuggest.setAutoCorrectionThreshold(settingsValues.mAutoCorrectionThreshold);
    }

    /**
     * Reset suggest by loading the main dictionary of the current locale.
     */
    /* package private */ void resetSuggestMainDict() {
        final SettingsValues settingsValues = mSettings.getCurrent();
        mDictionaryFacilitator.resetDictionaries(this, mDictionaryFacilitator.getMainLocale(),
                settingsValues.mUseContactsDictionary, settingsValues.mUseAppsDictionary,
                settingsValues.mUsePersonalizedDicts, true, "", this);
        mKeyboardSwitcher.setThemeNeedsReload(); // necessary for emoji search
        EmojiPalettesView.closeDictionaryFacilitator();
        EmojiSearchActivity.Companion.closeDictionaryFacilitator();
    }

    // used for debug
    public String getLocaleAndConfidenceInfo() {
        return mDictionaryFacilitator.localesAndConfidences();
    }

    @Override
    public void onDestroy() {
        if (mVoiceInputManager != null) mVoiceInputManager.release();
        if (mTextFixManager != null) mTextFixManager.release();
        if (mTranslateManager != null) mTranslateManager.release();
        mClipboardHistoryManager.onDestroy();
        mDictionaryFacilitator.closeDictionaries();
        mInputLogic.onDestroy();
        mSettings.onDestroy();
        unregisterReceiver(mRingerModeChangeReceiver);
        unregisterReceiver(mDictionaryPackInstallReceiver);
        unregisterReceiver(mDictionaryDumpBroadcastReceiver);
        unregisterReceiver(mRestartAfterDeviceUnlockReceiver);
        mStatsUtilsManager.onDestroy(this /* context */);
        super.onDestroy();
        mHandler.removeCallbacksAndMessages(null);
        mTextFixOverlayHandler.removeCallbacksAndMessages(null);
        deallocateMemory();
    }

    private boolean isImeSuppressedByHardwareKeyboard() {
        final KeyboardSwitcher switcher = KeyboardSwitcher.getInstance();
        return !onEvaluateInputViewShown() && switcher.isImeSuppressedByHardwareKeyboard(
                mSettings.getCurrent(), switcher.getKeyboardSwitchState());
    }

    @Override
    public void onConfigurationChanged(final Configuration conf) {
        SettingsValues settingsValues = mSettings.getCurrent();
        Log.i(TAG, "onConfigurationChanged");
        SubtypeSettings.INSTANCE.reloadSystemLocales(this);
        if (settingsValues.mDisplayOrientation != conf.orientation) {
            mHandler.startOrientationChanging();
            mInputLogic.onOrientationChange(mSettings.getCurrent());
        }
        if (settingsValues.mHasHardwareKeyboard != Settings.readHasHardwareKeyboard(conf)) {
            // If the state of having a hardware keyboard changed, then we want to reload the
            // settings to adjust for that.
            // TODO: we should probably do this unconditionally here, rather than only when we
            // have a change in hardware keyboard configuration.
            loadSettings();
            if (isImeSuppressedByHardwareKeyboard()) {
                // We call cleanupInternalStateForFinishInput() because it's the right thing to do;
                // however, it seems at the moment the framework is passing us a seemingly valid
                // but actually non-functional InputConnection object. So if this bug ever gets
                // fixed we'll be able to remove the composition, but until it is this code is
                // actually not doing much.
                cleanupInternalStateForFinishInput();
            }
        }
        // KeyboardSwitcher will check by itself if theme update is necessary
        mKeyboardSwitcher.updateKeyboardTheme(KtxKt.getDisplayContext(this));
        super.onConfigurationChanged(conf);
    }

    @Override
    public void onInitializeInterface() {
        mDisplayContext = KtxKt.getDisplayContext(this);
        Log.d(TAG, "onInitializeInterface");
        mKeyboardSwitcher.updateKeyboardTheme(mDisplayContext);
    }

    @Override
    public View onCreateInputView() {
        StatsUtils.onCreateInputView();
        return mKeyboardSwitcher.onCreateInputView(KtxKt.getDisplayContext(this), mIsHardwareAcceleratedDrawingEnabled);
    }

    @Override
    public void setInputView(final View view) {
        super.setInputView(view);
        mInputView = view;
        mInsetsUpdater = ViewOutlineProviderUtilsKt.setInsetsOutlineProvider(view);
        KtxKt.updateSoftInputWindowLayoutParameters(this, mInputView);
        updateSuggestionStripView(view);
    }

    public void updateSuggestionStripView(View view) {
        mSuggestionStripView = mSettings.getCurrent().mToolbarMode == ToolbarMode.HIDDEN || isEmojiSearch()?
                        null : view.findViewById(R.id.suggestion_strip_view);
        if (hasSuggestionStripView()) {
            mSuggestionStripView.setRtl(mRichImm.getCurrentSubtype().isRtlSubtype());
            mSuggestionStripView.setListener(this, view);
            mSuggestionStripView.setOnStopRecording(() -> {
                if (mVoiceInputManager != null) mVoiceInputManager.stopRecording();
            });
            mSuggestionStripView.setOnCancelRecording(() -> {
                if (mVoiceInputManager != null) mVoiceInputManager.cancelRecording();
            });
            reconcileOverlaysWithManagers();
        }
    }

    /**
     * A recreated input view (theme reload, configuration change) starts with a fresh strip that
     * has none of the overlays or callbacks the managers' earlier callbacks registered. If voice
     * input is live or a Text Fix proposal is pending, re-apply the matching overlay here so the
     * user keeps an indicator and a Cancel button instead of a silently running recording.
     */
    private void reconcileOverlaysWithManagers() {
        if (mSuggestionStripView == null) return;
        if (mVoiceInputManager != null) {
            final VoiceInputManager.State voiceState = mVoiceInputManager.getState();
            if (voiceState != VoiceInputManager.State.IDLE) {
                mSuggestionStripView.setVoiceTelemetryProvider(() -> new kotlin.Pair<>(
                        mVoiceInputManager.getCurrentAmplitude(),
                        mVoiceInputManager.getCurrentDurationMs()));
                if (voiceState == VoiceInputManager.State.TRANSCRIBING) {
                    mSuggestionStripView.showTranscribingOverlay();
                } else {
                    mSuggestionStripView.showRecordingOverlay();
                }
            }
        }
        if (mTextFixManager != null) {
            if (mPendingTextFixProposed != null) {
                mSuggestionStripView.setOnReplaceTextFix(this::commitTextFixReplacement);
                mSuggestionStripView.setOnDiscardTextFix(this::discardTextFix);
                mSuggestionStripView.showTextFixResult(mPendingTextFixProposed);
            } else if (mTextFixManager.getState() == TextFixManager.State.WORKING) {
                mSuggestionStripView.setOnReplaceTextFix(this::commitTextFixReplacement);
                mSuggestionStripView.setOnDiscardTextFix(this::discardTextFix);
                mSuggestionStripView.showTextFixWorking();
            }
        }
        if (mTranslateManager != null) {
            if (mTranslateManager.getState() == TranslateManager.State.WORKING) {
                mSuggestionStripView.setOnCancelTranslate(this::clearPendingTranslateState);
                mSuggestionStripView.showTranslateWorking();
            } else if (mTranslateMenuOpen) {
                showTranslateLanguageMenu();
            }
        }
    }

    @Override
    public void setCandidatesView(final View view) {
        // To ensure that CandidatesView will never be set.
    }

    @Override
    public void onStartInput(final EditorInfo editorInfo, final boolean restarting) {
        mHandler.onStartInput(editorInfo, restarting);
    }

    @Override
    public void onStartInputView(final EditorInfo editorInfo, final boolean restarting) {
        mHandler.onStartInputView(editorInfo, restarting);
        mStatsUtilsManager.onStartInputView();
    }

    @Override
    public void onFinishInputView(final boolean finishingInput) {
        StatsUtils.onFinishInputView();
        mHandler.onFinishInputView(finishingInput);
        mStatsUtilsManager.onFinishInputView();
        mGestureConsumer = GestureConsumer.NULL_GESTURE_CONSUMER;
    }

    @Override
    public void onFinishInput() {
        mHandler.onFinishInput();
    }

    @Override
    public void onCurrentInputMethodSubtypeChanged(final InputMethodSubtype subtype) {
        // Note that the calling sequence of onCreate() and onCurrentInputMethodSubtypeChanged()
        // is not guaranteed. It may even be called at the same time on a different thread.
        if (subtype.hashCode() == 0x7000000f) {
            // For some reason sometimes the system wants to set the dummy subtype, which messes with the currently enabled subtype.
            // Now that the dummy subtype has a fixed id, we can easily avoid enabling it.
            return;
        }
        InputMethodSubtype oldSubtype = mRichImm.getCurrentSubtype().getRawSubtype();
        if (subtype.equals(oldSubtype)) {
            // onStartInput may be called more than once, resulting in duplicate subtype switches
            return;
        }

        mSubtypeState.onSubtypeChanged(oldSubtype, subtype);
        StatsUtils.onSubtypeChanged(oldSubtype, subtype);
        mRichImm.onSubtypeChanged(subtype);
        mInputLogic.onSubtypeChanged(SubtypeLocaleUtils.getCombiningRulesExtraValue(subtype),
                mSettings.getCurrent());
        loadKeyboard();
        if (hasSuggestionStripView()) {
            mSuggestionStripView.setRtl(mRichImm.getCurrentSubtype().isRtlSubtype());
        }
        final EditorInfo currentEditorInfo = getCurrentInputEditorInfo();
        if (currentEditorInfo != null && currentEditorInfo.packageName != null) {
            mSettings.saveSubtypeForApp(mRichImm.getCurrentSubtype(), currentEditorInfo.packageName);
        }
    }

    /** alias to onCurrentInputMethodSubtypeChanged with a better name, as it's also used for internal switching */
    public void switchToSubtype(final InputMethodSubtype subtype) {
        onCurrentInputMethodSubtypeChanged(subtype);
    }

    private void onStartInputInternal(final EditorInfo editorInfo, final boolean restarting) {
        super.onStartInput(editorInfo, restarting);

        // EditorInfo.fieldId is frequently missing or reused. A non-restarting onStartInput is the
        // authoritative boundary between input sessions, so include it in asynchronous voice
        // destination validation even when the package, field id, and input type are identical.
        if (!restarting) {
            mInputSessionGeneration++;
        }

        final RichInputMethodSubtype subtypeForApp = editorInfo == null
            ? null :
            mSettings.getSubtypeForApp(editorInfo.packageName);
        final List<Locale> hintLocales = EditorInfoCompatUtils.getHintLocales(editorInfo);
        final InputMethodSubtype subtypeForLocales = mSubtypeState.getSubtypeForLocales(mRichImm, hintLocales, subtypeForApp);
        if (subtypeForLocales != null) {
            // found a better subtype using hint locales and saved-per-app subtype, that we should switch to.
            mHandler.postSwitchLanguage(subtypeForLocales);
        }
    }

    void onStartInputViewInternal(final EditorInfo editorInfo, final boolean restarting) {
        super.onStartInputView(editorInfo, restarting);

        if (BuildConfig.ENABLE_GESTURE_DATA_GATHERING
                && GestureDataGatheringKt.isInActiveGatheringMode(editorInfo)) {
            mDictionaryFacilitator = GestureDataGatheringKt.getGestureDataActiveFacilitator();
        } else {
            mDictionaryFacilitator = mOriginalDictionaryFacilitator;
        }
        if (BuildConfig.ENABLE_GESTURE_DATA_GATHERING) {
            GestureDataGatheringKt.showEndNotificationIfNecessary(this);
        }
        mInputLogic.setFacilitator(mDictionaryFacilitator);

        mDictionaryFacilitator.onStartInput();
        // Switch to the null consumer to handle cases leading to early exit below, for which we
        // also wouldn't be consuming gesture data.
        mGestureConsumer = GestureConsumer.NULL_GESTURE_CONSUMER;
        mRichImm.refreshSubtypeCaches();
        final KeyboardSwitcher switcher = mKeyboardSwitcher;
        switcher.updateKeyboardTheme(mDisplayContext);
        final MainKeyboardView mainKeyboardView = switcher.getMainKeyboardView();
        // If we are starting input in a different text field from before, we'll have to reload
        // settings, so currentSettingsValues can't be final.
        SettingsValues currentSettingsValues = mSettings.getCurrent();

        if (editorInfo == null) {
            Log.e(TAG, "Null EditorInfo in onStartInputView()");
            if (DebugFlags.DEBUG_ENABLED) {
                throw new NullPointerException("Null EditorInfo in onStartInputView()");
            }
            return;
        }
        Log.i(TAG, (restarting ? "Res" : "S") +"tarting input. Cursor position = " + editorInfo.initialSelStart + "," + editorInfo.initialSelEnd);
        if (DebugFlags.DEBUG_ENABLED) {
            EditorInfoCompatUtils.INSTANCE.debugLog(editorInfo, TAG);
        }

        // In landscape mode, this method gets called without the input view being created.
        if (mainKeyboardView == null) {
            return;
        }

        // Update to a gesture consumer with the current editor and IME state.
        mGestureConsumer = GestureConsumer.newInstance(editorInfo,
                mInputLogic.getPrivateCommandPerformer(),
                mRichImm.getCurrentSubtypeLocale(),
                switcher.getKeyboard());

        // Forward this event to the accessibility utilities, if enabled.
        final AccessibilityUtils accessUtils = AccessibilityUtils.Companion.getInstance();
        if (accessUtils.isTouchExplorationEnabled()) {
            accessUtils.onStartInputViewInternal(mainKeyboardView, editorInfo, restarting);
        }

        final boolean inputTypeChanged = !currentSettingsValues.isSameInputType(editorInfo);
        final boolean isDifferentTextField = !restarting || inputTypeChanged;

        // Only drop a pending Text Fix when the editor actually changed. This used to run
        // unconditionally at the top of the method, which meant a rotation — or any same-field
        // restart the host triggers — cancelled an in-flight request and threw away a proposal the
        // user was still looking at. Keeping it is safe because commitTextFixReplacement re-checks
        // that the selection still matches before replacing anything.
        if (isDifferentTextField) {
            final boolean aiRequestWasRunning = isAiRequestRunning();
            clearPendingTextFixState();
            // restartInput() to a new field does not call onFinishInput, so drop Translate and
            // stop the microphone here too (R-18).
            clearPendingTranslateState();
            cancelVoiceRecordingIfCapturing();
            noticeAiRequestCancelled(aiRequestWasRunning);
        }

        StatsUtils.onStartInputView(editorInfo.inputType,
                Settings.getValues().mDisplayOrientation,
                !isDifferentTextField);

        // The EditorInfo might have a flag that affects fullscreen mode.
        // Note: This call should be done by InputMethodService?
        updateFullscreenMode();

        // we need to reload the setting before using them, e.g. in startInput or in postResumeSuggestions
        if (isDifferentTextField || !currentSettingsValues.hasSameOrientation(getResources().getConfiguration())) {
            loadSettings();
            currentSettingsValues = mSettings.getCurrent();
            if (hasSuggestionStripView())
                mSuggestionStripView.updateVoiceKey();
        }
        // ALERT: settings have not been reloaded and there is a chance they may be stale.
        // In the practice, if it is, we should have gotten onConfigurationChanged so it should
        // be fine, but this is horribly confusing and must be fixed AS SOON AS POSSIBLE.

        // In some cases the input connection has not been reset yet and we can't access it. In
        // this case we will need to call loadKeyboard() later, when it's accessible, so that we
        // can go into the correct mode, so we need to do some housekeeping here.
        final boolean needToCallLoadKeyboardLater;
        final Suggest suggest = mInputLogic.mSuggest;
        if (!isImeSuppressedByHardwareKeyboard()) {
            // The app calling setText() has the effect of clearing the composing
            // span, so we should reset our state unconditionally, even if restarting is true.
            // We also tell the input logic about the combining rules for the current subtype, so
            // it can adjust its combiners if needed.
            mInputLogic.startInput(mRichImm.getCombiningRulesExtraValueOfCurrentSubtype(), currentSettingsValues);

            resetDictionaryFacilitatorIfNecessary();

            // TODO[IL]: Can the following be moved to InputLogic#startInput?
            if (!mInputLogic.mConnection.resetCachesUponCursorMoveAndReturnSuccess(
                    editorInfo.initialSelStart, editorInfo.initialSelEnd,
                    false /* shouldFinishComposition */)) {
                // Sometimes, while rotating, for some reason the framework tells the app we are not
                // connected to it and that means we can't refresh the cache. In this case, schedule
                // a refresh later.
                // We try resetting the caches up to 5 times before giving up.
                mHandler.postResetCaches(isDifferentTextField, 5 /* remainingTries */);
                // mLastSelection{Start,End} are reset later in this method, no need to do it here
                needToCallLoadKeyboardLater = true;
            } else {
                // When rotating, and when input is starting again in a field from where the focus
                // didn't move (the keyboard having been closed with the back key),
                // initialSelStart and initialSelEnd sometimes are lying. Make a best effort to
                // work around this bug.
                mInputLogic.mConnection.tryFixIncorrectCursorPosition();
                if (mInputLogic.mConnection.isCursorTouchingWord(currentSettingsValues.mSpacingAndPunctuations, true)) {
                    mHandler.postResumeSuggestions(true /* shouldDelay */);
                }
                needToCallLoadKeyboardLater = false;
            }
        } else {
            // If we have a hardware keyboard we don't need to call loadKeyboard later anyway.
            needToCallLoadKeyboardLater = false;
        }

        if (isDifferentTextField) {
            mainKeyboardView.closing();
            suggest.setAutoCorrectionThreshold(currentSettingsValues.mAutoCorrectionThreshold);
            switcher.reloadMainKeyboard();
            if (needToCallLoadKeyboardLater) {
                // If we need to call loadKeyboard again later, we need to save its state now. The
                // later call will be done in #retryResetCaches.
                switcher.saveKeyboardState();
            }
        } else if (restarting) {
            // TODO: Come up with a more comprehensive way to reset the keyboard layout when
            // a keyboard layout set doesn't get reloaded in this method.
            switcher.resetKeyboardStateToAlphabet(getCurrentAutoCapsState(), getCurrentRecapitalizeState());
            // In apps like Talk, we come here when the text is sent and the field gets emptied and
            // we need to re-evaluate the shift state, but not the whole layout which would be
            // disruptive.
            // Space state must be updated before calling updateShiftState
            switcher.requestUpdatingShiftState(getCurrentAutoCapsState(), getCurrentRecapitalizeState());
        }
        // Set neutral suggestions and show the toolbar if the "Auto show toolbar" setting is enabled.
        if (!mHandler.hasPendingResumeSuggestions()) {
            mHandler.cancelUpdateSuggestionStrip();
            setNeutralSuggestionStrip();
            if (hasSuggestionStripView() && currentSettingsValues.mAutoShowToolbar && !tryShowClipboardSuggestion()) {
                mSuggestionStripView.setToolbarVisibility(true);
            }
        }

        mainKeyboardView.setMainDictionaryAvailability(mDictionaryFacilitator.hasAtLeastOneInitializedMainDictionary());
        mainKeyboardView.setKeyPreviewPopupEnabled(currentSettingsValues.mKeyPreviewPopupOn);
        mainKeyboardView.setSlidingKeyInputPreviewEnabled(currentSettingsValues.mSlidingKeyInputPreviewEnabled);
        mainKeyboardView.setKeyPressRippleEnabled(currentSettingsValues.mKeyPressRippleEnabled);
        mainKeyboardView.setGestureHandlingEnabledByUser(
                currentSettingsValues.mGestureInputEnabled,
                currentSettingsValues.mGestureTrailEnabled,
                currentSettingsValues.mGestureFloatingPreviewTextEnabled);

        if (TRACE) Debug.startMethodTracing("/data/trace/latinime");
    }

    @Override
    public void onWindowShown() {
        super.onWindowShown();
        // The only point at which the keyguard can have changed while the strip was alive, so it
        // is where the cached lock state is refreshed instead of re-querying system_server on
        // every suggestion update.
        if (mSuggestionStripView != null) mSuggestionStripView.refreshLockedState();
        if (isInputViewShown()) {
            setNavigationBarColor();
            workaroundForHuaweiStatusBarIssue();
        }
    }

    @Override
    public void onWindowHidden() {
        super.onWindowHidden();
        Log.i(TAG, "onWindowHidden");
        final boolean aiRequestWasRunning = isAiRequestRunning();
        cancelVoiceRecordingIfCapturing();
        clearPendingTextFixState();
        clearPendingTranslateState();
        noticeAiRequestCancelled(aiRequestWasRunning);
        final MainKeyboardView mainKeyboardView = mKeyboardSwitcher.getMainKeyboardView();
        if (mainKeyboardView != null) {
            mainKeyboardView.closing();
        }
        clearNavigationBarColor();
        cancelResumeAfterOverlayRemoval();
    }

    void onFinishInputInternal() {
        super.onFinishInput();
        Log.i(TAG, "onFinishInput");

        // Defence in depth alongside onFinishInputViewInternal: input can finish without the view
        // finishing (older Android versions, and the pending-IMS-callback coalescing window can
        // swallow onFinishInputView entirely). Leaving a recording running past the end of input
        // risks uploading audio for an editor that no longer exists.
        final boolean aiRequestWasRunning = isAiRequestRunning();
        cancelVoiceRecordingIfCapturing();
        clearPendingTextFixState();
        clearPendingTranslateState();
        cancelResumeAfterOverlayRemoval();
        noticeAiRequestCancelled(aiRequestWasRunning);
        mDictionaryFacilitator.onFinishInput();
        final MainKeyboardView mainKeyboardView = mKeyboardSwitcher.getMainKeyboardView();
        if (mainKeyboardView != null) {
            mainKeyboardView.closing();
        }
    }

    void onFinishInputViewInternal(final boolean finishingInput) {
        super.onFinishInputView(finishingInput);
        Log.i(TAG, "onFinishInputView");
        final boolean aiRequestWasRunning = isAiRequestRunning();
        cancelVoiceRecordingIfCapturing();
        cleanupInternalStateForFinishInput();
        noticeAiRequestCancelled(aiRequestWasRunning);
    }

    /**
     * True while a dictation is stopped and waits for its text, or a Text Fix or Translate request
     * runs. A live microphone capture is not included: the user expects a hide to stop it.
     */
    private boolean isAiRequestRunning() {
        return (mVoiceInputManager != null
                        && mVoiceInputManager.getState() != VoiceInputManager.State.IDLE
                        && !mVoiceInputManager.isCapturing())
                || (mTextFixManager != null && mTextFixManager.getState() == TextFixManager.State.WORKING)
                || (mTranslateManager != null && mTranslateManager.getState() == TranslateManager.State.WORKING);
    }

    /**
     * A hide or a finished input cancels a running AI request, and the provider can bill it. One
     * toast tells the user, so that the result is not lost without a message (UX-009). A Back
     * press calls more than one hide path; only the path that cancels the request shows the toast.
     */
    private void noticeAiRequestCancelled(final boolean wasRunning) {
        if (wasRunning && !isAiRequestRunning()) {
            mKeyboardSwitcher.showToast(R.string.ai_request_cancelled, true);
        }
    }

    private void cleanupInternalStateForFinishInput() {
        // Remove pending messages related to update suggestions
        mHandler.cancelUpdateSuggestionStrip();
        clearPendingTextFixState();
        // Should do the following in onFinishInputInternal but until JB MR2 it's not called :(
        mInputLogic.finishInput();
        mKeyboardActionListener.resetMetaState();
        cancelResumeAfterOverlayRemoval();
    }

    /**
     * The removal of an AI overlay posts a resume of suggestions. After a hide it would run on a
     * hidden keyboard and could set a composing region in the editor. The next start of the input
     * view posts its own resume.
     */
    private void cancelResumeAfterOverlayRemoval() {
        mHandler.cancelResumeSuggestions();
    }

    protected void deallocateMemory() {
        mKeyboardSwitcher.deallocateMemory();
    }

    @Override
    public void onUpdateSelection(final int oldSelStart, final int oldSelEnd,
                                  final int newSelStart, final int newSelEnd,
                                  final int composingSpanStart, final int composingSpanEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                composingSpanStart, composingSpanEnd);
        if (DebugFlags.DEBUG_ENABLED) {
            Log.i(TAG, "onUpdateSelection: oss=" + oldSelStart + ", ose=" + oldSelEnd
                    + ", nss=" + newSelStart + ", nse=" + newSelEnd
                    + ", cs=" + composingSpanStart + ", ce=" + composingSpanEnd);
        }

        // Guard the dictation destination against caret moves the IME did not cause — the user
        // tapping elsewhere, or the host app repositioning the cursor.
        //
        // This deliberately does NOT fire for moves the IME itself made. Typing during the upload
        // is allowed by design (VoiceInputManager.isCapturing() is false once a stop is requested),
        // but the old test compared against the caret position captured at record time, so every
        // character the user typed while waiting armed this flag and destroyed their own dictation.
        //
        // mInputLogic.onUpdateSelection() has not run yet at this point, so the expected selection
        // still holds what the IME predicted before this report — which is exactly what makes
        // "did we cause this?" answerable here. Sticky, so moving away and back is still caught.
        if (mVoiceTargetEditorId != null && !mVoiceTargetSelectionChanged) {
            // The same test as InputLogic.onUpdateSelection: a slow editor reports a move for an
            // earlier key after the expected selection moved on, and that is not a user move (R-19).
            final boolean imeExpectedThisMove = mInputLogic.mConnection.isBelatedExpectedUpdate(
                    oldSelStart, newSelStart, oldSelEnd, newSelEnd, composingSpanStart, composingSpanEnd);
            if (!imeExpectedThisMove) mVoiceTargetSelectionChanged = true;
        }

        // This call happens whether our view is displayed or not, but if it's not then we should
        // not attempt recorrection. This is true even with a hardware keyboard connected: if the
        // view is not displayed we have no means of showing suggestions anyway, and if it is then
        // we want to show suggestions anyway.
        final SettingsValues settingsValues = mSettings.getCurrent();
        if (isInputViewShown()
                && mInputLogic.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                composingSpanStart, composingSpanEnd, settingsValues)) {
            // we don't want to update a manually set shift state if selection changed towards one side
            // because this may end the manual shift, which is unwanted in case of shift + arrow keys for changing selection
            // todo: this is not fully implemented yet, and maybe should be behind a setting
            if (mKeyboardSwitcher.getKeyboard() != null && mKeyboardSwitcher.getKeyboard().mId.isAlphabetShiftedManually()
                && ((oldSelEnd == newSelEnd && oldSelStart != newSelStart) || (oldSelEnd != newSelEnd && oldSelStart == newSelStart)))
                return;
            mKeyboardSwitcher.requestUpdatingShiftState(getCurrentAutoCapsState(), getCurrentRecapitalizeState());
        }
    }

    /**
     * This is called when the user has clicked on the extracted text view,
     * when running in fullscreen mode.  The default implementation hides
     * the suggestions view when this happens, but only if the extracted text
     * editor has a vertical scroll bar because its text doesn't fit.
     * Here we override the behavior due to the possibility that a re-correction could
     * cause the suggestions strip to disappear and re-appear.
     */
    @Override
    public void onExtractedTextClicked() {
        if (mSettings.getCurrent().needsToLookupSuggestions()) {
            return;
        }

        super.onExtractedTextClicked();
    }

    /**
     * This is called when the user has performed a cursor movement in the
     * extracted text view, when it is running in fullscreen mode.  The default
     * implementation hides the suggestions view when a vertical movement
     * happens, but only if the extracted text editor has a vertical scroll bar
     * because its text doesn't fit.
     * Here we override the behavior due to the possibility that a re-correction could
     * cause the suggestions strip to disappear and re-appear.
     */
    @Override
    public void onExtractedCursorMovement(final int dx, final int dy) {
        if (mSettings.getCurrent().needsToLookupSuggestions()) {
            return;
        }

        super.onExtractedCursorMovement(dx, dy);
    }

    @Override
    public void hideWindow() {
        Log.i(TAG, "hideWindow");
        if (hasSuggestionStripView() && mSettings.getCurrent().mToolbarMode == ToolbarMode.EXPANDABLE)
            mSuggestionStripView.setToolbarVisibility(false);
        mKeyboardSwitcher.onHideWindow();

        if (TRACE) Debug.stopMethodTracing();
        if (isShowingOptionDialog()) {
            mOptionsDialog.dismiss();
            mOptionsDialog = null;
        }
        super.hideWindow();
    }

    @Override
    public void requestHideSelf(int flags) {
        super.requestHideSelf(flags);
        Log.i(TAG, "requestHideSelf: " + flags);
    }

    @Override
    public void onSwipeDownOnToolbar() {
        requestHideSelf(0);
    }

    @Override
    public void onDisplayCompletions(final CompletionInfo[] applicationSpecifiedCompletions) {
        if (DebugFlags.DEBUG_ENABLED) {
            Log.i(TAG, "Received completions:");
            if (applicationSpecifiedCompletions != null) {
                // Log only the length: the completions hold text from the host app.
                for (int i = 0; i < applicationSpecifiedCompletions.length; i++) {
                    final CompletionInfo ci = applicationSpecifiedCompletions[i];
                    final CharSequence t = ci == null ? null : ci.getText();
                    final int len = t == null ? 0 : t.length();
                    Log.i(TAG, "  #" + i + ": " + len + " chars");
                }
            }
        }
        if (!mSettings.getCurrent().isApplicationSpecifiedCompletionsOn()) {
            return;
        }
        // If we have an update request in flight, we need to cancel it so it does not override
        // these completions.
        mHandler.cancelUpdateSuggestionStrip();
        if (applicationSpecifiedCompletions == null) {
            setNeutralSuggestionStrip();
            return;
        }

        final ArrayList<SuggestedWords.SuggestedWordInfo> applicationSuggestedWords =
                SuggestedWords.getFromApplicationSpecifiedCompletions(
                        applicationSpecifiedCompletions);
        final SuggestedWords suggestedWords = new SuggestedWords(applicationSuggestedWords,
                null /* rawSuggestions */,
                null /* typedWord */,
                false /* typedWordValid */,
                false /* willAutoCorrect */,
                false /* isObsoleteSuggestions */,
                SuggestedWords.INPUT_STYLE_APPLICATION_SPECIFIED /* inputStyle */,
                SuggestedWords.NOT_A_SEQUENCE_NUMBER);
        // When in fullscreen mode, show completions generated by the application forcibly
        setSuggestedWords(suggestedWords);
    }

    @Override
    public void onComputeInsets(final InputMethodService.Insets outInsets) {
        super.onComputeInsets(outInsets);
        // This method may be called before {@link #setInputView(View)}.
        if (mInputView == null) {
            return;
        }
        final View visibleKeyboardView = mKeyboardSwitcher.getWrapperView();
        if (visibleKeyboardView == null) {
            return;
        }
        final int inputHeight = mInputView.getHeight();
        if (isImeSuppressedByHardwareKeyboard() && !visibleKeyboardView.isShown()) {
            // If there is a hardware keyboard and a visible software keyboard view has been hidden,
            // no visual element will be shown on the screen.
            // for some reason setting contentTopInsets and visibleTopInsets broke somewhere along the
            // way from OpenBoard to HeliBoard (GH-702, GH-1455), but not setting anything seems to work
            mInsetsUpdater.setInsets(outInsets);
            return;
        }
        final int stripHeight = mKeyboardSwitcher.isShowingStripContainer() ? mKeyboardSwitcher.getStripContainer().getHeight() : 0;
        int visibleTopY = inputHeight - visibleKeyboardView.getHeight() - stripHeight;

        if (hasSuggestionStripView()) {
            mSuggestionStripView.setMoreSuggestionsHeight(visibleTopY);
        }

        // Need to set expanded touchable region only if a keyboard view is being shown.
        if (visibleKeyboardView.isShown()) {
            final int touchLeft = 0;
            final int touchTop = mKeyboardSwitcher.isShowingPopupKeysPanel() ? 0 : visibleTopY;
            final int touchRight = visibleKeyboardView.getWidth();
            final int touchBottom = inputHeight
                    // Extend touchable region below the keyboard.
                    + EXTENDED_TOUCHABLE_REGION_HEIGHT;
            outInsets.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_REGION;
            outInsets.touchableRegion.set(touchLeft, touchTop, touchRight, touchBottom);
        }

        // Has to be subtracted after calculating touchableRegion
        visibleTopY -= getEmojiSearchActivityHeight();

        outInsets.contentTopInsets = visibleTopY;
        outInsets.visibleTopInsets = visibleTopY;
        mInsetsUpdater.setInsets(outInsets);
    }

    public void startShowingInputView(final boolean needsToLoadKeyboard) {
        mIsExecutingStartShowingInputView = true;
        // This {@link #showWindow(boolean)} will eventually call back
        // {@link #onEvaluateInputViewShown()}.
        showWindow(true /* showInput */);
        mIsExecutingStartShowingInputView = false;
        if (needsToLoadKeyboard) {
            loadKeyboard();
        }
    }

    public void stopShowingInputView() {
        showWindow(false /* showInput */);
    }

    @Override
    public boolean onShowInputRequested(final int flags, final boolean configChange) {
        if (isImeSuppressedByHardwareKeyboard()) {
            return true;
        }
        return super.onShowInputRequested(flags, configChange);
    }

    @Override
    public boolean onEvaluateInputViewShown() {
        if (mIsExecutingStartShowingInputView) {
            return true;
        }
        return super.onEvaluateInputViewShown();
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        if (isImeSuppressedByHardwareKeyboard()) {
            // If there is a hardware keyboard, disable full screen mode.
            return false;
        }
        // Reread resource value here, because this method is called by the framework as needed.
        final boolean isFullscreenModeAllowed = Settings.readFullscreenModeAllowed(getResources());
        if (super.onEvaluateFullscreenMode() && isFullscreenModeAllowed) {
            // TODO: Remove this hack. Actually we should not really assume NO_EXTRACT_UI
            // implies NO_FULLSCREEN. However, the framework mistakenly does.  i.e. NO_EXTRACT_UI
            // without NO_FULLSCREEN doesn't work as expected. Because of this we need this
            // hack for now.  Let's get rid of this once the framework gets fixed.
            final EditorInfo ei = getCurrentInputEditorInfo();
            if (ei == null) return false;
            final boolean noExtractUi = (ei.imeOptions & EditorInfo.IME_FLAG_NO_EXTRACT_UI) != 0;
            final boolean noFullscreen = (ei.imeOptions & EditorInfo.IME_FLAG_NO_FULLSCREEN) != 0;
            if (noExtractUi || noFullscreen) return false;
            if (mKeyboardSwitcher.getVisibleKeyboardView() == null || mSuggestionStripView == null) return false;
            final int usedHeight = mKeyboardSwitcher.getVisibleKeyboardView().getHeight() + mSuggestionStripView.getHeight();
            final int availableHeight = getResources().getDisplayMetrics().heightPixels;
            return usedHeight > availableHeight * 0.6; // if we have less than 40% available, use fullscreen mode
        }
        return false;
    }

    @Override
    public void updateFullscreenMode() {
        super.updateFullscreenMode();
        KtxKt.updateSoftInputWindowLayoutParameters(this, mInputView);
    }

    @Override
    @RequiresApi(api = Build.VERSION_CODES.R)
    public InlineSuggestionsRequest onCreateInlineSuggestionsRequest(@NonNull Bundle uiExtras) {
        Log.d(TAG,"onCreateInlineSuggestionsRequest called");
        if (Settings.getValues().mSuggestionStripHiddenPerUserSettings) {
            return null;
        }

        return InlineAutofillUtils.createInlineSuggestionRequest(mDisplayContext);
    }

    @Override
    @RequiresApi(api = Build.VERSION_CODES.R)
    public boolean onInlineSuggestionsResponse(InlineSuggestionsResponse response) {
        Log.d(TAG,"onInlineSuggestionsResponse called");
        // There is no strip view during emoji search.
        if (Settings.getValues().mSuggestionStripHiddenPerUserSettings || !hasSuggestionStripView()) {
            return false;
        }

        final List<InlineSuggestion> inlineSuggestions = response.getInlineSuggestions();
        if (inlineSuggestions.isEmpty()) {
            return false;
        }

        final View inlineSuggestionView = InlineAutofillUtils.createView(inlineSuggestions, mDisplayContext);

        // Without this function the inline autofill suggestions will not be visible
        mHandler.cancelResumeSuggestions();

        mSuggestionStripView.setExternalSuggestionView(inlineSuggestionView, true);

        return true;
    }

    public int getCurrentAutoCapsState() {
        return mInputLogic.getCurrentAutoCapsState(mSettings.getCurrent());
    }

    @Nullable
    public RecapitalizeMode getCurrentRecapitalizeState() {
        return mInputLogic.getCurrentRecapitalizeState();
    }

    /**
     * @param codePoints code points to get coordinates for.
     * @return x,y coordinates for this keyboard, as a flattened array.
     */
    public int[] getCoordinatesForCurrentKeyboard(final int[] codePoints) {
        final Keyboard keyboard = mKeyboardSwitcher.getKeyboard();
        if (null == keyboard) {
            return CoordinateUtils.newCoordinateArray(codePoints.length,
                    Constants.NOT_A_COORDINATE, Constants.NOT_A_COORDINATE);
        }
        return keyboard.getCoordinates(codePoints);
    }

    public void displaySettingsDialog() {
        launchSettings();
    }

    public boolean showInputPickerDialog() {
        if (isShowingOptionDialog()) return false;
        if (mRichImm.hasMultipleEnabledIMEsOrSubtypes(true)) {
            mOptionsDialog = InputMethodPickerKt.createInputMethodPickerDialog(this, mRichImm, mKeyboardSwitcher.getMainKeyboardView().getWindowToken());
            mOptionsDialog.show();
            return true;
        }
        return false;
    }

    private boolean isShowingOptionDialog() {
        return mOptionsDialog != null && mOptionsDialog.isShowing();
    }

    // called when language switch key is pressed (either the keyboard key, or long-press comma)
    public void switchToNextSubtype() {
        final boolean switchSubtype = mSettings.getCurrent().mLanguageSwitchKeyToOtherSubtypes;
        final boolean switchIme = mSettings.getCurrent().mLanguageSwitchKeyToOtherImes;

        // switch IME if wanted and possible
        if (switchIme && !switchSubtype && ImeCompat.INSTANCE.switchInputMethod(this))
            return;
        final boolean hasMoreThanOneSubtype = mRichImm.hasMultipleEnabledSubtypesInThisIme(true);
        // switch subtype if wanted, do nothing if no other subtype is available
        if (switchSubtype && !switchIme) {
            if (hasMoreThanOneSubtype)
                // switch to previous subtype if current one was used, otherwise cycle through list
                mSubtypeState.switchSubtype(mRichImm);
            return;
        }
        // language key set to switch both, or language key is not shown on keyboard -> switch both
        if (hasMoreThanOneSubtype && mSubtypeState.getCurrentSubtypeHasBeenUsed()) {
            mSubtypeState.switchSubtype(mRichImm);
            return;
        }
        if (ImeCompat.INSTANCE.shouldSwitchToOtherInputMethods(this)) {
            final InputMethodSubtype nextSubtype = mRichImm.getNextSubtypeInThisIme(false);
            if (nextSubtype != null) {
                switchToSubtype(nextSubtype);
                return;
            } else if (ImeCompat.INSTANCE.switchInputMethod(this)) {
                return;
            }
        }
        mSubtypeState.switchSubtype(mRichImm);
    }

    // Implementation of {@link SuggestionStripView.Listener}.
    @Override
    public void onCodeInput(final int codePoint, final int x, final int y, final boolean isKeyRepeat) {
        mKeyboardActionListener.onCodeInput(codePoint, x, y, isKeyRepeat);
    }

    // This method is public for testability of LatinIME, but also in the future it should
    // completely replace #onCodeInput.
    public void onEvent(@NonNull final Event event) {
        if (KeyCode.VOICE_INPUT == event.getKeyCode() || KeyCode.VOICE_STT_INPUT == event.getKeyCode()) {
            if (mVoiceInputManager != null) {
                switch (mVoiceInputManager.getState()) {
                    case RECORDING -> mVoiceInputManager.stopRecording();
                    // Tapping the mic again during upload reads as "never mind". This used to be a
                    // dead key: startRecording() bailed out because the state wasn't IDLE, leaving
                    // the overlay's Cancel button as the only way out — and that button isn't
                    // reachable at all when the toolbar is hidden.
                    case TRANSCRIBING -> mVoiceInputManager.cancelRecording();
                    // onRecordingStarted cancels Text Fix and Translate.
                    case IDLE -> mVoiceInputManager.startRecording(KeyCode.VOICE_STT_INPUT == event.getKeyCode());
                }
            }
            return;
        }
        if (KeyCode.TEXT_FIX == event.getKeyCode() || KeyCode.TEXT_FIX_2 == event.getKeyCode()) {
            if (mTextFixManager != null) {
                final boolean wasWorking = mTextFixManager.getState() == TextFixManager.State.WORKING;
                // Cancels an in-flight request and clears any proposal still on screen. The latter
                // matters even when starting fresh: a previous proposal left in place would still be
                // committed by Replace if this new request failed.
                clearPendingTextFixState();
                if (!wasWorking) {
                    // No paid AI request on a locked device (same rule as the toolbar and the clipboard).
                    if (IsLockedCompatKt.isDeviceLocked(this)) return;
                    // The proposal and Replace show only in the strip: no strip, no paid request.
                    if (!isSuggestionStripShown()) {
                        mKeyboardSwitcher.showToast(R.string.ai_needs_suggestion_strip, false);
                        return;
                    }
                    // onWorking cancels voice and Translate after the checks pass.
                    mTextFixManager.startTextFix(KeyCode.TEXT_FIX_2 == event.getKeyCode()
                            ? TextFixManager.Variant.SECONDARY : TextFixManager.Variant.PRIMARY);
                }
            }
            return;
        }
        if (KeyCode.TRANSLATE == event.getKeyCode()) {
            onTranslateKeyPressed();
            return;
        }
        // No clipboard history on a locked device. This also covers custom layouts with a
        // clipboard key. A paste key is refused in ClipboardHistoryManager.retrieveClipboardContent.
        if (event.getKeyCode() == KeyCode.CLIPBOARD && IsLockedCompatKt.isDeviceLocked(this)) return;
        releaseAiOverlayIfEditingText(event);
        final InputTransaction completeInputTransaction =
                mInputLogic.onCodeInput(mSettings.getCurrent(), event,
                        mKeyboardSwitcher.getKeyboardShiftMode(),
                        mKeyboardSwitcher.getCurrentKeyboardScript(), mHandler);
        updateStateAfterInputTransaction(completeInputTransaction);
        mKeyboardSwitcher.onEvent(event, getCurrentAutoCapsState(), getCurrentRecapitalizeState());
    }

    /**
     * Hands the suggestion strip back to normal suggestions once the user starts editing text
     * again.
     *
     * {@code SuggestionStripView.setSuggestions} refuses to draw while an AI overlay is installed,
     * and nothing on the typing path used to take a Text Fix proposal or an open Translate menu
     * down. So typing after either one left the strip stuck on the overlay — no suggestions, no
     * auto-correct display — for the rest of the field.
     *
     * Restricted to events that actually change the text. Clearing on <em>any</em> event would
     * throw away a proposal the user is still reading because they happened to press Shift, or
     * scrolled, or switched layout to check something.
     */
    private void releaseAiOverlayIfEditingText(@NonNull final Event event) {
        if (!changesEditorText(event)) return;
        releaseAiOverlaysForCommittedText();
    }

    /**
     * Retires a stale AI proposal when text is committed by some route other than a key event —
     * an emoji, a clip, a suggestion, the start of a glide.
     *
     * Guarded rather than unconditional: {@code clearPending*State()} also calls
     * {@code manager.cancel()}, so calling it blindly here aborted a Text Fix or Translate request
     * the user had already paid for, reporting only {@code onFinished()} — no result, no error, no
     * clipboard rescue. In the guarded states (a proposal, an open Translate menu, or an error
     * overlay that waits for its hide) both managers are IDLE, so the cancel inside is a no-op and
     * only the overlay is taken down.
     */
    private void releaseAiOverlaysForCommittedText() {
        if (mPendingTextFixProposed == null && !mTranslateMenuOpen
                && mTextFixErrorOverlayHideRunnable == null
                && mTranslateErrorOverlayHideRunnable == null) return;
        clearPendingTextFixState();
        clearPendingTranslateState();
        // Closing the overlay posts a resume of suggestions. It would run after this input and
        // mark the new word as resumed, and a resumed word is never autocorrected (R-05). The
        // input that follows updates the strip itself.
        mHandler.cancelResumeSuggestions();
    }

    private static boolean changesEditorText(@NonNull final Event event) {
        if (!event.isFunctionalKeyEvent()) return true;
        final int code = event.getKeyCode();
        return code == KeyCode.DELETE
                || code == KeyCode.CLIPBOARD_PASTE
                || code == KeyCode.CLIPBOARD_CUT
                || code == KeyCode.CLEAR_FIELD
                || code == KeyCode.UNDO
                || code == KeyCode.REDO;
    }

    public void onTextInput(@Nullable final String rawText) {
        if (rawText == null) return;
        releaseAiOverlaysForCommittedText();
        // TODO: have the keyboard pass the correct key code when we need it.
        final Event event = Event.createSoftwareTextEvent(rawText, KeyCode.MULTIPLE_CODE_POINTS, null);
        final InputTransaction completeInputTransaction =
                mInputLogic.onTextInput(mSettings.getCurrent(), event,
                        mKeyboardSwitcher.getKeyboardShiftMode(), mHandler);
        updateStateAfterInputTransaction(completeInputTransaction);
        mInputLogic.restartSuggestionsOnWordTouchedByCursor(mSettings.getCurrent(), mKeyboardSwitcher.getCurrentKeyboardScript());
        mKeyboardSwitcher.onEvent(event, getCurrentAutoCapsState(), getCurrentRecapitalizeState());
    }

    public void onStartBatchInput() {
        // A glide is typing input too. Like a key press, it only stops the dictation. The batch
        // input is not started, so the updates and the end of this glide do nothing.
        if (isVoiceRecording()) {
            stopVoiceRecording();
            return;
        }
        releaseAiOverlaysForCommittedText();
        mInputLogic.onStartBatchInput(mSettings.getCurrent(), mKeyboardSwitcher, mHandler);
        mGestureConsumer.onGestureStarted(mRichImm.getCurrentSubtypeLocale(), mKeyboardSwitcher.getKeyboard());
    }

    public void onUpdateBatchInput(final InputPointers batchPointers) {
        mInputLogic.onUpdateBatchInput(batchPointers);
    }

    public void onEndBatchInput(final InputPointers batchPointers) {
        mInputLogic.onEndBatchInput(batchPointers);
        mGestureConsumer.onGestureCompleted(batchPointers);
    }

    public void onCancelBatchInput() {
        mInputLogic.onCancelBatchInput(mHandler);
        mGestureConsumer.onGestureCanceled();
    }

    /**
     * To be called after the InputLogic has gotten a chance to act on the suggested words by the
     * IME for the full gesture, possibly updating the TextView to reflect the first suggestion.
     * <p>
     * This method must be run on the UI Thread.
     * @param suggestedWords suggested words by the IME for the full gesture.
     */
    public void onTailBatchInputResultShown(final SuggestedWords suggestedWords) {
        mGestureConsumer.onImeSuggestionsProcessed(suggestedWords,
                mInputLogic.getComposingStart(), mInputLogic.getComposingLength(),
                mDictionaryFacilitator);
    }

    // This method must run on the UI Thread.
    private void showGesturePreviewAndSetSuggestions(@NonNull final SuggestedWords suggestedWords,
                                              final boolean dismissGestureFloatingPreviewText) {
        setSuggestions(suggestedWords);
        final MainKeyboardView mainKeyboardView = mKeyboardSwitcher.getMainKeyboardView();
        mainKeyboardView.showGestureFloatingPreviewText(suggestedWords,
                dismissGestureFloatingPreviewText /* dismissDelayed */);
    }

    public boolean hasSuggestionStripView() {
        return null != mSuggestionStripView;
    }

    /**
     * The AI overlays show only in the strip. In emoji mode and with the toolbar hidden the strip
     * exists but is GONE, so a request there had no visible progress or result (R-25).
     */
    private boolean isSuggestionStripShown() {
        return mSuggestionStripView != null && mSuggestionStripView.isShown();
    }

    private void setSuggestedWords(final SuggestedWords suggestedWords) {
        final SettingsValues currentSettingsValues = mSettings.getCurrent();
        mInputLogic.setSuggestedWords(suggestedWords);
        // TODO: Modify this when we support suggestions with hard keyboard
        if (!hasSuggestionStripView()) {
            return;
        }
        if (!onEvaluateInputViewShown()) {
            return;
        }

        final boolean isEmptyApplicationSpecifiedCompletions =
                currentSettingsValues.isApplicationSpecifiedCompletionsOn()
                        && suggestedWords.isEmpty();
        final boolean noSuggestionsFromDictionaries = suggestedWords.isEmpty()
                || suggestedWords.isPunctuationSuggestions()
                || isEmptyApplicationSpecifiedCompletions;

        if (currentSettingsValues.isSuggestionsEnabledPerUserSettings()
                || currentSettingsValues.isApplicationSpecifiedCompletionsOn()
                // We should clear the contextual strip if there is no suggestion from dictionaries.
                || noSuggestionsFromDictionaries) {
            mSuggestionStripView.setSuggestions(suggestedWords,
                    mRichImm.getCurrentSubtype().isRtlSubtype());
            // Auto hide the toolbar if dictionary suggestions are available
            if (currentSettingsValues.mAutoHideToolbar && !noSuggestionsFromDictionaries) {
                mSuggestionStripView.setToolbarVisibility(false);
            }
        }
    }

    @Override
    public void setSuggestions(final SuggestedWords suggestedWords) {
        if (suggestedWords.isEmpty()) {
            // avoids showing clipboard suggestion when starting gesture typing
            // should be fine, as there will be another suggestion in a few ms
            // (but not a great style to avoid this visual glitch, maybe revert this commit and replace with sth better)
            if (suggestedWords.mInputStyle != SuggestedWords.INPUT_STYLE_UPDATE_BATCH)
                setNeutralSuggestionStrip();
        } else {
            setSuggestedWords(suggestedWords);
        }
        // Cache the auto-correction in accessibility code so we can speak it if the user
        // touches a key that will insert it.
        AccessibilityUtils.Companion.getInstance().setAutoCorrection(suggestedWords);
    }

    @Override
    public void showSuggestionStrip() {
        if (hasSuggestionStripView()) {
            mSuggestionStripView.setToolbarVisibility(false);
        }
    }

    // Called from {@link SuggestionStripView} through the {@link SuggestionStripView#Listener}
    // interface
    @Override
    public void pickSuggestionManually(final SuggestedWordInfo suggestionInfo) {
        final InputTransaction completeInputTransaction = mInputLogic.onPickSuggestionManually(
                mSettings.getCurrent(), suggestionInfo,
                mKeyboardSwitcher.getKeyboardShiftMode(),
                mKeyboardSwitcher.getCurrentKeyboardScript(),
                mHandler);
        updateStateAfterInputTransaction(completeInputTransaction);
    }

    /**
     *  Checks if a recent clipboard suggestion is available. If available, it is set in suggestion strip.
     *  returns whether a clipboard suggestion has been set.
     */
    public boolean tryShowClipboardSuggestion() {
        final View clipboardView = mClipboardHistoryManager.getClipboardSuggestionView(getCurrentInputEditorInfo(), mSuggestionStripView);
        if (clipboardView != null && hasSuggestionStripView()) {
            mSuggestionStripView.setExternalSuggestionView(clipboardView, false);
            return true;
        }
        return false;
    }

    // This will first try showing a clipboard suggestion. On success, the toolbar will be hidden
    // if the "Auto hide toolbar" is enabled. Otherwise, an empty suggestion strip (if prediction
    // is enabled) or punctuation suggestions (if it's disabled) will be set.
    // Then, the toolbar will be shown automatically if the relevant setting is enabled
    // and there is a selection of text or it's the start of a line.
    @Override
    public void setNeutralSuggestionStrip() {
        final SettingsValues currentSettings = mSettings.getCurrent();
        if (tryShowClipboardSuggestion()) {
            // clipboard suggestion has been set
            if (hasSuggestionStripView() && currentSettings.mAutoHideToolbar)
                mSuggestionStripView.setToolbarVisibility(false);
            return;
        }
        final SuggestedWords neutralSuggestions = currentSettings.mSuggestPunctuation
                ? currentSettings.mSpacingAndPunctuations.mSuggestPuncList
                : SuggestedWords.getEmptyInstance();
        setSuggestedWords(neutralSuggestions);
        if (hasSuggestionStripView() && currentSettings.mAutoShowToolbar) {
            final int codePointBeforeCursor = mInputLogic.mConnection.getCodePointBeforeCursor();
            if (mInputLogic.mConnection.hasSelection()
                    || codePointBeforeCursor == Constants.NOT_A_CODE
                    || codePointBeforeCursor == Constants.CODE_ENTER) {
                mSuggestionStripView.setToolbarVisibility(true);
            }
        }
    }

    @Override
    public void removeSuggestion(final String word) {
        mDictionaryFacilitator.removeWord(word);
    }

    @Override
    public void removeExternalSuggestions() {
        setNeutralSuggestionStrip();
        mHandler.postResumeSuggestions(false);
    }

    private void loadKeyboard() {
        // Since we are switching languages, the most urgent thing is to let the keyboard graphics
        // update. LoadKeyboard does that, but we need to wait for buffer flip for it to be on
        // the screen. Anything we do right now will delay this, so wait until the next frame
        // before we do the rest, like reopening dictionaries and updating suggestions. So we
        // post a message.
        mHandler.postReopenDictionaries();
        loadSettings();
        if (mKeyboardSwitcher.getMainKeyboardView() != null) {
            // Reload keyboard because the current language has been changed.
            mKeyboardSwitcher.reloadMainKeyboard();
        }
    }

    /**
     * After an input transaction has been executed, some state must be updated. This includes
     * the shift state of the keyboard and suggestions. This method looks at the finished
     * inputTransaction to find out what is necessary and updates the state accordingly.
     * @param inputTransaction The transaction that has been executed.
     */
    private void updateStateAfterInputTransaction(final InputTransaction inputTransaction) {
        switch (inputTransaction.getRequiredShiftUpdate()) {
            case InputTransaction.SHIFT_UPDATE_LATER -> mHandler.postUpdateShiftState();
            case InputTransaction.SHIFT_UPDATE_NOW -> mKeyboardSwitcher
                    .requestUpdatingShiftState(getCurrentAutoCapsState(), getCurrentRecapitalizeState());
            default -> {
            } // SHIFT_NO_UPDATE
        }
        if (inputTransaction.requiresUpdateSuggestions()) {
            final int inputStyle;
            if (inputTransaction.getEvent().isSuggestionStripPress()) {
                // Suggestion strip press: no input.
                inputStyle = SuggestedWords.INPUT_STYLE_NONE;
            } else if (inputTransaction.getEvent().isGesture()) {
                inputStyle = SuggestedWords.INPUT_STYLE_TAIL_BATCH;
            } else {
                inputStyle = SuggestedWords.INPUT_STYLE_TYPING;
            }
            mHandler.postUpdateSuggestionStrip(inputStyle);
        }
        if (inputTransaction.didAffectContents()) {
            mSubtypeState.setCurrentSubtypeHasBeenUsed();
        }
    }

    public void hapticAndAudioFeedback(final int code, final int repeatCount,
                                       final HapticEvent hapticEvent) {
        final MainKeyboardView keyboardView = mKeyboardSwitcher.getMainKeyboardView();
        if (keyboardView != null && keyboardView.isInDraggingFinger()) {
            // No need to feedback while finger is dragging.
            return;
        }
        if (repeatCount > 0) {
            // No need to feedback when repeat delete/cursor keys will have no effect.
            switch (code) {
            case KeyCode.DELETE, KeyCode.ARROW_LEFT, KeyCode.ARROW_UP, KeyCode.WORD_LEFT, KeyCode.PAGE_UP:
                if (!mInputLogic.mConnection.canDeleteCharacters())
                    return;
                break;
            case KeyCode.ARROW_RIGHT, KeyCode.ARROW_DOWN, KeyCode.WORD_RIGHT, KeyCode.PAGE_DOWN:
                if (!mInputLogic.mConnection.hasTextAfterCursor())
                    return;
                break;
            }
            // TODO: Use event time that the last feedback has been generated instead of relying on
            // a repeat count to thin out feedback.
            if (repeatCount % PERIOD_FOR_AUDIO_AND_HAPTIC_FEEDBACK_IN_KEY_REPEAT == 0) {
                return;
            }
        }
        final AudioAndHapticFeedbackManager feedbackManager =
                AudioAndHapticFeedbackManager.getInstance();

        feedbackManager.performHapticFeedback(keyboardView, hapticEvent);
        feedbackManager.performAudioFeedback(code, hapticEvent);
    }

    // Hooks for hardware keyboard
    @Override
    public boolean onKeyDown(final int keyCode, final KeyEvent keyEvent) {
        if (mKeyboardActionListener.onKeyDown(keyCode, keyEvent))
            return true;
        return super.onKeyDown(keyCode, keyEvent);
    }

    @Override
    public boolean onKeyUp(final int keyCode, final KeyEvent keyEvent) {
        if (mKeyboardActionListener.onKeyUp(keyCode, keyEvent))
            return true;
        return super.onKeyUp(keyCode, keyEvent);
    }

    // onKeyDown and onKeyUp are the main events we are interested in. There are two more events
    // related to handling of hardware key events that we may want to implement in the future:
    // boolean onKeyLongPress(final int keyCode, final KeyEvent event);
    // boolean onKeyMultiple(final int keyCode, final int count, final KeyEvent event);

    // receive ringer mode change.
    private final BroadcastReceiver mRingerModeChangeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(final Context context, final Intent intent) {
            final String action = intent.getAction();
            if (AudioManager.RINGER_MODE_CHANGED_ACTION.equals(action)) {
                boolean dnd;
                try {
                    dnd = android.provider.Settings.Global.getInt(context.getContentResolver(), "zen_mode") != 0;
                } catch (android.provider.Settings.SettingNotFoundException e) {
                    dnd = false;
                    Log.w(TAG, "zen_mode setting not found, assuming disabled");
                }
                Log.i(TAG, "ringer mode changed, zen_mode on: "+dnd);
                AudioAndHapticFeedbackManager.getInstance().onRingerModeChanged(dnd);
            }
        }
    };

    public ClipboardHistoryManager getClipboardHistoryManager() {
        return mClipboardHistoryManager;
    }

    void launchSettings() {
        mInputLogic.commitTyped(mSettings.getCurrent(), LastComposedWord.NOT_A_SEPARATOR);
        requestHideSelf(0);
        final MainKeyboardView mainKeyboardView = mKeyboardSwitcher.getMainKeyboardView();
        if (mainKeyboardView != null) {
            mainKeyboardView.closing();
        }
        final Intent intent = new Intent();
        intent.setClass(LatinIME.this, SettingsActivity2.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(intent);
    }

    public void launchEmojiSearch() {
        Log.d("emoji-search", "before activity launch");
        startActivity(new Intent().setClass(this, EmojiSearchActivity.class)
                          .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && EmojiSearchActivity.EMOJI_SEARCH_DONE_ACTION.equals(intent.getAction()) && ! isEmojiSearch()) {
            if (intent.getBooleanExtra(EmojiSearchActivity.IME_CLOSED_KEY, false)) {
                requestHideSelf(0);
            } else {
                mHandler.postDelayed(() -> KeyboardSwitcher.getInstance().setEmojiKeyboard(), 100);
                if (intent.hasExtra(EmojiSearchActivity.EMOJI_KEY)) {
                     onTextInput(intent.getStringExtra(EmojiSearchActivity.EMOJI_KEY));
                }
            }

            stopSelf(startId); // Allow the service to be destroyed when unbound
            return START_NOT_STICKY;
        }

        return super.onStartCommand(intent, flags, startId);
    }

    public boolean isEmojiSearch() {
        return getEmojiSearchActivityHeight() > 0;
    }

    private int getEmojiSearchActivityHeight() {
        return EmojiSearchActivity.Companion.decodePrivateImeOptions(getCurrentInputEditorInfo()).height();
    }

    public void dumpDictionaryForDebug(final String dictName) {
        if (!mDictionaryFacilitator.isActive()) {
            resetDictionaryFacilitatorIfNecessary();
        }
        mDictionaryFacilitator.dumpDictionaryForDebug(dictName);
    }

    public void debugDumpStateAndCrashWithException(final String context) {
        final SettingsValues settingsValues = mSettings.getCurrent();
        String s = settingsValues.toString() + "\nAttributes : " + settingsValues.mInputAttributes +
                "\nContext : " + context;
        throw new RuntimeException(s);
    }

    @Override
    protected void dump(final FileDescriptor fd, final PrintWriter fout, final String[] args) {
        super.dump(fd, fout, args);

        final Printer p = new PrintWriterPrinter(fout);
        p.println("LatinIME state :");
        p.println("  VersionCode = " + BuildConfig.VERSION_CODE);
        p.println("  VersionName = " + BuildConfig.VERSION_NAME);
        final Keyboard keyboard = mKeyboardSwitcher.getKeyboard();
        final int keyboardMode = keyboard != null ? keyboard.mId.mMode : -1;
        p.println("  Keyboard mode = " + keyboardMode);
        final SettingsValues settingsValues = mSettings.getCurrent();
        p.println(settingsValues.dump());
        p.println(mDictionaryFacilitator.dump(this));
    }

    // slightly modified from Simple Keyboard: https://github.com/rkkr/simple-keyboard/blob/master/app/src/main/java/rkr/simplekeyboard/inputmethod/latin/LatinIME.java
    @SuppressWarnings("deprecation")
    private void setNavigationBarColor() {
        final SettingsValues settingsValues = mSettings.getCurrent();
        if (!settingsValues.mCustomNavBarColor)
            return;
        final int color = settingsValues.mColors.get(ColorType.NAVIGATION_BAR);
        final Window window = getWindow().getWindow();
        if (window == null)
            return;
        mOriginalNavBarColor = window.getNavigationBarColor();
        window.setNavigationBarColor(color);

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            return;
        final View view = window.getDecorView();
        mOriginalNavBarFlags = view.getSystemUiVisibility();
        if (ColorUtilKt.isBrightColor(color)) {
            view.setSystemUiVisibility(mOriginalNavBarFlags | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        } else {
            view.setSystemUiVisibility(mOriginalNavBarFlags & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }

    @SuppressWarnings("deprecation")
    private void clearNavigationBarColor() {
        final SettingsValues settingsValues = mSettings.getCurrent();
        if (!settingsValues.mCustomNavBarColor)
            return;
        final Window window = getWindow().getWindow();
        if (window == null) {
            return;
        }
        window.setNavigationBarColor(mOriginalNavBarColor);

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
            return;
        final View view = window.getDecorView();
        view.setSystemUiVisibility(mOriginalNavBarFlags);
    }

    // On HUAWEI devices with Android 12: a white bar may appear in landscape mode (issue #231)
    // We therefore need to make the color of the status bar transparent
    private void workaroundForHuaweiStatusBarIssue() {
        final Window window = getWindow().getWindow();
        if (window == null) {
            return;
        }
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.S && Build.MANUFACTURER.equals("HUAWEI")) {
            window.setStatusBarColor(Color.TRANSPARENT);
        }
    }

    @SuppressLint("SwitchIntDef")
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        switch (level) {
            case TRIM_MEMORY_RUNNING_LOW, TRIM_MEMORY_RUNNING_CRITICAL, TRIM_MEMORY_COMPLETE -> {
                KeyboardLayoutSet.onSystemLocaleChanged(); // clears caches, nothing else
                mKeyboardSwitcher.trimMemory();
                helium314.keyboard.latin.voice.ParakeetEngine.INSTANCE.releaseIfIdle();
            }
            // deallocateMemory always called on hiding, and should not be called when showing
        }
    }

    /**
     * True while the microphone is open, so a key press should stop recording rather than type.
     * Excludes the post-stop finalize window: the stop is already under way there, and reporting
     * true would make {@link helium314.keyboard.keyboard.KeyboardActionListenerImpl} discard the
     * key press without any recording left to stop.
     */
    public boolean isVoiceRecording() {
        return mVoiceInputManager != null && mVoiceInputManager.isCapturing();
    }

    private void cancelVoiceRecordingIfCapturing() {
        // Also abort an in-flight upload: when the user dismisses the keyboard mid-transcription
        // (Back key, app switch, finishInputView), they expect the network request to stop, not
        // to insert text into a stale field a few seconds later.
        clearVoiceTarget();
        if (mVoiceInputManager != null
                && mVoiceInputManager.getState() != VoiceInputManager.State.IDLE) {
            mVoiceInputManager.cancelRecording();
        }
    }

    /** Incognito mode is on, or the app asks the keyboard not to learn from this field. */
    private boolean isIncognitoField() {
        final EditorInfo ei = getCurrentInputEditorInfo();
        return mSettings.getCurrent().mIncognitoModeEnabled
                || (ei != null && (ei.imeOptions & EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0);
    }

    private void clearVoiceTarget() {
        mVoiceTargetEditorId = null;
        mVoiceTargetSessionGeneration = -1L;
        mVoiceTargetInputConnection = null;
        mVoiceTargetSelectionStart = Constants.NOT_A_CURSOR_POSITION;
        mVoiceTargetSelectionEnd = Constants.NOT_A_CURSOR_POSITION;
        mVoiceTargetSelectionChanged = false;
        mVoiceTargetIncognito = false;
    }

    public void stopVoiceRecording() {
        if (mVoiceInputManager != null) {
            mVoiceInputManager.stopRecording();
        }
    }
}
