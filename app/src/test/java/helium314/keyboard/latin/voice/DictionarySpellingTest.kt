// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DictionarySpellingTest {
    private val dictionary = listOf("WisprBoard", "BTCPay", "Turtlecute", "Braiins")

    private fun spell(text: String, words: List<String> = dictionary) = applyDictionarySpelling(text, words)

    @Test
    fun theTextOfTheModelGetsTheSpellingOfTheUser() {
        // The text that the model gave for the test clip, with and without the search of the dictionary.
        assertEquals(
            "I installed WisprBoard on my Pixel, then I paid the invoice with BTCPay, and I sent the report to Turtlecute and to the Braiins team in Prague.",
            spell("I installed Whisperboard on my Pixel, then I paid the invoice with BTC Pay, and I sent the report to Turtlecute and to the Brains team in Prague.")
        )
    }

    @Test
    fun wordsThatAreTheEntryWithoutCaseSpacesAndHyphensGetItsSpelling() {
        assertEquals("pay with BTCPay now", spell("pay with BTC Pay now"))
        assertEquals("pay with BTCPay now", spell("pay with btc-pay now"))
        assertEquals("BTCPay is good", spell("btcpay is good"))
        assertEquals("ask Turtlecute.", spell("ask turtle cute."))
        // A correct word stays, and the punctuation and spaces around it stay.
        assertEquals("(BTCPay), WisprBoard!", spell("(BTCPay), WisprBoard!"))
    }

    @Test
    fun wordsWithPunctuationBetweenThemAreNotOneEntry() {
        assertEquals("the price in BTC. Pay now", spell("the price in BTC. Pay now"))
        assertEquals("a turtle, cute and slow", spell("a turtle, cute and slow"))
    }

    @Test
    fun aNameThatIsAlmostTheEntryGetsItsSpelling() {
        assertEquals("I use WisprBoard daily", spell("I use Whisperboard daily"))
        assertEquals("I use WisprBoard daily", spell("I use Whisper Board daily"))
        assertEquals("the Braiins pool", spell("the Brains pool"))
    }

    @Test
    fun aCommonWordInLowerCaseDoesNotChange() {
        assertEquals(
            "The turtle is cute, and my brain hurts today, I whisper on board of the boat.",
            spell("The turtle is cute, and my brain hurts today, I whisper on board of the boat.")
        )
        assertEquals("my brains hurt", spell("my brains hurt"))
        assertEquals("the clause in the contract", spell("the clause in the contract", listOf("Claude")))
    }

    @Test
    fun theFirstWordOfASentenceIsNotANameForANearMatch() {
        // Each sentence starts with a capital letter, so the capital letter tells nothing there.
        assertEquals("Clause 5 is new. Clause 6 is old", spell("Clause 5 is new. Clause 6 is old", listOf("Claude")))
        assertEquals("ok\nBrains are useful", spell("ok\nBrains are useful"))
        // The same word without a difference still gets the spelling of the entry.
        assertEquals("BTCPay works", spell("Btcpay works"))
    }

    @Test
    fun aNearMatchNeedsTheSameFirstLetterAndFewDifferentLetters() {
        assertTrue(isNearMatch("whisperboard", "wisprboard"))
        assertTrue(isNearMatch("brains", "braiins"))
        assertFalse(isNearMatch("trains", "braiins"))
        assertFalse(isNearMatch("bryans", "braiins"))
        assertFalse(isNearMatch("turtleqt", "turtlecute"))
        // A short entry gets no near match.
        assertFalse(isNearMatch("cart", "card"))
        assertEquals("the Cart is full", spell("the Cart is full", listOf("Card")))
    }

    @Test
    fun aVeryShortEntryIsNotUsed() {
        assertEquals("it is on", spell("it is on", listOf("IT", "ON")))
        assertEquals("send BTC", spell("send btc", listOf("BTC")))
    }

    @Test
    fun anEntryOfMoreWordsIsOneSpelling() {
        assertEquals("the Lightning Network is fast", spell("the lightning network is fast", listOf("Lightning Network")))
        assertEquals("the Lightning Network is fast", spell("the lightning-network is fast", listOf("Lightning Network")))
    }

    @Test
    fun noDictionaryAndNoTextGiveTheSameText() {
        assertEquals("some text", spell("some text", emptyList()))
        assertEquals("", spell(""))
        assertEquals("...", spell("..."))
    }

    @Test
    fun editDistanceStopsAtTheLimit() {
        assertEquals(0, editDistance("abc", "abc", 2))
        assertEquals(1, editDistance("abc", "abd", 2))
        assertEquals(2, editDistance("whisperboard", "wisprboard", 2))
        assertTrue(editDistance("abcdef", "uvwxyz", 2) > 2)
        assertTrue(editDistance("a", "abcdef", 2) > 2)
    }

    @Test
    fun onlyWordsThatTheModelCanWriteGoIntoTheSearch() {
        val characters = modelCharacters("<unk> 0\n\u2581a 1\nb 2\n\u2581 3\nab 4\nP 5\né 6\n")
        assertEquals(setOf('a'.code, 'b'.code, 'P'.code, 'é'.code), characters)
        // A word that the model cannot write stays out, "P/a" becomes one entry of two parts, and
        // ":a" loses the score mark.
        assertEquals(listOf("ab", "bé a", "P a", "a"), usableDictionaryWords(listOf("ab", "bé a", "abc", "日本", "ab", "P/a", ":a"), characters))
        assertTrue(usableDictionaryWords(listOf("a".repeat(61)), characters).isEmpty())
        assertEquals(200, usableDictionaryWords(List(300) { "a".repeat(it % 50 + 1) + "b".repeat(it / 50) }, characters).size)
    }
}
