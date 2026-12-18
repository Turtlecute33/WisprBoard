// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import kotlin.test.Test
import kotlin.test.assertEquals

/** Frequencies are Italian, English, as measured in the bundled dictionaries. */
class LanguageOfWordTest {
    @Test fun `word of one language only`() {
        assertEquals(listOf(true, false), belongsToLanguages(listOf(239, -1))) // il
        assertEquals(listOf(false, true), belongsToLanguages(listOf(-1, 171))) // you
    }

    @Test fun `word that is much rarer in the other dictionary belongs to one language`() {
        assertEquals(listOf(true, false), belongsToLanguages(listOf(222, 155))) // non
        assertEquals(listOf(true, false), belongsToLanguages(listOf(226, 93))) // con
        assertEquals(listOf(true, false), belongsToLanguages(listOf(183, 77))) // mi
        assertEquals(listOf(false, true), belongsToLanguages(listOf(104, 169))) // made
    }

    @Test fun `word with similar frequencies belongs to the two languages`() {
        assertEquals(listOf(true, true), belongsToLanguages(listOf(208, 160))) // come
        assertEquals(listOf(true, true), belongsToLanguages(listOf(236, 210))) // in
        assertEquals(listOf(true, true), belongsToLanguages(listOf(110, 141))) // meeting
        assertEquals(listOf(true, true), belongsToLanguages(listOf(152, 160))) // no
        assertEquals(listOf(true, true), belongsToLanguages(listOf(87, 149))) // office
    }

    @Test fun `unknown word belongs to no language`() {
        assertEquals(listOf(false, false), belongsToLanguages(listOf(-1, -1)))
    }
}
