// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

private const val SAMPLE_RATE = 16_000
private const val WAV_HEADER_BYTES = 44

/** The longest piece of audio in one decode. The memory of the encoder grows with the square of the length. */
private const val MAX_CHUNK_SECONDS = 30
/** The cut between two pieces goes to the quietest moment of the last seconds of a piece. */
private const val CUT_SEARCH_SECONDS = 8

/** The samples of a 16-bit little-endian PCM buffer, as numbers from -1 to 1. */
internal fun pcm16ToFloat(pcm: ByteArray, offset: Int = 0): FloatArray {
    if (offset >= pcm.size) return FloatArray(0)
    val shorts = ByteBuffer.wrap(pcm, offset, (pcm.size - offset) and 1.inv())
        .order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    return FloatArray(shorts.remaining()) { shorts.get(it) / 32768f }
}

/**
 * The end index of each piece of [samples]. A clip of not more than [maxSeconds] (plus one second)
 * is one piece. A longer clip gets a cut at the quietest tenth of a second in the last
 * [searchSeconds] of each piece, which is usually a pause between words.
 */
internal fun chunkEnds(
    samples: FloatArray,
    sampleRate: Int = SAMPLE_RATE,
    maxSeconds: Int = MAX_CHUNK_SECONDS,
    searchSeconds: Int = CUT_SEARCH_SECONDS,
): List<Int> {
    val max = maxSeconds * sampleRate
    val frame = sampleRate / 10
    val ends = ArrayList<Int>()
    var start = 0
    while (samples.size - start > max + sampleRate) {
        val windowEnd = start + max
        var cut = windowEnd
        var lowest = Float.MAX_VALUE
        var frameStart = windowEnd - searchSeconds * sampleRate
        while (frameStart + frame <= windowEnd) {
            var energy = 0f
            for (i in frameStart until frameStart + frame) energy += samples[i] * samples[i]
            // The last of equal frames: longer pieces, so fewer cuts.
            if (energy <= lowest) {
                lowest = energy
                cut = frameStart + frame / 2
            }
            frameStart += frame
        }
        ends.add(cut)
        start = cut
    }
    ends.add(samples.size)
    return ends
}

/** The most dictionary words in one search, and the most characters in one word. */
private const val MAX_DICTIONARY_WORDS = 200
private const val MAX_DICTIONARY_WORD_LENGTH = 60
private const val WORD_START = '\u2581'

/**
 * The characters that the model can write: each one is a token of its own in `tokens.txt`
 * (a line is the token, a space and the token number).
 */
internal fun modelCharacters(tokensText: String): Set<Int> = tokensText.lineSequence()
    .map { it.substringBeforeLast(' ').removePrefix(WORD_START.toString()) }
    .filter { it.isNotEmpty() && it.codePointCount(0, it.length) == 1 }
    .map { it.codePointAt(0) }
    .toSet()

/**
 * The dictionary words that the search can use. One word that the model cannot write makes the
 * runtime drop all words, so such a word stays out. '/' divides the words and a word that starts
 * with ':' is a score for the runtime, so these characters are not part of a word.
 */
internal fun usableDictionaryWords(words: List<String>, modelCharacters: Set<Int>): List<String> = words.asSequence()
    .map { word -> word.replace('/', ' ').split(' ', '\t').map { it.trimStart(':') }.filter { it.isNotEmpty() }.joinToString(" ") }
    .filter { word ->
        word.isNotEmpty() && word.length <= MAX_DICTIONARY_WORD_LENGTH &&
            allCodePoints(word) { it == ' '.code || it in modelCharacters }
    }
    .distinct()
    .take(MAX_DICTIONARY_WORDS)
    .toList()

/** `String.codePoints()` needs API 24, and the minimum of the app is 21. */
private inline fun allCodePoints(text: String, test: (Int) -> Boolean): Boolean {
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        if (!test(codePoint)) return false
        index += Character.charCount(codePoint)
    }
    return true
}

/** True for a phone that can run the model: a 64-bit ARM processor is the first ABI. */
internal fun isParakeetAbi(abis: Array<String>): Boolean = abis.firstOrNull() == "arm64-v8a"

/**
 * Speech recognition on the phone with the Parakeet TDT 0.6B v3 model and the sherpa-onnx runtime.
 * No network: the input is a recorded clip, the output is text.
 *
 * The loaded model uses about 1.2 GB of memory (estimate, measured on an emulator), so it loads
 * when a recording starts and it is released when the keyboard did not use it for 2 minutes.
 */
object ParakeetEngine {
    /** Android reports less than the nominal size. This value accepts a phone with 6 GB, not one with 4 GB. */
    private const val MIN_RAM_BYTES = 5_000_000_000L
    private const val RELEASE_AFTER_TRANSCRIPTION_MS = 2 * 60_000L
    /** A recording can be 5 minutes long. The model must stay for the transcription after it. */
    private const val RELEASE_AFTER_WARM_UP_MS = 7 * 60_000L

    /** How much the search prefers a dictionary word. The default of the runtime is 1.5. */
    private const val DICTIONARY_SCORE = 1.5f

    private val lock = ReentrantLock()
    private var recognizer: OfflineRecognizer? = null
    /** True when [recognizer] uses the search that can prefer dictionary words. It is slower. */
    private var recognizerUsesDictionary = false
    private var modelCharacters: Set<Int>? = null
    private val handler = Handler(Looper.getMainLooper())
    private val releaseLater = Runnable { thread(name = "ParakeetRelease") { release() } }

    /** The runtime is in the APK for 64-bit ARM only, and the model needs a phone with 6 GB of memory. */
    fun isSupported(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isParakeetAbi(Build.SUPPORTED_ABIS)) return false
        val info = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(info) ?: return false
        return info.totalMem >= MIN_RAM_BYTES
    }

    /**
     * Loads the model, so that it is ready when the recording stops. Slow: not for the main thread.
     * [dictionary] is the word list of the user: it selects the search that the model loads with.
     */
    fun warmUp(context: Context, dictionary: List<String> = emptyList()) {
        runCatching { lock.withLock { load(context, hotwords(context, dictionary).isNotEmpty()) } }
        releaseAfter(RELEASE_AFTER_WARM_UP_MS)
    }

    /**
     * The text of the 16 kHz mono 16-bit WAV file [wav]. Slow: not for the main thread.
     * The recognizer prefers the words of [dictionary] (names, brands, technical words), and
     * [applyDictionarySpelling] then writes them as the user wrote them.
     * @throws InterruptedException when the thread got an interrupt between two pieces of the clip
     */
    fun transcribe(context: Context, wav: File, dictionary: List<String> = emptyList()): String = try {
        handler.removeCallbacks(releaseLater)
        lock.withLock {
            val hotwords = hotwords(context, dictionary)
            val recognizer = load(context, hotwords.isNotEmpty())
            val samples = pcm16ToFloat(wav.readBytes(), WAV_HEADER_BYTES)
            var start = 0
            val texts = chunkEnds(samples).map { end ->
                if (Thread.interrupted()) throw InterruptedException()
                val chunk = samples.copyOfRange(start, end)
                start = end
                // Less than a tenth of a second has no word, and the encoder needs some frames.
                if (chunk.size < SAMPLE_RATE / 10) return@map ""
                val stream = if (hotwords.isEmpty()) recognizer.createStream() else recognizer.createStream(hotwords)
                try {
                    stream.acceptWaveform(chunk, SAMPLE_RATE)
                    recognizer.decode(stream)
                    recognizer.getResult(stream).text
                } finally {
                    stream.release()
                }
            }
            applyDictionarySpelling(joinSegments(texts), dictionary.take(MAX_DICTIONARY_WORDS))
        }
    } finally {
        releaseAfter(RELEASE_AFTER_TRANSCRIPTION_MS)
    }

    /** Frees the memory of the model. Waits for a transcription that runs. */
    fun release() {
        handler.removeCallbacks(releaseLater)
        lock.withLock {
            recognizer?.release()
            recognizer = null
        }
    }

    /** Frees the memory of the model if no transcription runs. For a memory warning of the system. */
    fun releaseIfIdle() {
        if (recognizer == null || !lock.tryLock()) return
        try {
            recognizer?.release()
            recognizer = null
        } finally {
            lock.unlock()
        }
    }

    private fun releaseAfter(delayMs: Long) {
        handler.removeCallbacks(releaseLater)
        handler.postDelayed(releaseLater, delayMs)
    }

    /** The words of [dictionary] that the model can write, in the format of the runtime ('/' between words). */
    private fun hotwords(context: Context, dictionary: List<String>): String {
        if (dictionary.isEmpty() || !ParakeetModel.isInstalled(context)) return ""
        val characters = modelCharacters
            ?: modelCharacters(ParakeetModel.file(context, "tokens.txt").readText()).also { modelCharacters = it }
        return usableDictionaryWords(dictionary, characters).joinToString("/")
    }

    /**
     * Call with [lock] held. The files have the published SHA-256: see [ParakeetModel].
     * With [useDictionary], the model loads with the beam search, which can prefer words. Without
     * it, the model loads with the faster greedy search. A change of the search loads the model again.
     */
    private fun load(context: Context, useDictionary: Boolean): OfflineRecognizer {
        recognizer?.let {
            if (recognizerUsesDictionary == useDictionary) return it
            it.release()
            recognizer = null
        }
        check(ParakeetModel.isInstalled(context))
        fun path(name: String) = ParakeetModel.file(context, name).absolutePath
        recognizerUsesDictionary = useDictionary
        val config = OfflineRecognizerConfig(
            decodingMethod = if (useDictionary) "modified_beam_search" else "greedy_search",
            hotwordsScore = DICTIONARY_SCORE,
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = path("encoder.int8.onnx"),
                    decoder = path("decoder.int8.onnx"),
                    joiner = path("joiner.int8.onnx"),
                ),
                tokens = path("tokens.txt"),
                modelType = "nemo_transducer",
                // The runtime refuses the "bpe" unit without this file, also for the greedy search.
                modelingUnit = "bpe",
                bpeVocab = path("bpe.vocab"),
                numThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
            ),
        )
        return OfflineRecognizer(config = config).also { recognizer = it }
    }
}
