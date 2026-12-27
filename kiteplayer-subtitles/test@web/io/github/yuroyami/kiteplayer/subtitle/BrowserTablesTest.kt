@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.subtitle

import kotlin.test.Test
import kotlin.test.assertEquals

internal actual val followsTheStandard: Boolean get() = inBrowser()

private fun inBrowser(): Boolean = js("typeof window !== 'undefined'")

/** The browser reads every code of the East Asian encodings as the tables of the other platforms do (#1923). */
class BrowserTablesTest {

    /**
     * Decodes the code of each pointer of a table, which [code] gives. The size, the count and the sum are the ones
     * that scripts/generate-east-asian-tables.py writes into EastAsianTables.kt, which the web does not compile.
     */
    private fun check(encoding: String, size: Int, entries: Int, checksum: Int, elsewhere: Set<Int> = emptySet(), code: (Int) -> List<Int>) {
        if (!inBrowser()) return
        var count = 0
        var sum = 0
        for (pointer in 0 until size) {
            val bytes = code(pointer)
            val text = EastAsianText.decode(ByteArray(bytes.size) { bytes[it].toByte() }, encoding)!!
            val entry = when {
                pointer in elsewhere || text[0] == '\uFFFD' -> 0
                text[0].isHighSurrogate() -> 0x10000 + ((text[0].code - 0xD800) shl 10) + (text[1].code - 0xDC00)
                else -> text[0].code
            }
            if (entry != 0) count++
            sum = (sum * 31 + entry) and 0x7FFFFFFF
        }
        assertEquals(entries, count, "$encoding entries")
        assertEquals(checksum, sum, "$encoding checksum")
    }

    @Test
    fun shiftJisHasTheSameTable() = check("Shift_JIS", 11104, 7724, 1890296394, elsewhere = (8836..10715).toSet()) { pointer ->
        val lead = pointer / 188
        val trail = pointer % 188
        listOf(lead + if (lead < 0x1F) 0x81 else 0xC1, trail + if (trail < 0x3F) 0x40 else 0x41)
    }

    @Test
    fun eucJpHasTheSameTable() = check("EUC-JP", 7211, 6067, 631393258) { listOf(0x8F, 0xA1 + it / 94, 0xA1 + it % 94) }

    @Test
    fun gbkHasTheSameTable() = check("GBK", 23940, 23940, 1453256724) { pointer ->
        val trail = pointer % 190
        listOf(0x81 + pointer / 190, trail + if (trail < 0x3F) 0x40 else 0x41)
    }

    /** Four codes are a letter and a mark, which the table has no entry for. */
    @Test
    fun big5HasTheSameTable() = check("Big5", 19782, 18590, 1008940420, elsewhere = setOf(1133, 1135, 1164, 1166)) { pointer ->
        val trail = pointer % 157
        listOf(0x81 + pointer / 157, trail + if (trail < 0x3F) 0x40 else 0x62)
    }

    @Test
    fun eucKrHasTheSameTable() = check("EUC-KR", 23750, 17048, 1949789955) { listOf(0x81 + it / 190, 0x41 + it % 190) }
}
