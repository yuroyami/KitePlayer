package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** Reading the program map at the start of an MPEG-TS segment, with no FFmpeg (#1020). */
class HlsProgramsTest {

    /** One 188 byte packet of [pid] that starts [section], padded with 0xFF. */
    private fun packet(pid: Int, section: ByteArray): ByteArray {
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

    private val pat = section(0x00, listOf(0, 1, 0xC1, 0, 0, 0, 1, 0xF0, 0x00))

    /** A program map with a picture of stream [type] on PID 0x100 and AAC on 0x101. */
    private fun pmt(type: Int) = section(0x02, listOf(0, 1, 0xC1, 0, 0, 0xE1, 0x00, 0xF0, 0, type, 0xE1, 0x00, 0xF0, 0, 0x0F, 0xE1, 0x01, 0xF0, 0))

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
}
