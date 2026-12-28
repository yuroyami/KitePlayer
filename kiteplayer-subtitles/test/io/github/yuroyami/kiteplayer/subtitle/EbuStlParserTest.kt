package io.github.yuroyami.kiteplayer.subtitle

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The binary subtitles of European broadcasters (#1647). */
class EbuStlParserTest {

    private fun lines(file: ByteArray) = EbuStlParser.parse(file).map { "${it.startMicros / 1000}-${it.endMicros / 1000} ${it.plainText}" }

    private fun text(vararg parts: Any): ByteArray = parts.fold(ByteArray(0)) { all, part ->
        all + if (part is Int) byteArrayOf(part.toByte()) else (part as String).encodeToByteArray()
    }

    @Test
    fun aFileLoadsWithItsTimesFromTheStartOfTheProgramme() {
        val file = file(
            block(1, 0, 8, text("STORY: a film")),
            block(2, 10 * HOUR + 25, 10 * HOUR + 62, text("Hello", 0x8A, 0x8A, "there")),
            block(3, 10 * HOUR + 100, 10 * HOUR + 125, text("Goodbye")),
            start = "10000000",
        )
        assertTrue(EbuStlParser.isEbuStl(file))
        assertEquals(listOf("1000-2480 Hello\nthere", "4000-5000 Goodbye"), lines(file))
    }

    @Test
    fun aStartThatFitsNoSubtitleIsNotTakenOff() {
        val blocks = arrayOf(block(1, 25, 50, text("a")), block(2, 50, 75, text("b")))
        assertEquals(listOf("1000-2000 a", "2000-3000 b"), lines(file(*blocks, start = "10000000")))
        assertEquals(listOf("1000-2000 a", "2000-3000 b"), lines(file(*blocks, start = "        ")))
    }

    @Test
    fun aFileOfThirtyFramesCountsThirty() =
        assertEquals(listOf("500-1000 a"), lines(file(block(1, 15, 30, text("a"), rate = 30), rate = 30)))

    @Test
    fun eachTableOfLettersIsRead() {
        fun read(table: String, vararg codes: Int) = EbuStlParser.parse(file(block(1, 0, 25, text(*codes.toTypedArray())), table = table)).single().plainText
        assertEquals("Çà ñ ß œ ♪ Ş", read("00", 0xCB, 'C'.code, 0xC1, 'a'.code, 0x20, 0xC4, 'n'.code, 0x20, 0xFB, 0x20, 0xFA, 0x20, 0xD5, 0x20, 0xCB, 'S'.code))
        assertEquals("Привет ё", read("01", 0xBF, 0xE0, 0xD8, 0xD2, 0xD5, 0xE2, 0x20, 0xF1))
        assertEquals("\u0645\u0631\u062D\u0628\u0627", read("02", 0xE5, 0xD1, 0xCD, 0xC8, 0xC7))
        assertEquals("Γειά", read("03", 0xC3, 0xE5, 0xE9, 0xDC))
        assertEquals("\u05E9\u05DC\u05D5\u05DD", read("04", 0xF9, 0xEC, 0xE5, 0xED))
        assertEquals("q\u0301 x", read("  ", 0xC2, 'q'.code, 0x20, 'x'.code, 0xC2), "an accent that no letter has, and one with no letter")
    }

    @Test
    fun coloursItalicsAndUnderlineAreRead() {
        val cue = EbuStlParser.parse(
            file(block(1, 0, 25, text(0x0D, 0x0B, 0x0B, 0x03, "yellow", 0x01, "red", 0x0A, 0x0A, 0x8A, 0x80, "slanted", 0x81, 0x82, "under", 0x83))),
        ).single()
        assertEquals("yellow red\nslantedunder", cue.plainText)
        assertEquals(
            listOf(CueStyle(primaryColor = 0xFFFFFF00.toInt()), CueStyle(primaryColor = 0xFFFF0000.toInt()), CueStyle(italic = true), CueStyle(underline = true)),
            cue.spans.map { it.style },
        )
    }

    @Test
    fun placeAndSideAreRead() {
        fun at(row: Int, side: Int) = EbuStlParser.parse(file(block(1, 0, 25, text("x"), row = row, side = side))).single().layout.alignment
        assertEquals(CueAlignment.BottomCenter, at(20, 2))
        assertEquals(CueAlignment.BottomLeft, at(20, 1))
        assertEquals(CueAlignment.TopRight, at(1, 3))
        assertEquals(CueAlignment.MiddleCenter, at(11, 0))
    }

    @Test
    fun aLongTextGoesOverTwoBlocksAndCommentsAreLeftOut() {
        val long = "a".repeat(112)
        val file = file(
            block(1, 0, 25, text(long), part = 0),
            block(1, 0, 25, text("user data"), part = 0xFE),
            block(1, 0, 25, text("b")),
            block(2, 25, 50, text("for the operator"), comment = 1),
            block(3, 50, 75, text("its end is lost"), part = 0),
            block(4, 75, 100, text("c")),
        )
        assertEquals(listOf("0-1000 ${long}b", "2000-3000 its end is lost", "3000-4000 c"), lines(file))
    }

    @Test
    fun aSubtitleThatBuildsUpGrows() {
        val file = file(
            block(1, 0, 100, text("Three"), builds = 1, row = 18),
            block(2, 25, 100, text("two"), builds = 2, row = 18),
            block(3, 50, 100, text("one"), builds = 3, row = 20),
            block(4, 100, 125, text("Go")),
        )
        assertEquals(listOf("0-1000 Three", "1000-2000 Three two", "2000-4000 Three two\none", "4000-5000 Go"), lines(file))
    }

    @Test
    fun aDamagedFileNeverThrows() {
        assertFalse(EbuStlParser.isEbuStl(ByteArray(2000)))
        assertFalse(EbuStlParser.isEbuStl("850STL25.01".encodeToByteArray()))
        assertEquals(emptyList(), EbuStlParser.parse(ByteArray(10)))
        val whole = file(block(1, 0, 25, text("a"), builds = 1), block(2, 25, 50, text(0xC2, "b", 0x8A, "c"), builds = 3), block(3, 60, 50, text("d")))
        val random = Random(1)
        repeat(3000) {
            val damaged = whole.copyOf(random.nextInt(whole.size + 1))
            repeat(random.nextInt(20)) { if (damaged.isNotEmpty()) damaged[random.nextInt(damaged.size)] = random.nextInt().toByte() }
            for (cue in EbuStlParser.parse(damaged)) assertTrue(cue.startMicros in 0..<cue.endMicros)
        }
    }

    private companion object {
        const val HOUR = 3600 * 25

        fun file(vararg blocks: ByteArray, rate: Int = 25, table: String = "00", start: String = "00000000"): ByteArray {
            val header = ByteArray(1024) { ' '.code.toByte() }
            "850STL$rate.011$table".encodeToByteArray().copyInto(header)
            "4023".encodeToByteArray().copyInto(header, 251)
            start.encodeToByteArray().copyInto(header, 256)
            return blocks.fold(header) { all, block -> all + block }
        }

        /** One block, with its times in frames. */
        fun block(
            number: Int, start: Int, end: Int, text: ByteArray,
            part: Int = 0xFF, builds: Int = 0, row: Int = 20, side: Int = 2, comment: Int = 0, rate: Int = 25,
        ): ByteArray {
            val out = ByteArray(128) { 0x8F.toByte() }
            fun time(frames: Int) = listOf(frames / rate / 3600, frames / rate / 60 % 60, frames / rate % 60, frames % rate)
            val head = listOf(0, number, 0, part, builds) + time(start) + time(end) + listOf(row, side, comment)
            head.forEachIndexed { at, value -> out[at] = value.toByte() }
            text.copyInto(out, 16)
            return out
        }
    }
}
