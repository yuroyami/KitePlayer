package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals

internal actual val followsTheStandard: Boolean get() = true

/** The tables that every platform but the web reads the East Asian encodings with. */
class EastAsianTablesTest {

    @Test
    fun everyTableExpandsToWhatTheGeneratorWrote() {
        // The generator counted the entries and summed the table it packed. The same numbers here
        // mean this target's expansion reproduced every pointer of it.
        fun check(name: String, table: IntArray, size: Int, entries: Int, checksum: Int) {
            assertEquals(size, table.size, "$name size")
            assertEquals(entries, table.count { it != 0 }, "$name entries")
            var sum = 0
            for (entry in table) sum = (sum * 31 + entry) and 0x7FFFFFFF
            assertEquals(checksum, sum, "$name checksum")
        }
        check("jis0208", jis0208, JIS0208_SIZE, JIS0208_ENTRIES, JIS0208_CHECKSUM)
        check("jis0212", jis0212, JIS0212_SIZE, JIS0212_ENTRIES, JIS0212_CHECKSUM)
        check("gb18030", gb18030, GB18030_SIZE, GB18030_ENTRIES, GB18030_CHECKSUM)
        check("big5", big5, BIG5_SIZE, BIG5_ENTRIES, BIG5_CHECKSUM)
        check("euc-kr", eucKr, EUC_KR_SIZE, EUC_KR_ENTRIES, EUC_KR_CHECKSUM)
    }
}
