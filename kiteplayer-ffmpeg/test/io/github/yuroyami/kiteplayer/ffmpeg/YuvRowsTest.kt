package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.fail

/** The row converter against the matrix written out for one pixel at a time, in doubles. */
class YuvRowsTest {
    private val random = Random(1693)

    @Test
    fun everyLayoutGivesTheBytesOfTheMatrixAtEvenAndOddSizes() {
        // The large size runs in slices on several threads.
        for ((width, height) in listOf(1 to 1, 2 to 1, 1 to 2, 3 to 3, 7 to 5, 16 to 9, 33 to 18, 512 to 201)) {
            for (matrix in ColorMatrix.entries) {
                for (fullRange in listOf(false, true)) {
                    val space = ColorSpaceInfo(matrix = matrix, fullRange = fullRange)
                    planar(width, height, space, PlayerPixelFormat.Yuv420p, 1, 1, bits = 8)
                    planar(width, height, space, PlayerPixelFormat.Yuv422p, 1, 0, bits = 8)
                    planar(width, height, space, PlayerPixelFormat.Yuv444p, 0, 0, bits = 8)
                    planar(width, height, space, PlayerPixelFormat.Yuv420p10le, 1, 1, bits = 10)
                    planar(width, height, space, PlayerPixelFormat.Yuv422p10le, 1, 0, bits = 10)
                    semiplanar(width, height, space, PlayerPixelFormat.Nv12, bits = 8)
                    semiplanar(width, height, space, PlayerPixelFormat.P010le, bits = 10)
                }
            }
        }
    }

    @Test
    fun aPackedPictureInOrderIsCopiedWhole() {
        val bytes = random.nextBytes(7 * 5 * 4 + 3)
        val into = ByteArray(7 * 5 * 4) { 9 }
        assertContentEquals(
            bytes.copyOf(7 * 5 * 4),
            tightlyPackedToRgba(bytes, 7, 5, PlayerPixelFormat.Rgba, ColorSpaceInfo(), into),
        )
    }

    private fun planar(width: Int, height: Int, space: ColorSpaceInfo, format: PlayerPixelFormat, subX: Int, subY: Int, bits: Int) {
        val chromaWidth = (width + (1 shl subX) - 1) shr subX
        val chromaHeight = (height + (1 shl subY) - 1) shr subY
        val y = codes(width * height, bits)
        val u = codes(chromaWidth * chromaHeight, bits)
        val v = codes(chromaWidth * chromaHeight, bits)
        val bytes = pack(y + u + v, bits, highAligned = false)
        check(width, height, space, format, bytes, y, bits) { column, row ->
            val at = (row shr subY) * chromaWidth + (column shr subX)
            u[at] to v[at]
        }
    }

    private fun semiplanar(width: Int, height: Int, space: ColorSpaceInfo, format: PlayerPixelFormat, bits: Int) {
        val chromaWidth = (width + 1) / 2
        val y = codes(width * height, bits)
        val uv = codes(chromaWidth * ((height + 1) / 2) * 2, bits)
        check(width, height, space, format, pack(y + uv, bits, highAligned = true), y, bits) { column, row ->
            val at = (row / 2 * chromaWidth + column / 2) * 2
            uv[at] to uv[at + 1]
        }
    }

    private fun codes(count: Int, bits: Int) = IntArray(count) { random.nextInt(1 shl bits) }

    private fun pack(codes: IntArray, bits: Int, highAligned: Boolean): ByteArray {
        if (bits == 8) return ByteArray(codes.size) { codes[it].toByte() }
        return ByteArray(codes.size * 2) { at ->
            val word = if (highAligned) codes[at / 2] shl 6 else codes[at / 2]
            (if (at % 2 == 0) word else word shr 8).toByte()
        }
    }

    private fun check(
        width: Int, height: Int, space: ColorSpaceInfo, format: PlayerPixelFormat, bytes: ByteArray, y: IntArray, bits: Int,
        chroma: (column: Int, row: Int) -> Pair<Int, Int>,
    ) {
        val c = PackedCoefficients.of(space)
        val out = tightlyPackedToRgba(bytes, width, height, format, space)
        for (row in 0 until height) {
            for (column in 0 until width) {
                val (b, r) = chroma(column, row)
                val luma = y[row * width + column] shr bits - 8
                if (!holdsPixel(c, luma, b shr bits - 8, r shr bits - 8, out, (row * width + column) * 4)) {
                    fail("$format ${width}x$height at $column, $row of $space")
                }
            }
        }
    }
}

/**
 * The definition: one pixel in doubles, each colour rounded to the nearest byte. A colour within a
 * millionth of the half between two bytes may round either way.
 */
internal fun holdsPixel(c: PackedCoefficients, luma: Int, chromaB: Int, chromaR: Int, out: ByteArray, at: Int): Boolean {
    val y = (luma - c.lumaOffset) * c.lumaScale
    val cb = (chromaB - c.chromaZero) * c.chromaScale
    val cr = (chromaR - c.chromaZero) * c.chromaScale
    return roundsTo(c.rY * y + c.rCb * cb + c.rCr * cr, out[at]) &&
        roundsTo(c.gY * y + c.gCb * cb + c.gCr * cr, out[at + 1]) &&
        roundsTo(c.bY * y + c.bCb * cb + c.bCr * cr, out[at + 2]) &&
        out[at + 3] == (-1).toByte()
}

private fun roundsTo(value: Double, byte: Byte): Boolean =
    abs(value.coerceIn(0.0, 255.0) - (byte.toInt() and 0xFF)) <= 0.5 + 1e-6
