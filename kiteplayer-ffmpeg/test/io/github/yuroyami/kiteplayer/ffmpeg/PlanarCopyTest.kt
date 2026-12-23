package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Camera video in 4:2:2 had sound and no picture, because no renderer knew the chip's layout (#1395). */
class PlanarCopyTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** Samples of ten bits at the top of sixteen, little endian. */
    private fun high(vararg values: Int) = ByteArray(values.size * 2) { ((values[it / 2] shl 6) shr (8 * (it % 2))).toByte() }

    private fun low(vararg values: Int) = ByteArray(values.size * 2) { (values[it / 2] shr (8 * (it % 2))).toByte() }

    private fun check(name: String, given: ByteArray, format: PlayerPixelFormat, expected: ByteArray, width: Int = 4, height: Int = 2) {
        val copy = assertNotNull(planarCopyOf(name, given, width, height), name)
        assertEquals(format, copy.format, name)
        assertContentEquals(expected, copy.bytes, name)
        val planes = planeLayoutFor(format, width, height)
        assertEquals(planes.sumOf { it.strideBytes * it.height }, copy.bytes.size, "$name has the size its layout says")
    }

    private val y = intArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

    @Test
    fun theLayoutsOfVideoToolbox() {
        check("nv16", bytes(*y, 10, 20, 11, 21, 12, 22, 13, 23), PlayerPixelFormat.Yuv422p, bytes(*y, 10, 11, 12, 13, 20, 21, 22, 23))
        check(
            "p210le", high(*y, 510, 1020, 511, 1021, 512, 1022, 513, 1023),
            PlayerPixelFormat.Yuv422p10le, low(*y, 510, 511, 512, 513, 1020, 1021, 1022, 1023),
        )
        check("nv24", bytes(1, 2, 10, 20, 11, 21), PlayerPixelFormat.Yuv444p, bytes(1, 2, 10, 11, 20, 21), width = 2, height = 1)
        check("p410le", high(4, 8, 40, 80, 44, 84), PlayerPixelFormat.Yuv444p, bytes(1, 2, 10, 11, 20, 21), width = 2, height = 1)
    }

    @Test
    fun theLayoutsOfNvdecAndVaApi() {
        check("yuyv422", bytes(1, 10, 2, 20, 3, 11, 4, 21), PlayerPixelFormat.Yuv422p, bytes(1, 2, 3, 4, 10, 11, 20, 21), height = 1)
        check("y210le", high(1, 510, 2, 1020, 3, 511, 4, 1021), PlayerPixelFormat.Yuv422p10le, low(1, 2, 3, 4, 510, 511, 1020, 1021), height = 1)
        check("vuyx", bytes(20, 10, 1, 0, 21, 11, 2, 0), PlayerPixelFormat.Yuv444p, bytes(1, 2, 10, 11, 20, 21), width = 2, height = 1)
        val word = 40 or (4 shl 10) or (80 shl 20)
        check("xv30le", ByteArray(4) { (word shr (8 * it)).toByte() }, PlayerPixelFormat.Yuv444p, bytes(1, 10, 20), width = 1, height = 1)
        val deep = ByteArray(24) { it.toByte() }
        check("p012le", deep, PlayerPixelFormat.P010le, deep)
    }

    /** An odd width has one chroma sample for its last column. */
    @Test
    fun anOddWidthKeepsItsLastColumn() {
        check("nv16", bytes(1, 2, 3, 10, 20, 11, 21), PlayerPixelFormat.Yuv422p, bytes(1, 2, 3, 10, 11, 20, 21), width = 3, height = 1)
        check("yuyv422", bytes(1, 10, 2, 20, 3, 11, 0, 21), PlayerPixelFormat.Yuv422p, bytes(1, 2, 3, 10, 11, 20, 21), width = 3, height = 1)
    }

    @Test
    fun aLayoutTheEngineModelsIsLeftAlone() {
        for (name in listOf("nv12", "p010le", "yuv422p10le", "bgra", "unheard")) assertNull(planarCopyOf(name, ByteArray(64), 4, 2), name)
    }
}
