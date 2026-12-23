package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.Frame
import io.github.yuroyami.kiteffmpeg.SampleFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Decoded audio arrives in whatever sample format the codec likes. [decodeToFloat] turns any of them
 * into interleaved floats in -1..1, which is what the meter and the waveform read.
 */
class AudioSamplesTest {

    private fun le16(vararg values: Int): ByteArray = ByteArray(values.size * 2).also { bytes ->
        values.forEachIndexed { i, v ->
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
    }

    private fun leFloats(vararg values: Float): ByteArray = ByteArray(values.size * 4).also { bytes ->
        values.forEachIndexed { i, v ->
            val bits = v.toRawBits()
            for (b in 0 until 4) bytes[i * 4 + b] = ((bits shr (8 * b)) and 0xFF).toByte()
        }
    }

    @Test
    fun `packed 16 bit stereo becomes interleaved floats`() {
        // Two frames of stereo: L0 R0 L1 R1.
        val frame = Frame.ofAudio(le16(16384, -16384, 32767, 0), sampleCount = 2, sampleRate = 48_000, channels = 2, sampleFormat = SampleFormat.S16)
        try {
            val floats = decodeToFloat(frame.copyPlanesToByteArray(), frame.info)
            assertEquals(4, floats.size)
            assertEquals(0.5f, floats[0], 1e-6f)
            assertEquals(-0.5f, floats[1], 1e-6f)
            assertTrue(floats[2] > 0.999f)
            assertEquals(0f, floats[3])
        } finally {
            frame.close()
        }
    }

    @Test
    fun `planar float stereo is re-interleaved`() {
        // Planar: all of channel 0, then all of channel 1.
        val frame = Frame.ofAudio(
            leFloats(0.25f, 0.5f, -0.25f, -0.5f),
            sampleCount = 2, sampleRate = 48_000, channels = 2, sampleFormat = SampleFormat.FltP,
        )
        try {
            assertContentEquals(floatArrayOf(0.25f, -0.25f, 0.5f, -0.5f), decodeToFloat(frame.copyPlanesToByteArray(), frame.info))
        } finally {
            frame.close()
        }
    }

    @Test
    fun `unsigned 8 bit is centred on zero`() {
        val frame = Frame.ofAudio(byteArrayOf(128.toByte(), 255.toByte(), 0), sampleCount = 3, sampleRate = 8_000, channels = 1, sampleFormat = SampleFormat.U8)
        try {
            val floats = decodeToFloat(frame.copyPlanesToByteArray(), frame.info)
            assertEquals(0f, floats[0])
            assertTrue(floats[1] > 0.99f)
            assertEquals(-1f, floats[2])
        } finally {
            frame.close()
        }
    }

    @Test
    fun sixtyFourBitIntegersAreReadToo() {
        val bytes = ByteArray(16).also {
            it[7] = 0x40
            it[15] = 0x80.toByte()
        }
        val frame = Frame.ofAudio(bytes, sampleCount = 2, sampleRate = 48_000, channels = 1, sampleFormat = SampleFormat.S64)
        try {
            assertContentEquals(floatArrayOf(0.5f, -1f), decodeToFloat(frame.copyPlanesToByteArray(), frame.info))
        } finally {
            frame.close()
        }
    }

    /** The bytes of a longer frame that came before stay in the array, and none of them is played (#1313). */
    @Test
    fun aFrameInAnArrayUsedBeforeReadsOnlyItsOwnBytes() {
        val planes = PlaneBytes()
        val arrays = listOf(4 to 0.75f, 2 to 0.25f).map { (count, value) ->
            val frame = Frame.ofAudio(
                leFloats(*FloatArray(count * 2) { value }),
                sampleCount = count, sampleRate = 48_000, channels = 2, sampleFormat = SampleFormat.FltP,
            )
            try {
                planes.of(frame) { bytes, filled ->
                    assertEquals(count * 8, filled)
                    assertContentEquals(FloatArray(count * 2) { value }, decodeToFloat(bytes, frame.info, byteCount = filled))
                    bytes
                }
            } finally {
                frame.close()
            }
        }
        assertSame(arrays[0], arrays[1], "one array serves both frames")
    }
}
