@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.FlashGuard
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.HwdecKind
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.VideoFlashGuard
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorPrimaries
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.ColorTransfer
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.Vp9BitDepth
import io.github.yuroyami.kiteplayer.spi.Vp9CodecConfiguration
import io.github.yuroyami.kiteplayer.spi.Vp9Level
import io.github.yuroyami.kiteplayer.spi.Vp9Profile
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.js.JsAny
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The browser's own decoder (#642): what it is configured with, which streams it takes, and that
 * every browser frame it gives is closed once, whoever ends up holding it.
 *
 * The configuration tests run in Node too. The rest need a browser with WebCodecs and say so when
 * there is none.
 */
class WebCodecsVideoDecoderTest {

    @Test
    fun anAv1RecordNamesItsProfileLevelTierAndDepth() {
        // The av1C of testmedia/av1.mkv: profile 0, level index 1, main tier, 8 bits.
        val config = assertNotNull(webCodecsConfigOf(video("av1", bytes(0x81, 0x01, 0x0c, 0x00, 0x0a, 0x0b))))
        assertEquals("av01.0.01M.08", config.codec)
        assertNull(config.description, "AV1 takes no description")
    }

    @Test
    fun anAvcRecordNamesItsProfileAndLevelAndGoesAlongAsTheDescription() {
        // The start of the avcC of testmedia/sync1080p30.mp4.
        val record = bytes(0x01, 0x42, 0xc0, 0x28, 0xff, 0xe1, 0x00, 0x19)
        val config = assertNotNull(webCodecsConfigOf(video("h264", record)))
        assertEquals("avc1.42C028", config.codec)
        assertEquals(record.toList(), config.description?.toList())
    }

    @Test
    fun annexBParameterSetsNameTheCodecFromTheSpsAndGiveNoDescription() {
        val sps = bytes(0, 0, 0, 1, 0x67, 0x64, 0x00, 0x1f, 0xac, 0, 0, 1, 0x68, 0xee)
        val config = assertNotNull(webCodecsConfigOf(video("h264", sps)))
        assertEquals("avc1.64001F", config.codec)
        assertNull(config.description, "Annex B packets carry their own parameter sets")
    }

    @Test
    fun anHevcRecordNamesItsCompatibilityTierLevelAndConstraints() {
        // The start of the hvcC of testmedia/hevc4k10.mp4: Main 10, level 5, main tier.
        val record = bytes(0x01, 0x02, 0x20, 0x00, 0x00, 0x00, 0x90, 0, 0, 0, 0, 0, 0x96, 0xf0, 0x00, 0xfc, 0xfd, 0xfa, 0xfa, 0, 0, 0x0f, 0x00)
        val config = assertNotNull(webCodecsConfigOf(video("hevc", record)))
        assertEquals("hvc1.2.4.L150.90", config.codec)
    }

    @Test
    fun vp9NamesWhatTheContainerDeclares() {
        val declared = Vp9CodecConfiguration(Vp9Profile.Profile2, Vp9Level.Level5_1, Vp9BitDepth.Ten, null)
        val hdr = ColorSpaceInfo(ColorMatrix.Bt2020Ncl, ColorPrimaries.Bt2020, ColorTransfer.Pq)
        assertEquals("vp09.02.51.10.01.09.16.09.00", webCodecsConfigOf(video("vp9", null).copy(vp9 = declared, colorSpace = hdr))?.codec)
        // A string with no colour means BT.709, so the file's own is always there (#1405).
        assertEquals("vp09.00.41.08.01.06.06.06.00", webCodecsConfigOf(video("vp9", null))?.codec)
    }

    /** The browser is told the file's colour for every codec, and nothing about calls (#1405, #1447). */
    @Test
    fun theConfigurationHasTheColourOfTheFile() = runTest {
        if (!webCodecsPresent()) return@runTest println("skipped: no WebCodecs here")
        val seen = mutableListOf<JsAny>()
        val factory = WebCodecsVideoDecoderFactory(supported = { seen += it; false })
        factory.create(video("av1", AV1_RECORD), HwdecPolicy.Auto)
        factory.create(
            video("h264", AVC_RECORD).copy(colorSpace = ColorSpaceInfo(ColorMatrix.Bt2020Ncl, ColorPrimaries.Bt2020, ColorTransfer.Pq)),
            HwdecPolicy.Auto,
        )
        assertEquals("smpte170m smpte170m smpte170m false", colourOf(seen.first()), "standard definition with nothing stated")
        assertEquals("bt2020 pq bt2020-ncl false", colourOf(seen.last()))
        assertTrue(seen.none(::asksForLowLatency), "a film does not need the setting for calls")
    }

    @Test
    fun aFrameKeepsThePixelShapeOfTheFile() = runTest {
        if (!webCodecsPresent()) return@runTest println("skipped: no WebCodecs here")
        val stream = video("h264", AVC_RECORD).copy(videoSize = VideoSize(1440, 1080, 4, 3))
        WebCodecsVideoFrame(newBrowserFrame(1440, 1080, 0.0), Generation(1), stream).use {
            assertEquals(VideoSize(1440, 1080, 4, 3), it.size)
            assertEquals(1920, it.size.displayWidth)
        }
    }

    @Test
    fun anAspectTheBrowserAppliedIsNotAppliedAgain() = runTest {
        if (!webCodecsPresent()) return@runTest println("skipped: no WebCodecs here")
        val stream = video("h264", AVC_RECORD).copy(videoSize = VideoSize(1440, 1080, 4, 3))
        WebCodecsVideoFrame(newStretchedFrame(1440, 1080, 1920, 1080), Generation(1), stream).use {
            assertEquals(VideoSize(1920, 1080), it.size)
        }
    }

    /** The browser maps an HDR frame it draws, and the player says so once (#1443). */
    @Test
    fun anHdrFrameOfTheBrowserIsReportedAsToneMapped() = runTest {
        if (!webCodecsPresent() || !hasCanvas()) return@runTest println("skipped: no WebCodecs or canvas here")
        val renderer = WebCanvasVideoRenderer(newCanvas(64, 36)) { _, _ -> false }
        val events = mutableListOf<RendererEvent>()
        val watching = launch(start = CoroutineStart.UNDISPATCHED) { renderer.events.collect { events += it } }
        val hdr = video("av1", AV1_RECORD).copy(colorSpace = ColorSpaceInfo(ColorMatrix.Bt2020Ncl, ColorPrimaries.Bt2020, ColorTransfer.Pq))
        repeat(3) { assertTrue(renderer.present(WebCodecsVideoFrame(newBrowserFrame(32, 18, it * 40_000.0), Generation(1), hdr), 0)) }
        testScheduler.runCurrent()
        assertEquals(1, events.count { it is RendererEvent.ToneMapEngaged }, "$events")
        watching.cancel()
        renderer.close()
    }

    /** The guard reads a small copy of a browser frame, with the same answer as the whole picture (#1449). */
    @Test
    fun theFlashGuardMeasuresABrowserFrame() = runTest {
        if (!webCodecsPresent() || !hasCanvas()) return@runTest println("skipped: no WebCodecs or canvas here")
        val renderer = WebCanvasVideoRenderer(newCanvas(64, 36)) { _, _ -> false }
        renderer.setFlashGuard(FlashGuard.On)
        assertTrue(renderer.present(WebCodecsVideoFrame(newBrowserFrame(640, 360, 0.0), Generation(1), video("av1", AV1_RECORD)), 0))
        // #c04020: 0.2126 of 0.527, 0.7152 of 0.051 and 0.0722 of 0.014.
        val cells = VideoFlashGuard.COLUMNS * VideoFlashGuard.ROWS
        for (cell in 0 until cells) assertTrue(abs(renderer.flashCells[cell] - 0.1497f) < 0.01f, "cell $cell: ${renderer.flashCells[cell]}")
        renderer.close()
    }

    @Test
    fun aStreamWithoutItsRecordOrOfAnotherCodecStaysWithFfmpeg() {
        assertNull(webCodecsConfigOf(video("av1", null)))
        assertNull(webCodecsConfigOf(video("h264", null)))
        assertNull(webCodecsConfigOf(video("mpeg4", bytes(1, 2, 3))))
    }

    /** With the browser saying no to every configuration, nothing goes to WebCodecs and FFmpeg decodes. */
    @Test
    fun aBrowserWithoutTheCodecLeavesEveryStreamToFfmpeg() = runTest {
        if (!webCodecsPresent()) return@runTest println("skipped: no WebCodecs here")
        val refusing = WebCodecsVideoDecoderFactory(supported = { false })
        assertNull(refusing.create(video("h264", AVC_RECORD), HwdecPolicy.Auto), "H.264 goes on to FFmpeg")
        assertNull(refusing.create(video("av1", AV1_RECORD), HwdecPolicy.Auto), "AV1 goes on to FFmpeg too")
    }

    /** H.264 goes to WebCodecs only in hardware, AV1 by any route, and Require asks hardware of both. */
    @Test
    fun onlyAv1TakesASoftwareRouteAndOnlyWhenHardwareIsNotRequired() = runTest {
        if (!webCodecsPresent()) return@runTest println("skipped: no WebCodecs here")
        val softwareOnly = WebCodecsVideoDecoderFactory(supported = { acceleration(it) != WebCodecsVideoDecoderFactory.HARDWARE })
        assertNull(softwareOnly.create(video("h264", AVC_RECORD), HwdecPolicy.Auto), "H.264 in software is FFmpeg's")
        assertNull(softwareOnly.create(video("av1", AV1_RECORD), HwdecPolicy.Require), "Require asks for hardware")
        assertNull(softwareOnly.create(video("av1", AV1_RECORD), HwdecPolicy.Off))
        val av1 = assertNotNull(softwareOnly.create(video("av1", AV1_RECORD), HwdecPolicy.Auto))
        try {
            assertEquals(HwdecStatus.Software, av1.hardware)
        } finally {
            av1.close()
        }

        val hardware = WebCodecsVideoDecoderFactory(supported = { true })
        val avc = assertNotNull(hardware.create(video("h264", AVC_RECORD), HwdecPolicy.Auto))
        try {
            assertEquals(HwdecStatus.HardwareZeroCopy(HwdecKind.WebCodecs), avc.hardware)
        } finally {
            avc.close()
        }
    }

    /** A frame the renderer draws, and one it refuses, are both closed in the browser, once. */
    @Test
    fun everyBrowserFrameHandedToTheRendererIsClosed() = runTest {
        if (!webCodecsPresent() || !hasCanvas()) return@runTest println("skipped: no WebCodecs or canvas here")
        val renderer = WebCanvasVideoRenderer(newCanvas(64, 36)) { _, _ -> false }
        assertTrue(HwSurfaceKind.WebVideoFrame in renderer.supportedHardwareSurfaces())
        assertEquals(listOf(WebCodecsVideoDecoderFactory.NAME), renderer.videoDecoderFactories().map { it.name })

        val drawn = newBrowserFrame(32, 18, 0.0)
        val frame = WebCodecsVideoFrame(drawn, Generation(1), video("av1", AV1_RECORD))
        assertEquals(VideoSize(32, 18), frame.size)
        assertTrue(renderer.present(frame, 0), "the canvas draws a browser frame without the painter")
        assertTrue(isClosed(drawn), "the drawn frame was left open")
        assertEquals(1L, renderer.presentedFrames)

        renderer.close()
        val refused = newBrowserFrame(32, 18, 40_000.0)
        assertTrue(!renderer.present(WebCodecsVideoFrame(refused, Generation(1), video("av1", AV1_RECORD)), 0))
        assertTrue(isClosed(refused), "a refused frame was left open")
    }

    /** Frames the decoder has not handed over are closed by a flush and by a close. */
    @Test
    fun aFlushAndACloseCloseTheFramesTheDecoderStillHolds() = runTest {
        if (!webCodecsPresent()) return@runTest println("skipped: no WebCodecs here")
        val first = newBrowserFrame(16, 16, 0.0)
        val second = newBrowserFrame(16, 16, 33_000.0)
        val third = newBrowserFrame(16, 16, 66_000.0)
        val state = fakeDecoderState(first, second, third)
        val decoder = WebCodecsVideoDecoder(state, "av01.0.01M.08", HwdecStatus.Software, video("av1", AV1_RECORD))

        val taken = assertIs<WebCodecsVideoFrame>(decoder.receive())
        assertEquals(0L, taken.pts.micros)
        decoder.flush(Generation(2))
        assertTrue(isClosed(second) && isClosed(third), "a flush left frames open")
        assertTrue(!isClosed(first), "the frame already handed over belongs to its holder")
        taken.close()
        taken.close()
        assertTrue(isClosed(first))

        val late = newBrowserFrame(16, 16, 99_000.0)
        pushFrame(state, late)
        decoder.close()
        assertTrue(isClosed(late), "a close left a frame open")
        assertNull(decoder.receive())
    }

    /** The browser closes its decoder at one bad packet. The next keyframe plays in a new one (#1410). */
    @Test
    fun aDecoderClosedByOneBadPacketStartsAgainAtTheNextKeyframe() = runTest {
        val state = revivableState()
        val decoder = WebCodecsVideoDecoder(state, "avc1.42C028", HwdecStatus.Software, video("h264", AVC_RECORD))
        assertTrue(decoder.send(Packet(isKeyframe = true)))
        assertNotNull(decoder.receive()).close()
        failDecoder(state)
        assertTrue(decoder.send(Packet(isKeyframe = false)), "a packet before the keyframe is let go")
        assertNull(decoder.receive())
        assertTrue(decoder.send(Packet(isKeyframe = true)))
        assertNotNull(decoder.receive()).close()
        assertEquals(1L, decoder.damagedInputs)
        decoder.close()
    }

    @Test
    fun aDecoderThatFailsBeforeItsFirstPictureHasFailed() = runTest {
        val state = revivableState()
        val decoder = WebCodecsVideoDecoder(state, "avc1.42C028", HwdecStatus.Software, video("h264", AVC_RECORD))
        failDecoder(state)
        assertFailsWith<IllegalStateException> { decoder.send(Packet(isKeyframe = true)) }
        decoder.close()
    }

    private class Packet(override val isKeyframe: Boolean) : PlayerPacket {
        override val streamIndex: Int = 0
        override val pts: Pts = Pts(0)
        override val dts: Pts? = null
        override val duration: Pts? = null
        override val sizeBytes: Int = 4
        override val bytePosition: Long? = null
        override fun copyBytes(): ByteArray = ByteArray(4)
        override fun close() = Unit
    }

    private fun video(codec: String, extradata: ByteArray?) = PlayerStreamInfo(
        index = 0,
        kind = TrackKind.Video,
        codec = codec,
        videoSize = VideoSize(640, 360),
        codecExtradata = extradata,
    )

    private companion object {
        val AV1_RECORD = bytes(0x81, 0x01, 0x0c, 0x00)
        val AVC_RECORD = bytes(0x01, 0x42, 0xc0, 0x1e, 0xff, 0xe1, 0x00, 0x00)

        fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }
    }
}

@JsFun("(config) => config.hardwareAcceleration")
private external fun acceleration(config: JsAny): String

@JsFun("() => typeof OffscreenCanvas !== 'undefined'")
private external fun hasCanvas(): Boolean

@JsFun("(w, h) => new OffscreenCanvas(w, h)")
private external fun newCanvas(width: Int, height: Int): JsAny

@JsFun(
    """(w, h, timestamp) => {
      const c = new OffscreenCanvas(w, h);
      const g = c.getContext('2d');
      g.fillStyle = '#c04020';
      g.fillRect(0, 0, w, h);
      return new VideoFrame(c, { timestamp: timestamp });
    }""",
)
private external fun newBrowserFrame(width: Int, height: Int, timestamp: Double): JsAny

/** A frame whose stored pixels are [width] by [height] and whose shape the browser applied already. */
@JsFun(
    """(w, h, dw, dh) => new VideoFrame(new Uint8Array(w * h * 4),
      { format: 'RGBA', codedWidth: w, codedHeight: h, displayWidth: dw, displayHeight: dh, timestamp: 0 })""",
)
private external fun newStretchedFrame(width: Int, height: Int, displayWidth: Int, displayHeight: Int): JsAny

@JsFun("(c) => c.colorSpace ? [c.colorSpace.primaries, c.colorSpace.transfer, c.colorSpace.matrix, c.colorSpace.fullRange].join(' ') : 'none'")
private external fun colourOf(config: JsAny): String

@JsFun("(c) => c.optimizeForLatency === true")
private external fun asksForLowLatency(config: JsAny): Boolean

/** A closed `VideoFrame` reports no format. */
@JsFun("(f) => f.format === null")
private external fun isClosed(frame: JsAny): Boolean

/** The decoder's state with a stand-in for the browser decoder, holding [a], [b] and [c] as output. */
@JsFun(
    """(a, b, c) => ({
      config: {}, frames: [a, b, c], error: null, flushing: null, settled: false,
      decoder: { state: 'configured', decodeQueueSize: 0, reset() {}, configure() {}, close() { this.state = 'closed'; } },
    })""",
)
private external fun fakeDecoderState(a: JsAny, b: JsAny, c: JsAny): JsAny

/** A state whose stand-in decoder gives one picture for each packet and can be made again. */
@JsFun(
    """() => {
      globalThis.EncodedVideoChunk = globalThis.EncodedVideoChunk || class { constructor(init) { Object.assign(this, init); } };
      const s = { config: {}, frames: [], error: null, flushing: null, settled: false, decoder: null };
      s.open = () => {
        s.decoder = {
          state: 'configured', decodeQueueSize: 0, reset() {}, configure() {}, close() { this.state = 'closed'; },
          decode() { s.frames.push({ timestamp: 0, duration: null, displayWidth: 640, displayHeight: 360, close() {} }); },
        };
      };
      s.open();
      return s;
    }""",
)
private external fun revivableState(): JsAny

@JsFun("(s) => { s.decoder.state = 'closed'; s.error = 'Decoding error'; }")
private external fun failDecoder(state: JsAny)

@JsFun("(s, f) => { s.frames.push(f); }")
private external fun pushFrame(state: JsAny, frame: JsAny)
