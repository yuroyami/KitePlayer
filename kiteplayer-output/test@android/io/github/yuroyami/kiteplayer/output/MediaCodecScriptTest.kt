package io.github.yuroyami.kiteplayer.output

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

/** The MediaCodec decoder over a scripted codec: what the codec is given, and what comes out. */
class MediaCodecScriptTest {

    /** Gives one picture for each packet it takes, in the order they came. */
    private class ScriptedCodec(private var inputCapacity: Int = 4096) : CodecPort {
        val calls = mutableListOf<String>()
        val inputs = mutableListOf<List<Byte>>()
        private val buffers = HashMap<Int, ByteBuffer>()
        private val outputs = ArrayDeque<Pair<Long, Boolean>>()
        private var nextInput = 0
        private var nextOutput = 0

        /** The next call for an output fails, as a codec that met data it cannot decode. */
        var failsNext = false
        var refusesRate = false

        override val inputFormat: MediaFormat = MediaFormat()
        override val outputFormat: MediaFormat = MediaFormat()
        override fun configure(format: MediaFormat, surface: Surface) { calls += "configure" }
        override fun start() { calls += "start" }
        override fun flush() { outputs.clear() }
        override fun reset() {
            calls += "reset"
            outputs.clear()
        }
        // MediaFormat holds nothing in a host test.
        override fun askInputSize(format: MediaFormat, bytes: Int) { inputCapacity = bytes }
        override fun stop() = Unit
        override fun release() { calls += "release" }
        override fun dequeueInputBuffer(timeoutUs: Long): Int = nextInput++
        override fun getInputBuffer(index: Int): ByteBuffer =
            buffers.getOrPut(index) { ByteBuffer.allocate(inputCapacity) }
        override fun queueInputBuffer(index: Int, size: Int, ptsUs: Long, flags: Int) {
            val end = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (!end) inputs += buffers.getValue(index).array().take(size)
            outputs += ptsUs to end
        }
        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
            if (failsNext) {
                failsNext = false
                throw IllegalStateException("bad data")
            }
            val (ptsUs, end) = outputs.removeFirstOrNull() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
            info.presentationTimeUs = ptsUs
            info.size = if (end) 0 else 1
            info.flags = if (end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
            return nextOutput++
        }
        override fun releaseOutputBuffer(index: Int, render: Boolean) = Unit
        override fun releaseOutputBuffer(index: Int, renderNanos: Long) = Unit
        override fun setOutputSurface(surface: Surface) = Unit
        override fun scaleToFit() = Unit
        override fun setOperatingRate(rate: Float) {
            calls += "rate $rate"
            if (refusesRate) throw IllegalStateException("no such parameter")
        }
        override fun reportRendered(report: (ptsUs: Long, atNanos: Long) -> Unit) = Unit
    }

    private class Packet(
        private val bytes: ByteArray,
        override val pts: Pts,
        override val isKeyframe: Boolean = false,
    ) : PlayerPacket {
        override val bytePosition: Long? = null
        override val streamIndex: Int = 0
        override val dts: Pts? = null
        override val duration: Pts? = null
        override val sizeBytes: Int get() = bytes.size
        override fun copyBytes(): ByteArray = bytes.copyOf()
        override fun close() = Unit
    }

    private fun decoder(codec: ScriptedCodec) = MediaCodecVideoDecoder(
        openCodec = { codec },
        openFallback = { FallbackOutput(object : Surface(null as SurfaceTexture?) {}, drain = {}, close = {}) },
        format = MediaFormat(),
        codecInput = CodecInput(
            mime = MediaFormat.MIMETYPE_VIDEO_AVC,
            androidProfile = 1,
            androidLevel = 1,
            csd = CodecSpecificData(byteArrayOf(1), byteArrayOf(2), nalLengthSize = 4),
            bitDepth = 8,
            highTier = false,
        ),
        stream = PlayerStreamInfo(
            index = 0,
            kind = TrackKind.Video,
            codec = "h264",
            videoSize = VideoSize(640, 360),
            frameRate = 25.0,
        ),
        target = MediaCodecSurfaceTarget(),
        frameRotationDegrees = 0,
        frameMirrored = false,
        outputContract = MediaCodecOutputContract(),
        shownRotation = 0,
    )

    private fun unit(vararg bytes: Int): ByteArray =
        byteArrayOf(0, 0, 0, bytes.size.toByte()) + bytes.map(Int::toByte).toByteArray()

    /** Sends [packet] as the engine does, and returns the times of the pictures that came out on the way. */
    private suspend fun VideoDecoder.feed(packet: PlayerPacket?): List<Long> = buildList {
        repeat(20) {
            if (send(packet)) return@buildList
            receive()?.let { add(it.pts.micros); it.close() }
        }
        error("the decoder never took the packet")
    }

    private suspend fun VideoDecoder.drain(): List<Long> = buildList {
        repeat(20) { receive()?.let { add(it.pts.micros); it.close() } }
    }

    /** A camera file with one broken packet plays on in the same decoder (#1410). */
    @Test
    fun aDamagedPacketIsDroppedAndCountedAndTheNextOnePlays() = runBlocking<Unit> {
        val codec = ScriptedCodec()
        val decoder = decoder(codec)
        val shown = decoder.feed(Packet(unit(0x65, 1), Pts(0), isKeyframe = true)) +
            decoder.feed(Packet(byteArrayOf(0, 0, 9, 9, 0x41), Pts(40_000))) +
            decoder.feed(Packet(unit(0x41, 3), Pts(80_000))) +
            decoder.drain()
        assertEquals(listOf(0L, 80_000L), shown)
        assertEquals(1L, decoder.damagedInputs)
        assertEquals(listOf("configure", "start"), codec.calls)
        decoder.close()
    }

    /** The slices before the damage are shown, as in FFmpeg, and up to three stray bytes are no damage. */
    @Test
    fun theUnitsBeforeTheDamageReachTheCodec() = runBlocking<Unit> {
        val codec = ScriptedCodec()
        val decoder = decoder(codec)
        decoder.feed(Packet(unit(0x65, 1) + unit(0x65, 2) + byteArrayOf(0, 0, 9, 9, 7), Pts(0), isKeyframe = true))
        decoder.drain()
        assertEquals(1L, decoder.damagedInputs)
        decoder.feed(Packet(unit(0x41, 3) + byteArrayOf(0, 0, 0), Pts(40_000)))
        decoder.drain()
        assertEquals(1L, decoder.damagedInputs)
        assertEquals(
            listOf(
                listOf<Byte>(0, 0, 0, 1, 0x65, 1, 0, 0, 0, 1, 0x65, 2),
                listOf<Byte>(0, 0, 0, 1, 0x41, 3),
            ),
            codec.inputs,
        )
        decoder.close()
    }

    /** A codec that fails on the half packet starts again at the next keyframe. */
    @Test
    fun aCodecThatFailsAfterDamageStartsAgainAtTheNextKeyframe() = runBlocking<Unit> {
        val codec = ScriptedCodec()
        val decoder = decoder(codec)
        decoder.feed(Packet(unit(0x65, 1), Pts(0), isKeyframe = true))
        decoder.drain()
        decoder.feed(Packet(unit(0x41, 1) + byteArrayOf(0, 0, 9, 9, 7), Pts(40_000)))
        codec.failsNext = true
        val shown = decoder.drain() +
            decoder.feed(Packet(unit(0x41, 2), Pts(80_000))) +
            decoder.feed(Packet(unit(0x65, 3), Pts(120_000), isKeyframe = true)) +
            decoder.drain()
        assertEquals(listOf(120_000L), shown)
        assertEquals(listOf("configure", "start", "reset", "configure", "start"), codec.calls)
        decoder.close()
    }

    @Test
    fun aCodecThatFailsWithNoDamageStillEndsTheDecoder() = runBlocking<Unit> {
        val codec = ScriptedCodec()
        val decoder = decoder(codec)
        decoder.feed(Packet(unit(0x65, 1), Pts(0), isKeyframe = true))
        decoder.drain()
        codec.failsNext = true
        assertFailsWith<IllegalStateException> { decoder.drain() }
        decoder.close()
    }

    /**
     * An HLS stream climbs from 360p to 2160p in one codec (#464). A keyframe that no input buffer
     * holds starts the codec again with larger ones, after the pictures it still had (#1411).
     */
    @Test
    fun aKeyframeLargerThanTheInputBuffersStartsTheCodecAgainWithLargerOnes() = runBlocking<Unit> {
        val codec = ScriptedCodec(inputCapacity = 64)
        val decoder = decoder(codec)
        val large = unit(0x65, *IntArray(100) { 1 })
        val shown = decoder.feed(Packet(unit(0x65, 1), Pts(0), isKeyframe = true)) +
            decoder.feed(Packet(unit(0x41, 1), Pts(40_000))) +
            decoder.feed(Packet(large, Pts(80_000), isKeyframe = true)) +
            decoder.feed(Packet(unit(0x41, 2), Pts(120_000))) +
            decoder.drain()
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L), shown)
        assertEquals(0L, decoder.damagedInputs)
        assertEquals(listOf("configure", "start", "reset", "configure", "start"), codec.calls)
        decoder.close()
    }

    @Test
    fun aLaterPacketThatFitsNoBufferIsDroppedAndTheNextKeyframeMakesRoom() = runBlocking<Unit> {
        val codec = ScriptedCodec(inputCapacity = 64)
        val decoder = decoder(codec)
        val large = unit(0x41, *IntArray(100) { 1 })
        val shown = decoder.feed(Packet(unit(0x65, 1), Pts(0), isKeyframe = true)) +
            decoder.feed(Packet(large, Pts(40_000))) +
            decoder.feed(Packet(unit(0x41, 2), Pts(80_000))) +
            decoder.feed(Packet(unit(0x65, 3), Pts(120_000), isKeyframe = true)) +
            decoder.drain()
        assertEquals(listOf(0L, 80_000L, 120_000L), shown)
        assertEquals(1L, decoder.damagedInputs)
        assertEquals(1, codec.calls.count { it == "reset" })
        decoder.close()
    }

    @Test
    fun theInputBuffersHaveRoomForTheLargestVariant() {
        fun input(mime: String) = CodecInput(mime = mime, androidProfile = 1, androidLevel = 1, bitDepth = 8, highTier = false)
        val low = VideoSize(640, 360)
        val high = VideoSize(3840, 2160)
        for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_VP9, MediaFormat.MIMETYPE_VIDEO_AV1)) {
            assertEquals(input(mime).maxInputSize(high), input(mime).maxInputSize(low, largest = high))
            assertEquals(input(mime).maxInputSize(high), input(mime).maxInputSize(high, largest = low))
        }
    }

    /** At a speed of 2 the codec must decode twice the pictures of the file (#1413). */
    @Test
    fun aChangeOfTheSpeedReachesTheCodec() = runBlocking<Unit> {
        val codec = ScriptedCodec()
        val decoder = decoder(codec)
        decoder.setSpeed(2.0)
        decoder.setSpeed(1.0)
        assertEquals(listOf("configure", "start", "rate 50.0", "rate 25.0"), codec.calls)
        codec.refusesRate = true
        decoder.setSpeed(2.0)
        assertEquals(listOf(0L), decoder.feed(Packet(unit(0x65, 1), Pts(0), isKeyframe = true)) + decoder.drain())
        decoder.close()
    }

    @Test
    fun aFileWithNoFrameRatePlansNothing() {
        assertEquals(120f, operatingRate(60.0, 2.0))
        assertEquals(null, operatingRate(null, 2.0))
        assertEquals(null, operatingRate(1000.0, 2.0), "a time base is no frame rate")
    }
}
