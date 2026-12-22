// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import java.util.Locale

/** A word of the transcript: letters and digits, with an apostrophe part ("don't"). */
private val WORD_REGEX = Regex("[\\p{L}\\p{N}]+(?:['’][\\p{L}]+)*")
/** A dictionary word of less than this length is too near to common words ("IT", "on"). */
private const val MIN_KEY_LENGTH = 3
/** A dictionary word of less than this length gets no near match: one letter is too much of it. */
private const val MIN_NEAR_KEY_LENGTH = 5
/** From this length, two letters can be different. Below it, one letter. */
private const val LONG_KEY_LENGTH = 8
/** A near match is for a name that the model wrote as one word or as two words. */
private const val MAX_NEAR_SPAN = 2

private class DictionaryWord(val spelling: String, val key: String, val wordCount: Int)

/** The letters and digits of [text] in lower case: "BTC-Pay" and "btc pay" give "btcpay". */
private fun spellingKey(text: String): String =
    text.filter { it.isLetterOrDigit() }.lowercase(Locale.ROOT)

/**
 * Writes the dictionary words of the user in the transcript as the user wrote them.
 *
 * The recognizer prefers the dictionary words, but it cannot write a spelling that is far from
 * the sound ("WisprBoard" comes as "Whisperboard"). So after the recognition:
 * - Words that are the dictionary word when case, spaces and hyphens are ignored get its spelling
 *   ("BTC Pay" to "BTCPay", "bitcoin" to "Bitcoin").
 * - A name that is almost the dictionary word gets its spelling ("Whisperboard" to "WisprBoard").
 *   Almost: the same first letter and one different letter, or two for a word of 8 letters or
 *   more. A name: the model wrote it with a capital letter in the middle of a sentence. A common
 *   word in lower case ("clause" with "Claude" in the dictionary) does not change.
 */
internal fun applyDictionarySpelling(text: String, dictionary: List<String>): String {
    val words = dictionary.mapNotNull { spelling ->
        val key = spellingKey(spelling)
        if (key.length < MIN_KEY_LENGTH) null else DictionaryWord(spelling, key, WORD_REGEX.findAll(spelling).count())
    }
    if (words.isEmpty()) return text
    val tokens = WORD_REGEX.findAll(text).toList()
    // One token more than the words of the longest entry: the model can write a name in two parts.
    val longestSpan = words.maxOf { it.wordCount } + 1
    val result = StringBuilder(text.length)
    var copiedTo = 0
    var index = 0
    while (index < tokens.size) {
        val match = matchAt(text, tokens, index, words, longestSpan)
        if (match == null) {
            index++
            continue
        }
        val (spanLength, word) = match
        val start = tokens[index].range.first
        val end = tokens[index + spanLength - 1].range.last + 1
        result.append(text, copiedTo, start).append(word.spelling)
        copiedTo = end
        index += spanLength
    }
    return result.append(text, copiedTo, text.length).toString()
}

/** The longest run of tokens from [index] that is a dictionary word, as (token count, word). */
private fun matchAt(
    text: String,
    tokens: List<MatchResult>,
    index: Int,
    words: List<DictionaryWord>,
    longestSpan: Int,
): Pair<Int, DictionaryWord>? {
    // Tokens with only spaces or hyphens between them can be one dictionary word.
    var maxSpan = 1
    while (index + maxSpan < tokens.size && maxSpan < longestSpan &&
        text.substring(tokens[index + maxSpan - 1].range.last + 1, tokens[index + maxSpan].range.first).all { it == ' ' || it == '-' }
    ) maxSpan++
    val isName = !startsSentence(text, tokens, index)
    for (spanLength in maxSpan downTo 1) {
        val span = tokens.subList(index, index + spanLength)
        val spanText = text.substring(span.first().range.first, span.last().range.last + 1)
        val key = spellingKey(spanText)
        words.firstOrNull { it.key == key }?.let { return if (it.spelling == spanText) null else spanLength to it }
        if (spanLength > MAX_NEAR_SPAN || !isName || span.any { !it.value[0].isUpperCase() }) continue
        words.firstOrNull { isNearMatch(key, it.key) }?.let { return spanLength to it }
    }
    return null
}

/** True for the first word of the text and for a word after the end of a sentence or a line. */
private fun startsSentence(text: String, tokens: List<MatchResult>, index: Int): Boolean {
    if (index == 0) return true
    return text.substring(tokens[index - 1].range.last + 1, tokens[index].range.first).any { it in ".!?…:\n" }
}

internal fun isNearMatch(key: String, dictionaryKey: String): Boolean {
    if (dictionaryKey.length < MIN_NEAR_KEY_LENGTH || key.isEmpty() || key[0] != dictionaryKey[0]) return false
    val limit = if (dictionaryKey.length >= LONG_KEY_LENGTH) 2 else 1
    return editDistance(key, dictionaryKey, limit) <= limit
}

/** The Levenshtein distance of [a] and [b], or a number above [limit] when it is more than [limit]. */
internal fun editDistance(a: String, b: String, limit: Int): Int {
    if (kotlin.math.abs(a.length - b.length) > limit) return limit + 1
    var previous = IntArray(b.length + 1) { it }
    var current = IntArray(b.length + 1)
    for (i in 1..a.length) {
        current[0] = i
        var rowMin = i
        for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            rowMin = minOf(rowMin, current[j])
        }
        if (rowMin > limit) return limit + 1
        previous = current.also { current = previous }
    }
    return previous[b.length]
}
