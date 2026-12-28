package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.SubtitleFileReading
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * External subtitle files in the formats the Kotlin readers do not know, read by FFmpeg's own
 * demuxers and decoders through the backend's file parser (#492).
 */
class SubtitleFilesTest {

    private val parser = KiteFFmpegMediaBackend().subtitleFileParser()

    private fun read(text: String, uri: String, bytes: ByteArray = text.encodeToByteArray()): SubtitleFileReading? =
        runBlocking { parser.parseOther(bytes, text, uri) }

    private fun lines(reading: SubtitleFileReading?): List<Pair<Long, String>> =
        assertNotNull(reading, "FFmpeg read nothing").cues.map { it.startMicros to (it as SubtitleCue.Text).plainText }

    @Test
    fun aSamiFileReadsWithItsColour() {
        val sami = """
            <SAMI>
            <HEAD><TITLE>Test</TITLE>
            <STYLE TYPE="text/css"><!--
            P { margin-left:8pt; }
            .KRCC { Name:Korean; lang:ko-KR; SAMIType:CC; }
            --></STYLE></HEAD>
            <BODY>
            <SYNC Start=1000><P Class=KRCC>안녕하세요
            <SYNC Start=2500><P Class=KRCC>&nbsp;
            <SYNC Start=3000><P Class=KRCC><font color="#ff0000">Red line</font>
            <SYNC Start=4000><P Class=KRCC>&nbsp;
            </BODY></SAMI>
        """.trimIndent()
        val reading = read(sami, "/films/film.smi")
        assertEquals("sami", reading?.format)
        assertEquals(listOf(1_000_000L to "안녕하세요", 3_000_000L to "Red line"), lines(reading))
        val red = reading!!.cues[1] as SubtitleCue.Text
        assertEquals(0xFFFF0000.toInt(), red.spans.single { it.text.isNotBlank() }.style.primaryColor, "the font colour was lost")
        assertTrue(reading.cues.first().endMicros in 2_000_000L..2_500_000L, "the first line ended at ${reading.cues.first().endMicros}")
        assertNull(reading.assumedFrameRate)
    }

    @Test
    fun aMicroDvdFileCountsFramesAtTheRateItNames() {
        val reading = read("{1}{1}25.000\n{25}{50}First\n{75}{100}{y:i}Second\n{125}{150}Third\n", "/films/film.sub")
        assertEquals("microdvd", reading?.format)
        assertEquals(listOf(1_000_000L to "First", 3_000_000L to "Second", 5_000_000L to "Third"), lines(reading))
        assertEquals(2_000_000L, reading!!.cues.first().endMicros)
        assertTrue((reading.cues[1] as SubtitleCue.Text).spans.all { it.style.italic }, "the italics were lost")
        assertNull(reading.assumedFrameRate, "a file that names its rate assumed one")
    }

    /**
     * A UTF-16 file reads from the text the engine decoded, whatever FFmpeg makes of its raw bytes
     * (#492). The probe of the raw bytes threw, and the throw ended the whole read.
     */
    @Test
    fun aUtf16MicroDvdFileReadsAsTheUtf8OneDoes() {
        val text = "{1}{1}25.000\n{25}{50}First\n{75}{100}Second\n"
        val expected = listOf(1_000_000L to "First", 3_000_000L to "Second")
        assertEquals(expected, lines(read(text, "/films/film.sub")))
        fun utf16(bigEndian: Boolean): ByteArray {
            val out = ArrayList<Byte>()
            out += if (bigEndian) listOf(0xFE.toByte(), 0xFF.toByte()) else listOf(0xFF.toByte(), 0xFE.toByte())
            for (char in text) {
                val high = (char.code shr 8).toByte()
                val low = char.code.toByte()
                if (bigEndian) { out += high; out += low } else { out += low; out += high }
            }
            return out.toByteArray()
        }
        assertEquals(expected, lines(read(text, "/films/film.sub", utf16(bigEndian = false))), "UTF-16LE")
        assertEquals(expected, lines(read(text, "/films/film.sub", utf16(bigEndian = true))), "UTF-16BE")
    }

    @Test
    fun aMicroDvdFileThatNamesNoRateSaysWhichItAssumed() {
        val reading = read("{240}{288}Ten seconds in\n{300}{350}Two\n{400}{450}Three\n", "/films/film.sub")
        assertEquals("microdvd", reading?.format)
        assertEquals(24_000.0 / 1_001.0, reading?.assumedFrameRate)
        val start = reading!!.cues.first().startMicros
        assertTrue(start in 10_009_000L..10_011_000L, "frame 240 at 23.976 a second read as $start")
    }

    @Test
    fun anSbvFileReads() {
        val sbv = "0:00:01.000,0:00:02.000\nFirst\n\n0:00:03.000,0:00:04.500\nSecond\n"
        val reading = read(sbv, "/films/film.sbv")
        assertEquals(listOf(1_000_000L to "First", 3_000_000L to "Second"), lines(reading))
        assertEquals(4_500_000L, reading!!.cues[1].endMicros)
    }

    @Test
    fun anMpl2FileReads() {
        val reading = read("[10][20]First\n[30][45]Second\n[50][60]Third\n", "/films/film.txt")
        assertEquals("mpl2", reading?.format)
        assertEquals(listOf(1_000_000L to "First", 3_000_000L to "Second", 5_000_000L to "Third"), lines(reading))
    }

    @Test
    fun aBluRaySupFileShowsItsPictures() {
        val sup = bluRaySubtitles(1 to listOf(PgsCaption(10, 20, forced = false)), 2 to emptyList())
        val reading = runBlocking { parser.parseOther(sup, sup.decodeToString(), "/films/film.sup") }
        assertNotNull(reading, "FFmpeg read nothing from the .sup")
        assertEquals("sup", reading.format)
        val picture = reading.cues.single() as SubtitleCue.Bitmap
        assertEquals(1_000_000L, picture.startMicros)
        assertEquals(2_000_000L, picture.endMicros, "the clearing set did not end the picture")
        val region = picture.regions.single()
        assertEquals(listOf(10, 20, 4, 2, 1920, 1080), listOf(region.x, region.y, region.width, region.height, region.canvasWidth, region.canvasHeight))
        assertNotNull(region.bitmap.source, "a film's worth of such pictures would stay unpacked (#1094)")
        assertEquals(4 * 2 * 4, region.bitmap.pixels.size)
        assertTrue(region.bitmap.pixels.any { it != 0.toByte() })
    }

    /** Both halves come through the reader of the item, from whichever one it was given (#1269). */
    @Test
    fun aVobSubPairLoadsFromAnAddress() {
        val pictures = vobSubPack(1) + vobSubPack(3)
        val asked = mutableListOf<String>()
        fun load(given: ByteArray, uri: String, other: ByteArray?): SubtitleFileReading? = runBlocking {
            parser.parseOther(given, given.decodeToString(), uri) { address -> asked += address; other }
        }
        val index = VOBSUB_INDEX_TEXT.encodeToByteArray()
        for (reading in listOf(
            load(index, "https://host.test/a/film.idx?key=1", pictures),
            load(pictures, "https://host.test/a/FILM.SUB", index),
        )) {
            assertNotNull(reading, "FFmpeg read nothing from the pair")
            assertEquals(listOf(1_000_000L, 3_000_000L), reading.cues.map { it.startMicros })
            val region = (reading.cues.first() as SubtitleCue.Bitmap).regions.single()
            assertEquals(listOf(16, 32, 4, 2, 720, 576), listOf(region.x, region.y, region.width, region.height, region.canvasWidth, region.canvasHeight))
        }
        assertEquals(listOf("https://host.test/a/film.sub?key=1", "https://host.test/a/FILM.IDX"), asked)
        assertNull(load(index, "https://host.test/a/film.idx", null), "an index without its pictures has none to show")
        assertNull(load(index, "https://host.test/a/film.idx", "<html>".encodeToByteArray()))
    }

    /** One pack of a `.sub` file: a picture of 4 by 2 at 16,32 that shows from [second] on for half a second. */
    private fun vobSubPack(second: Int): ByteArray {
        val rle = byteArrayOf(0x11, 0x11)
        val control = 4 + rle.size
        val end = control + 24
        fun two(value: Int) = byteArrayOf((value shr 8).toByte(), value.toByte())
        val picture = two(end + 6) + two(control) + rle +
            two(0) + two(end) + byteArrayOf(0x03, 0x32, 0x10, 0x04, -1, -1) +
            byteArrayOf(0x05, 0x01, 0x00, 0x13, 0x02, 0x00, 0x21) + byteArrayOf(0x06) + two(4) + two(5) + byteArrayOf(0x01, -1) +
            two(44) + two(end) + byteArrayOf(0x02, -1)
        val pts = second * 90_000L
        val times = byteArrayOf(
            (0x21 or ((pts shr 29).toInt() and 0x0E)).toByte(), (pts shr 22).toByte(), (((pts shr 14).toInt() and 0xFE) or 1).toByte(),
            (pts shr 7).toByte(), (((pts shl 1).toInt() and 0xFE) or 1).toByte(),
        )
        val body = byteArrayOf(0x81.toByte(), 0x80.toByte(), 5) + times + byteArrayOf(0x20) + picture
        val head = byteArrayOf(0, 0, 1, 0xBA.toByte(), 0x44, 0, 4, 0, 4, 1, 0, 0, 3, 0xF8.toByte())
        val packet = head + byteArrayOf(0, 0, 1, 0xBD.toByte()) + two(body.size) + body
        val padding = 2048 - packet.size - 6
        return packet + byteArrayOf(0, 0, 1, 0xBE.toByte()) + two(padding) + ByteArray(padding) { -1 }
    }

    @Test
    fun aFileNoReaderKnowsReadsAsNothing() {
        assertNull(read("Just some words\nwith no times at all\n", "/films/notes.txt"))
    }
}

private const val VOBSUB_INDEX_TEXT = """# VobSub index file, v7 (do not modify this line!)
size: 720x576
palette: 000000, ffffff, 808080, 404040, 000000, ffffff, 808080, 404040, 000000, ffffff, 808080, 404040, 000000, ffffff, 808080, 404040
langidx: 0
id: en, index: 0
timestamp: 00:00:01:000, filepos: 000000000
timestamp: 00:00:03:000, filepos: 000000800
"""
