// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.os.Handler
import android.os.Message
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodSubtype
import androidx.core.content.edit
import helium314.keyboard.ShadowInputMethodManager2
import helium314.keyboard.ShadowLocaleManagerCompat
import helium314.keyboard.event.Event
import helium314.keyboard.keyboard.Key
import helium314.keyboard.keyboard.KeyDetector
import helium314.keyboard.keyboard.Keyboard
import helium314.keyboard.keyboard.KeyboardId
import helium314.keyboard.keyboard.KeyboardLayoutSet
import helium314.keyboard.keyboard.KeyboardSwitcher
import helium314.keyboard.keyboard.KeyboardTheme
import helium314.keyboard.keyboard.MainKeyboardView
import helium314.keyboard.keyboard.internal.KeyboardBuilder
import helium314.keyboard.keyboard.internal.KeyboardParams
import helium314.keyboard.keyboard.internal.UniqueKeysCache
import helium314.keyboard.latin.common.Constants
import helium314.keyboard.latin.common.LocaleUtils.constructLocale
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.DictionaryInfoUtils
import helium314.keyboard.latin.utils.ScriptUtils
import helium314.keyboard.latin.utils.SubtypeSettings
import helium314.keyboard.latin.utils.SubtypeUtilsAdditional
import helium314.keyboard.latin.settings.SettingsSubtype.Companion.toSettingsSubtype
import helium314.keyboard.latin.utils.prefs
import org.junit.Assume
import org.junit.runner.RunWith
import org.junit.runners.model.FrameworkMethod
import org.mockito.Mockito
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.internal.bytecode.InstrumentationConfiguration
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.text.Normalizer
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.test.Test

/**
 * Typing accuracy benchmark. It types sentences into a fake text field through LatinIME,
 * InputLogic, Suggest and the native dictionary code, with the dictionaries of the APK and with
 * simulated tap errors. Then it compares the text in the field with the sentence.
 *
 * It runs only from `tools/typing-bench/run.zsh`, which builds the native library for the host.
 * In a usual test run it is skipped. `tools/typing-bench/README.md` gives the method and its limits.
 */
@RunWith(TypingBenchmark.Runner::class)
@Config(shadows = [
    ShadowLocaleManagerCompat::class,
    ShadowInputMethodManager2::class,
    ShadowInputMethodService::class,
    BenchKeyboardSwitcher::class,
    BenchHandler::class,
])
class TypingBenchmark {
    /** Robolectric replaces native methods with empty ones. The JNI classes must keep them. */
    class Runner(testClass: Class<*>) : RobolectricTestRunner(testClass) {
        override fun createClassLoaderConfig(method: FrameworkMethod): InstrumentationConfiguration =
            InstrumentationConfiguration.Builder(super.createClassLoaderConfig(method))
                .doNotInstrumentPackage("com.android.inputmethod.")
                .build()
    }

    /**
     * @param locales the main language, then the languages typed together with it
     * @param sigma standard deviation of a tap around the key centre, as a part of the key width
     * @param typist CLEAN, LAZY (no accent and no apostrophe), LOWERCASE (no shift key) or
     *  SLOPPY (some taps are missed or done twice, some letters are swapped)
     */
    private class Scenario(val locales: List<String>, val sigma: Double, val typist: Typist) {
        val languages = locales.map { it.substringBefore('-') }
        val name = languages.joinToString("+") + "-" +
            (if (sigma > 0 && typist == Typist.CLEAN) "noisy" else typist.name.lowercase())
    }

    private enum class Typist { CLEAN, LAZY, LOWERCASE, SLOPPY }

    private class Sentence(val id: Int, val language: String, val text: String)

    private class Counts {
        var words = 0
        var errors = 0
        val kinds = IntArray(KINDS.size)
        var wrongButInStrip = 0
        var predictable = 0
        var predicted = 0
        var letters = 0
        var lettersSaved = 0
    }

    private val latinIME by lazy { Robolectric.setupService(LatinIME::class.java) }
    private val inputLogic get() = latinIME.mInputLogic
    private val facilitator get() = LatinIME::class.java.getDeclaredField("mDictionaryFacilitator")
        .apply { isAccessible = true }.get(latinIME) as DictionaryFacilitator
    private val keyDetector = KeyDetector()
    private var keysByCode = emptyMap<Int, Key>()
    private var letterWidth = 0
    private var lastTapX = 0
    private var lastTapY = 0
    /** For a replay of the taps on a device: sentence id, x, y and code point of each tap. */
    private val tapLog = System.getenv("TYPING_BENCH_TAPS")?.let { File(it).bufferedWriter() }

    @Test fun run() {
        val lib = System.getenv("TYPING_BENCH_LIB")
        Assume.assumeTrue("only for tools/typing-bench/run.zsh", lib != null)
        System.load(lib)
        val outDir = File(System.getenv("TYPING_BENCH_OUT")!!).apply { mkdirs() }
        System.getenv("TYPING_BENCH_PROBE")?.let { return File(outDir, "probe.txt").writeText(probe(it)) }
        val corpusDir = File(System.getenv("TYPING_BENCH_CORPUS")!!)
        val limit = System.getenv("TYPING_BENCH_LIMIT")?.toIntOrNull() ?: Int.MAX_VALUE
        val sigma = System.getenv("TYPING_BENCH_SIGMA")?.toDoubleOrNull() ?: 0.22
        val only = System.getenv("TYPING_BENCH_ONLY")?.takeIf { it.isNotEmpty() }?.toRegex()

        val corpora = listOf("it", "en").associateWith { language ->
            File(corpusDir, "$language.tsv").readLines().filterNot { it.startsWith("#") }.take(limit).map {
                val fields = it.split('\t')
                Sentence(fields[0].toInt(), language, fields[2])
            }
        }
        val summary = StringBuilder("scenario\tlanguage\twords\terrors\terror %\t${KINDS.joinToString("\t")}" +
            "\twrong, right word in strip %\tnext word predicted %\tletters saved %\tms per word\n")
        for (locales in listOf(listOf("it"), listOf("en-US"), listOf("it", "en-US"))) {
            for ((noise, typist) in listOf(0.0 to Typist.CLEAN, 0.0 to Typist.LAZY, 0.0 to Typist.LOWERCASE,
                sigma to Typist.CLEAN, sigma to Typist.SLOPPY)) {
                val scenario = Scenario(locales, noise, typist)
                if (only != null && !only.containsMatchIn(scenario.name)) continue
                // Two languages: five sentences of one, then five of the other, as in two chats.
                val sentences = scenario.languages.map { corpora.getValue(it).chunked(5) }
                    .let { blocks -> (0 until blocks.maxOf { it.size }).flatMap { i -> blocks.flatMap { it.getOrElse(i) { emptyList() } } } }
                val start = System.nanoTime()
                val counts = run(scenario, sentences, File(outDir, "${scenario.name}.tsv"))
                val msPerWord = (System.nanoTime() - start) / 1e6 / counts.values.sumOf { it.words }
                for ((language, c) in counts) {
                    fun percent(part: Int, all: Int) = if (all == 0) "-" else "%.2f".format(100.0 * part / all)
                    summary.append("${scenario.name}\t$language\t${c.words}\t${c.errors}\t${percent(c.errors, c.words)}\t")
                        .append(c.kinds.joinToString("\t")).append('\t')
                        .append(percent(c.wrongButInStrip, c.errors)).append('\t')
                        .append(percent(c.predicted, c.predictable)).append('\t')
                        .append(if (scenario.name.endsWith("clean")) percent(c.lettersSaved, c.letters) else "-").append('\t')
                        .append("%.1f".format(msPerWord)).append('\n')
                }
            }
        }
        File(outDir, "summary.tsv").writeText(summary.toString())
        tapLog?.close()
    }

    /**
     * Gives the suggestions for single words, to find why a word is corrected or not.
     * [spec] is `locales|text typed before|words`, for example `it,en-US|Oggi vado |ko ny`.
     */
    private fun probe(spec: String): String {
        val (locales, before, words) = spec.split('|')
        val scenario = Scenario(locales.split(','), 0.0, Typist.CLEAN)
        setUp(scenario)
        val random = Random(0)
        return words.split(' ').joinToString("") { word ->
            startField()
            (before + word).forEach { tap(it, scenario, random); handleMessages() }
            val suggestions = inputLogic.mSuggestedWords
            "$before[$word] autocorrect=${suggestions.mWillAutoCorrect}\n" + (0 until suggestions.size()).joinToString("") {
                val info = suggestions.getInfo(it)
                "    ${info.mWord}  score ${info.mScore}  kind ${info.kind}${if (info.isExactMatch) " exact" else ""}  " +
                    "${info.mSourceDict.mDictType}:${info.mSourceDict.mLocale}  frequency ${info.mSourceDict.getFrequency(info.mWord)}\n"
            }
        }
    }

    private fun run(scenario: Scenario, sentences: List<Sentence>, out: File): Map<String, Counts> {
        setUp(scenario)
        val counts = scenario.languages.associateWith { Counts() }
        out.bufferedWriter().use { writer ->
            writer.write("sentence\tword\ttarget\ttyped\tresult\tkind\tin strip\tpredicted\tshown after\n")
            for (sentence in sentences)
                type(scenario, sentence, counts.getValue(sentence.language), writer)
        }
        return counts
    }

    private fun setUp(scenario: Scenario) {
        startField() // the first start gives the keyboard switcher its theme
        // No learning and new dictionaries: the result must not depend on what was typed before.
        facilitator.closeDictionaries()
        val prefs = latinIME.prefs()
        prefs.edit { clear(); putBoolean(Settings.PREF_KEY_USE_PERSONALIZED_DICTS, false) }
        val locales = scenario.locales.map { it.constructLocale() }
        // A dictionary to test replaces the one of the APK, in the way a dictionary that the user adds does.
        for (locale in locales) {
            val installed = File(DictionaryInfoUtils.getCacheDirectoryForLocale(locale, latinIME)!!,
                DictionaryInfoUtils.MAIN_DICT_PREFIX + DictionaryInfoUtils.USER_DICTIONARY_SUFFIX)
            val replacement = System.getenv("TYPING_BENCH_DICTS")?.let { File(it, "main_${locale.toLanguageTag()}.dict") }
            if (replacement?.exists() == true) replacement.copyTo(installed, overwrite = true) else installed.delete()
        }
        val main = SubtypeSettings.getResourceSubtypesForLocale(locales[0]).first()
        SubtypeSettings.addEnabledSubtype(prefs, main)
        prefs.edit { putString(Settings.PREF_SELECTED_SUBTYPE, main.toSettingsSubtype().toPref()) }
        if (locales.size > 1)
            SubtypeUtilsAdditional.setSecondaryLocales(latinIME, main, locales.drop(1))
        val subtype = SubtypeSettings.getSelectedSubtype(prefs)
        latinIME.switchToSubtype(subtype)
        startField()
        facilitator.waitForLoadingMainDictionaries(60, TimeUnit.SECONDS)
        check(facilitator.hasAtLeastOneInitializedMainDictionary()) { "no main dictionary for ${scenario.name}" }
        check(facilitator.mainLocale == locales[0] && facilitator.currentLocale == locales[0]) {
            "${scenario.name} has the dictionary of ${facilitator.mainLocale} and prefers ${facilitator.currentLocale}"
        }
        check(Settings.getValues().mAutoCorrectEnabled && Settings.getValues().mBigramPredictionEnabled)

        val keyboard = buildKeyboard(subtype)
        benchKeyboard = keyboard
        keyDetector.setKeyboard(keyboard, 0f, 0f)
        letterWidth = keyboard.mMostCommonKeyWidth
        keysByCode = keyboard.sortedKeys.filter { it.code > 0 }.associateBy { it.code }
    }

    /** The alphabet keyboard of [subtype] with the key proportions of a phone in portrait. */
    private fun buildKeyboard(subtype: InputMethodSubtype): Keyboard {
        val params = KeyboardLayoutSet.Params()
        fun set(field: String, value: Any) =
            KeyboardLayoutSet.Params::class.java.getDeclaredField(field).apply { isAccessible = true }.set(params, value)
        set("mEditorInfo", EditorInfo().apply { inputType = MESSAGE_FIELD })
        set("mSubtype", RichInputMethodSubtype.get(subtype))
        set("mKeyboardWidth", KEYBOARD_WIDTH)
        set("mKeyboardHeight", KEYBOARD_HEIGHT)
        // the keyboard attributes come from the theme, as on a device
        val themed = ContextThemeWrapper(latinIME, KeyboardTheme.getKeyboardTheme(latinIME).mStyleId)
        val builder = KeyboardBuilder<KeyboardParams>(themed, KeyboardParams(UniqueKeysCache.NO_CACHE))
        builder.load(KeyboardId(KeyboardId.ELEMENT_ALPHABET, params))
        return builder.build()
    }

    private fun startField() {
        clearFakeEditor(MESSAGE_FIELD)
        val editorInfo = EditorInfo().apply { inputType = MESSAGE_FIELD }
        latinIME.mHandler.onStartInput(editorInfo, false)
        latinIME.mHandler.onStartInputView(editorInfo, false)
        handleMessages()
    }

    /** Runs the messages of the keyboard, as a device does between two taps of a slow typist. */
    private fun handleMessages() {
        while (fakeEditorMessages.isNotEmpty() || fakeEditorDelayedMessages.isNotEmpty()) {
            val message = if (fakeEditorMessages.isNotEmpty()) fakeEditorMessages.removeAt(0)
                else fakeEditorDelayedMessages.removeAt(0)
            latinIME.mHandler.handleMessage(message)
        }
    }

    private fun strip() = inputLogic.mSuggestedWords.let { words -> (0 until min(STRIP_SIZE, words.size())).map { words.getWord(it) } }

    private fun type(scenario: Scenario, sentence: Sentence, counts: Counts, out: java.io.Writer) {
        startField()
        val target = sentence.text
        val aim = when (scenario.typist) {
            Typist.CLEAN, Typist.SLOPPY -> target
            Typist.LAZY -> lazy(target)
            Typist.LOWERCASE -> target.lowercase()
        }
        val targetWords = target.split(' ')
        val random = Random(sentence.id * 1000L + (scenario.sigma * 1000).roundToInt())
        val typed = StringBuilder()
        val inStrip = BooleanArray(targetWords.size)
        val predicted = arrayOfNulls<Boolean>(targetWords.size)
        val shownAfter = IntArray(targetWords.size) { -1 }
        var word = 0
        var lettersInWord = 0
        var wordStart = 0
        var position = 0
        while (position < aim.length) {
            val char = aim[position++]
            val bare = bare(targetWords[word])
            if (!isWordChar(char) && lettersInWord > 0) {
                inStrip[word] = bare in strip()
                lettersInWord = 0
            }
            // The sloppy typist misses a tap, taps twice, or taps two letters in the wrong sequence.
            val slip = if (scenario.typist == Typist.SLOPPY) random.nextDouble() else 1.0
            val taps = when {
                slip < MISSED -> ""
                slip < MISSED + DOUBLED -> "$char$char"
                slip < MISSED + DOUBLED + SWAPPED && char.isLetter() && aim.getOrNull(position)?.isLetter() == true ->
                    "${aim[position++]}$char"
                else -> char.toString()
            }
            for (tapped in taps) {
                val code = tap(tapped, scenario, random)
                tapLog?.write("${scenario.name}\t${sentence.id}\t$lastTapX\t$lastTapY\t$code\n")
                typed.appendCodePoint(code)
                handleMessages()
            }
            when {
                char == ' ' -> {
                    word++
                    wordStart = typed.length
                    predicted[word] = bare(targetWords[word]) in strip()
                }
                isWordChar(char) -> {
                    lettersInWord++
                    // Letters that a tap on the strip can save. Only for typing with no error.
                    if (shownAfter[word] < 0 && bare.startsWith(typed.substring(wordStart)) && bare in strip())
                        shownAfter[word] = lettersInWord
                }
            }
        }
        latinIME.mHandler.onFinishInputView(true)
        latinIME.mHandler.onFinishInput()
        handleMessages()
        ShadowLog.clear() // Robolectric keeps each log line of the keyboard

        val resultWords = fakeEditorText.split(' ').filter { it.isNotEmpty() }
        val typedWords = typed.split(' ').filter { it.isNotEmpty() }
        counts.words += targetWords.size
        if (resultWords.size != targetWords.size) {
            // The word limits moved. Count the errors, but there is no result for each word.
            counts.errors += distance(targetWords, resultWords)
            counts.kinds[KINDS.indexOf("misaligned")] += targetWords.size
            out.write("${sentence.id}\t-\t$target\t$typed\t$fakeEditorText\tmisaligned\t-\t-\t-\n")
            return
        }
        // A tap error on the space bar moves the limits of the typed words. Then the typed word
        // has no known position, and the check is only that the word is in the typed text.
        val aligned = typedWords.size == targetWords.size
        for (i in targetWords.indices) {
            val typedWord = typedWords.getOrNull(i).takeIf { aligned }
            val right = resultWords[i] == targetWords[i]
            val typedRight = if (aligned) typedWord == targetWords[i] else targetWords[i] in typedWords
            val kept = if (aligned) resultWords[i] == typedWord else resultWords[i] in typedWords
            val kind = when {
                typedRight -> if (right) "ok" else "harmed"
                right -> "fixed"
                kept -> "not fixed"
                else -> "wrong fix"
            }
            counts.kinds[KINDS.indexOf(kind)]++
            if (!right) {
                counts.errors++
                if (inStrip[i]) counts.wrongButInStrip++
            }
            predicted[i]?.let {
                counts.predictable++
                if (it) counts.predicted++
            }
            val letters = bare(targetWords[i]).length
            counts.letters += letters
            if (shownAfter[i] in 0 until letters) counts.lettersSaved += letters - shownAfter[i]
            out.write("${sentence.id}\t$i\t${targetWords[i]}\t${typedWord ?: "-"}\t${resultWords[i]}\t$kind\t" +
                "${if (inStrip[i]) 1 else 0}\t${predicted[i]?.let { if (it) 1 else 0 } ?: "-"}\t${shownAfter[i]}\n")
        }
    }

    /**
     * One tap aimed at the key of [char]. Returns the code point that the keyboard got.
     * A character that is not on the alphabet keyboard comes from a popup, with no coordinates.
     */
    private fun tap(char: Char, scenario: Scenario, random: Random): Int {
        val sigma = scenario.sigma
        val autoShifted = latinIME.currentAutoCapsState != Constants.TextUtils.CAP_MODE_OFF
        val shifted = when {
            // This typist does not touch the shift key, and gets a capital from an automatic shift.
            scenario.typist == Typist.LOWERCASE -> autoShifted && char.isLetter()
            // An automatic shift before a small letter: the typist turns the shift off.
            else -> char.isUpperCase() || (autoShifted && !char.isLowerCase())
        }
        benchShiftMode = when {
            !shifted -> WordComposer.CAPS_MODE_OFF
            autoShifted -> WordComposer.CAPS_MODE_AUTO_SHIFTED
            else -> WordComposer.CAPS_MODE_MANUAL_SHIFTED
        }
        val key = keysByCode[char.lowercaseChar().code]
        if (key == null) {
            lastTapX = Constants.NOT_A_COORDINATE
            lastTapY = Constants.NOT_A_COORDINATE
            val code = if (shifted) char.uppercaseChar().code else char.code
            latinIME.onEvent(Event.createSoftwareKeypressEvent(code, 0, Constants.NOT_A_COORDINATE, Constants.NOT_A_COORDINATE, false))
            return code
        }
        var x = key.x + key.width / 2
        var y = key.y + key.height / 2
        var hit: Key = key
        if (sigma > 0) {
            // A tap on a function key is not a typing error that correction can repair: tap again.
            for (attempt in 0 until 10) {
                val tapX = x + (random.nextGaussian() * sigma * letterWidth).roundToInt()
                val tapY = y + (random.nextGaussian() * sigma * letterWidth).roundToInt()
                val tapped = keyDetector.detectHitKey(tapX, tapY)
                if (tapped != null && tapped.code >= Constants.CODE_SPACE) {
                    x = tapX
                    y = tapY
                    hit = tapped
                    break
                }
            }
        }
        val code = if (shifted) Character.toUpperCase(hit.code) else hit.code
        lastTapX = x
        lastTapY = y
        latinIME.onEvent(Event.createSoftwareKeypressEvent(code, 0, x, y, false))
        return code
    }

    private fun lazy(text: String) =
        Normalizer.normalize(text, Normalizer.Form.NFD).filterNot { it == '\'' || Character.getType(it) == Character.NON_SPACING_MARK.toInt() }

    private fun isWordChar(char: Char) = char.isLetter() || char == '\''

    /** The word with no punctuation after it. */
    private fun bare(word: String) = word.trimEnd(',', '.', '?', '!')

    /** Edit distance in words. */
    private fun distance(a: List<String>, b: List<String>): Int {
        var row = IntArray(b.size + 1) { it }
        for (i in a.indices) {
            val next = IntArray(b.size + 1)
            next[0] = i + 1
            for (j in b.indices)
                next[j + 1] = minOf(row[j] + if (a[i] == b[j]) 0 else 1, row[j + 1] + 1, next[j] + 1)
            row = next
        }
        return row[b.size]
    }

    companion object {
        private val KINDS = listOf("ok", "harmed", "fixed", "not fixed", "wrong fix", "misaligned")
        private const val STRIP_SIZE = 3
        // Slips of the sloppy typist, for each character. Estimates: about a third of all typing
        // errors are missed letters, and doubled and swapped letters are less frequent.
        private const val MISSED = 0.008
        private const val DOUBLED = 0.004
        private const val SWAPPED = 0.0015
        // 10 keys of 108 x 166 px in a row, as on a 1080 px wide phone
        private const val KEYBOARD_WIDTH = 1080
        private const val KEYBOARD_HEIGHT = 664
        // the text field of a messaging app
        private const val MESSAGE_FIELD = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
    }
}

private var benchKeyboard: Keyboard? = null
private var benchShiftMode = WordComposer.CAPS_MODE_OFF
// One mock that keeps no list of its calls: the benchmark makes millions of calls.
private val benchKeyboardView by lazy { Mockito.mock(MainKeyboardView::class.java, Mockito.withSettings().stubOnly()) }

/** No keyboard view. The keyboard and its shift state come from the benchmark. */
@Implements(KeyboardSwitcher::class)
class BenchKeyboardSwitcher {
    @Implementation
    fun getMainKeyboardView(): MainKeyboardView = benchKeyboardView
    @Implementation
    fun setKeyboard(keyboardId: Int, toggleState: KeyboardSwitcher.KeyboardSwitchState) = Unit
    @Implementation
    fun setOneHandedModeEnabled(enabled: Boolean) = Unit
    @Implementation
    fun getCurrentKeyboardScript() = ScriptUtils.SCRIPT_LATIN
    @Implementation
    fun getKeyboard() = benchKeyboard
    @Implementation
    fun getKeyboardShiftMode() = benchShiftMode
}

/**
 * Messages to the keyboard service wait for the benchmark, which runs them after each tap.
 * Messages to the suggestion worker run immediately on the same thread. Other messages are dropped.
 */
@Implements(Handler::class)
class BenchHandler {
    @RealObject
    private lateinit var handler: Handler

    @Implementation
    fun sendMessage(message: Message) = sendMessageDelayed(message, 0)

    @Implementation
    fun sendMessageDelayed(message: Message, delay: Long): Boolean {
        when {
            handler is LatinIME.UIHandler -> (if (delay == 0L) fakeEditorMessages else fakeEditorDelayedMessages).add(message)
            handler.looper.thread.name == "InputLogicHandler" -> handler.dispatchMessage(message)
        }
        return true
    }
}
