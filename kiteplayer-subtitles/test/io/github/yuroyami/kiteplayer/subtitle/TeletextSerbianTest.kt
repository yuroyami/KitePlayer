package io.github.yuroyami.kiteplayer.subtitle

import io.github.yuroyami.kiteplayer.subtitle.TeletextUnits.boxed
import io.github.yuroyami.kiteplayer.subtitle.TeletextUnits.header
import io.github.yuroyami.kiteplayer.subtitle.TeletextUnits.pageSets
import io.github.yuroyami.kiteplayer.subtitle.TeletextUnits.payload
import io.github.yuroyami.kiteplayer.subtitle.TeletextUnits.row
import kotlin.test.Test
import kotlin.test.assertEquals

/** The South Slavic letters of a page whose broadcaster names no region (#1361). */
class TeletextSerbianTest {

    private val page = 0x888

    private fun read(language: String, option: Int, typed: String, vararg more: ByteArray): String =
        TeletextPageReader(page, language).read(payload(listOf(header(page, option = option)) + more + row(page, 20, *boxed(typed))), 1_000_000)
            .single().plainText

    @Test
    fun serbianReadsTheSouthSlavicLettersAsCroatianDoes() {
        for (language in listOf("hrv", "scr", "srp", "scc", "sr", "cnr", "mne", "sr-Latn")) {
            assertEquals("čćžđšČĆŽĐŠ", read(language, 5, "`{|}~@[\\]^"), language)
        }
    }

    /** Option 0 names no set in the region of Latin letters, and the Cyrillic one in the next. */
    @Test
    fun serbianWithOptionZeroIsCyrillic() {
        for (language in listOf("srp", "scc", "sr", "cnr", "mne")) assertEquals("ДОБРО", read(language, 0, "DOBRO"), language)
        assertEquals("DOBRO", read("hrv", 0, "DOBRO"), "Croatian has no Cyrillic pages")
    }

    @Test
    fun aPageThatNamesItsRegionIsBelieved() {
        assertEquals("DOBRO", read("srp", 0, "DOBRO", pageSets(page, 0x00)))
    }
}
