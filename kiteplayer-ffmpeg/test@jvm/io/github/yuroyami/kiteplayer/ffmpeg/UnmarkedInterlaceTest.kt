package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.DeinterlacePolicy
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.FieldOrder
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Video whose container names no field order, while its decoded frames say whether they are interlaced (#1306). */
class UnmarkedInterlaceTest {

    private class Picture(val pts: Long, val bytes: ByteArray, val width: Int, val height: Int) {
        /** The mean difference between neighbouring rows of the luma plane. */
        fun combing(): Double {
            var total = 0L
            for (at in 0 until (height - 1) * width) total += abs((bytes[at].toInt() and 0xFF) - (bytes[at + width].toInt() and 0xFF))
            return total.toDouble() / ((height - 1) * width)
        }
    }

    private fun decode(name: String, policy: DeinterlacePolicy): List<Picture> = runBlocking {
        val folder = listOfNotNull(System.getenv("KITEPLAYER_TESTMEDIA")?.let(::File), File("testmedia"), File("../testmedia"))
        val file = folder.map { File(it, name) }.first { it.isFile }
        val source = openSource(MediaItem(file.path))
        val out = ArrayList<Picture>()
        try {
            val stream = source.streams.first { it.kind == TrackKind.Video }
            assertEquals(FieldOrder.Unknown, stream.fieldOrder)
            source.selectStreams(setOf(stream.index))
            val decoder = assertNotNull(KiteFFmpegVideoDecoderFactory(source).create(stream, HwdecPolicy.Auto, policy))
            suspend fun take() {
                while (true) {
                    val frame = decoder.receive() as KiteFFmpegVideoFrame? ?: break
                    out += Picture(frame.pts.micros, frame.readableFrame().copyPlanesToByteArray(), frame.size.width, frame.size.height)
                    frame.close()
                }
            }
            try {
                while (true) {
                    val packet = source.readPacket() ?: break
                    while (!decoder.send(packet)) take()
                    packet.close()
                    take()
                }
                decoder.send(null)
                take()
            } finally {
                decoder.close()
            }
        } finally {
            source.close()
        }
        out
    }

    private fun assertDeinterlaced(name: String) {
        val off = decode(name, DeinterlacePolicy.Off)
        val auto = decode(name, DeinterlacePolicy.Auto)
        assertTrue(off.first().combing() > 20.0, "the clip has no combing to remove: ${off.first().combing()}")
        assertTrue(auto.first().combing() < 8.0, "the first picture has combing: ${auto.first().combing()} against ${off.first().combing()}")
        assertEquals(off.map { it.pts }, auto.map { it.pts }, "each picture stays at its time")
    }

    @Test
    fun aRecordingOfAMiniDvCameraHasNoCombing() = assertDeinterlaced("unmarked-interlaced.dv")

    @Test
    fun interlacedMpeg4HasNoCombing() = assertDeinterlaced("unmarked-interlaced.mp4")

    @Test
    fun progressiveMpeg4IsNotTouched() {
        val off = decode("unmarked-progressive.mp4", DeinterlacePolicy.Off)
        val auto = decode("unmarked-progressive.mp4", DeinterlacePolicy.Auto)
        assertEquals(5, off.size)
        assertEquals(off.map { it.pts }, auto.map { it.pts })
        for ((a, b) in off.zip(auto)) assertContentEquals(a.bytes, b.bytes)
    }
}
