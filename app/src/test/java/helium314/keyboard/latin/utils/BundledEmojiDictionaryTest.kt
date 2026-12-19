// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.utils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import helium314.keyboard.latin.common.LocaleUtils.constructLocale
import helium314.keyboard.latin.dictionary.Dictionary
import helium314.keyboard.latin.dictionary.DictionaryFactory
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The APK has emoji dictionaries, so emoji suggestions and the emoji search work with no download. */
@RunWith(RobolectricTestRunner::class)
class BundledEmojiDictionaryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun emojiDict(languageTag: String) =
        DictionaryInfoUtils.getCachedDictForLocaleAndType(languageTag.constructLocale(), Dictionary.TYPE_EMOJI, context)

    @Test fun `English and Italian have an emoji dictionary from the APK`() {
        for (tag in listOf("en-US", "en-GB", "it")) {
            val file = emojiDict(tag)
            assertEquals("emoji.dict", file?.name, tag)
            assertTrue(file!!.length() > 100_000, tag)
        }
        assertNull(emojiDict("de"))
        assertEquals(
            listOf("en-US", "it").map { it.constructLocale() }.toSet(),
            listOf("en-US", "it", "de").map { it.constructLocale() }.filter { emojiDict(it.toLanguageTag()) != null }.toSet()
        )
    }

    @Test fun `an emoji dictionary from the user is used first`() {
        val fromApk = emojiDict("it")!!
        val fromUser = File(fromApk.parentFile, "emoji_user.dict").apply { writeBytes(fromApk.readBytes()) }
        assertEquals(fromUser, emojiDict("it"))
        fromUser.delete()
    }

    @Test fun `the suggestions use the emoji dictionary only when emoji suggestions are on`() {
        val locale = "it".constructLocale()
        fun emojiDicts(useEmojiDict: Boolean) = DictionaryFactory.getAvailableDictsForLocale(locale, context, useEmojiDict)
            .let { (cached, assets) -> cached.map { it.name } + assets }
            .filter { DictionaryInfoUtils.getDictionaryType(it) == Dictionary.TYPE_EMOJI }
        // not copied from the APK: the name in the assets
        assertEquals(listOf("emoji_it.dict"), emojiDicts(true))
        assertEquals(emptyList(), emojiDicts(false))
        // copied from the APK
        emojiDict("it")
        assertEquals(listOf("emoji.dict"), emojiDicts(true))
        assertEquals(emptyList(), emojiDicts(false))
    }
}
