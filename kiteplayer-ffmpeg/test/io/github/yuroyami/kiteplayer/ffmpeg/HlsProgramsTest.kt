package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** The first packets of an MPEG-TS segment, for the tests of its program map. */
internal object TsBytes {

    /** One 188 byte packet of [pid] that starts [section], padded with 0xFF. */
    fun packet(pid: Int, section: ByteArray): ByteArray {
        val out = ByteArray(188) { 0xFF.toByte() }
        out[0] = 0x47
        out[1] = (0x40 or (pid ushr 8)).toByte()
        out[2] = pid.toByte()
        out[3] = 0x10
        out[4] = 0
        section.copyInto(out, 5)
        return out
    }

    /** A section of [table] whose body after the length is [body], with four bytes standing for its CRC. */
    fun section(table: Int, body: List<Int>): ByteArray {
        val length = body.size + 4
        return (listOf(table, 0xB0 or (length ushr 8), length and 0xFF) + body + listOf(0, 0, 0, 0)).map { it.toByte() }.toByteArray()
    }

    val pat = section(0x00, listOf(0, 1, 0xC1, 0, 0, 0, 1, 0xF0, 0x00))

    /** A program map with a picture of stream [type] on PID 0x100 and AAC on 0x101. */
    fun pmt(type: Int) = section(0x02, listOf(0, 1, 0xC1, 0, 0, 0xE1, 0x00, 0xF0, 0, type, 0xE1, 0x00, 0xF0, 0, 0x0F, 0xE1, 0x01, 0xF0, 0))

    fun segment(type: Int) = packet(0, pat) + packet(0x1000, pmt(type)) + packet(0x100, ByteArray(0))
}

/** Reading the program map at the start of an MPEG-TS segment, with no FFmpeg (#1020). */
class HlsProgramsTest {

    private val pat = TsBytes.pat
    private fun packet(pid: Int, section: ByteArray) = TsBytes.packet(pid, section)
    private fun section(table: Int, body: List<Int>) = TsBytes.section(table, body)
    private fun segment(type: Int) = TsBytes.segment(type)

    @Test
    fun theProgramMapListsEachPidWithItsStreamType() {
        assertEquals("256:27,257:15", tsProgramOf(segment(0x1B)))
    }

    @Test
    fun aPictureThatChangesCodecOnTheSamePidChangesTheProgram() {
        assertNotEquals(tsProgramOf(segment(0x1B)), tsProgramOf(segment(0x24)))
    }

    @Test
    fun bytesThatAreNotMpegTsHoldNoProgram() {
        assertNull(tsProgramOf("#EXTM3U\n".encodeToByteArray()))
        assertNull(tsProgramOf(packet(0, pat)))
    }

    /** Data beside the picture and the sound says nothing of the codecs, so an advertisement may lack it (#1167). */
    @Test
    fun timedMetadataAndSplicesAreNoPartOfTheProgram() {
        val withData = section(
            0x02,
            listOf(0, 1, 0xC1, 0, 0, 0xE1, 0x00, 0xF0, 0, 0x1B, 0xE1, 0x00, 0xF0, 0, 0x0F, 0xE1, 0x01, 0xF0, 0) +
                listOf(0x15, 0xE1, 0x02, 0xF0, 0, 0x86, 0xE1, 0x03, 0xF0, 0) +
                // DVB subtitles, which are private data with a subtitling descriptor.
                listOf(0x06, 0xE1, 0x04, 0xF0, 2, 0x59, 0),
        )
        assertEquals("256:27,257:15", tsProgramOf(packet(0, pat) + packet(0x1000, withData) + packet(0x100, ByteArray(0))))
    }

    @Test
    fun soundInPrivateDataIsPartOfTheProgram() {
        fun map(descriptor: Int) = section(0x02, listOf(0, 1, 0xC1, 0, 0, 0xE1, 0x00, 0xF0, 0, 0x06, 0xE1, 0x01, 0xF0, 2, descriptor, 0))
        fun programOf(descriptor: Int) = tsProgramOf(packet(0, pat) + packet(0x1000, map(descriptor)) + packet(0x100, ByteArray(0)))
        assertEquals("257:6/6a", programOf(0x6A))
        assertNotEquals(programOf(0x6A), programOf(0x7A))
    }

    /** The caption service descriptor of ATSC A/65: CC1 in English, service 1 in English and service 2 in Spanish (#1643). */
    @Test
    fun theCaptionServiceDescriptorNamesEachLanguage() {
        fun entry(language: String, type: Int, flags: Int = 0x3F) = language.map { it.code } + listOf(type, flags, 0xFF)
        val entries = entry("eng", 0x7E) + entry("eng", 0xC1) + entry("spa", 0xC2, 0xFF)
        val descriptor = listOf(0x86, 1 + entries.size, 0xE0 or 3) + entries
        val picture = listOf(0x1B, 0xE1, 0x00, 0xF0, descriptor.size) + descriptor
        val map = section(0x02, listOf(0, 1, 0xC1, 0, 0, 0xE1, 0x00, 0xF0, 0) + picture)
        val expected = listOf(
            CaptionServiceInfo(false, 1, "eng", program = 1),
            CaptionServiceInfo(true, 1, "eng", program = 1),
            CaptionServiceInfo(true, 2, "spa", easyReader = true, wide = true, program = 1),
        )
        assertEquals(expected, tsCaptionServices(packet(0, pat) + packet(0x1000, map)))
        val ofProgram = section(0x02, listOf(0, 1, 0xC1, 0, 0, 0xE1, 0x00, 0xF0, descriptor.size) + descriptor + listOf(0x1B, 0xE1, 0x00, 0xF0, 0))
        assertEquals(expected, tsCaptionServices(packet(0, pat) + packet(0x1000, ofProgram)))
        assertEquals(emptyList(), tsCaptionServices(segment(0x1B)))
    }
}
