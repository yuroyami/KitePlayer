package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.KiteFFmpegWeb
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.ofBytes
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.SubtitleDecoder
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The web build of FFmpeg decodes image subtitles and CEA-608 captions, one clip of each (#1166).
 * Only the browser half runs them, where the page serves the codec module.
 */
class WebSubtitleTest {

    @Test
    fun aBluRaySubtitleShowsItsPictureInTheBrowser() = inTheBrowser {
        val cues = decode(PGS_TRACK, "pictures.mkv", "hdmv_pgs_subtitle") { source, stream ->
            KiteFFmpegImageSubtitleDecoderFactory(source).create(stream)
        }
        val (shown, cleared) = cues.map { it as SubtitleCue.Bitmap }
        val region = shown.regions.single()
        assertEquals(listOf(100, 200, 4, 2), listOf(region.x, region.y, region.width, region.height))
        assertEquals(1920 to 1080, region.canvasWidth to region.canvasHeight)
        assertEquals(List(8) { (-1).toByte() }, region.bitmap.pixels.take(8), "the first two pixels are opaque white")
        assertEquals(emptyList(), cleared.regions, "the second set clears the picture")
        assertEquals(1_000_000L, cleared.startMicros - shown.startMicros)
    }

    @Test
    fun aCea608CaptionShowsItsTextInTheBrowser() = inTheBrowser {
        val cues = decode(CAPTION_TRACK, "captions.mov", "eia_608") { source, stream ->
            KiteFFmpegCaptionDecoderFactory(source).create(stream)
        }
        assertEquals(listOf("HELLO", ""), cues.map { (it as SubtitleCue.Text).plainText })
    }

    private fun inTheBrowser(test: suspend () -> Unit) = runTest {
        val setup = karmaMatrixConfig()?.split("\n")
        if (setup == null) {
            println("skipped: the web subtitle tests run only in the browser half, where the page serves the module")
            return@runTest
        }
        withContext(Dispatchers.Default) {
            KiteFFmpegWeb.load(setup.first())
            test()
        }
    }

    /** Every cue that the only subtitle track of [bytes] decodes to. */
    private suspend fun decode(
        bytes: ByteArray,
        label: String,
        codec: String,
        create: suspend (KiteFFmpegSource, PlayerStreamInfo) -> SubtitleDecoder?,
    ): List<SubtitleCue> {
        val source = KiteFFmpegSourceFactory().open(MediaItem.from(MediaIo.ofBytes(bytes), label)) as KiteFFmpegSource
        try {
            val stream = source.streams.single { it.kind == TrackKind.Subtitle }
            assertEquals(codec, stream.codec)
            source.selectStreams(setOf(stream.index))
            val decoder = assertNotNull(create(source, stream), "no decoder for $codec")
            val cues = ArrayList<SubtitleCue>()
            try {
                while (true) {
                    val packet = source.readPacket() ?: break
                    try {
                        decoder.send(packet)
                    } finally {
                        packet.close()
                    }
                    cues += decoder.receive()
                }
            } finally {
                decoder.close()
            }
            return cues
        } finally {
            source.close()
        }
    }
}
