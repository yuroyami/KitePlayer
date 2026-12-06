package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.ofBytes
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueLayout
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.WebVttParser
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * FFmpeg's WebVTT reader keeps each cue's settings as packet side data, not in the cue text, so
 * a cue read through FFmpeg is placed only when the decoder reads that side data (#890).
 */
class WebVttSideDataTest {

    private val vtt = """
        WEBVTT

        intro
        00:00:01.000 --> 00:00:02.000 align:start position:20% line:10% size:50%
        Near the top

        00:00:03.000 --> 00:00:04.000
        At the bottom
    """.trimIndent() + "\n"

    @Test
    fun aCueReadThroughFFmpegIsPlacedAsInTheFile() {
        val cues = decode(vtt.encodeToByteArray())
        assertEquals(2, cues.size, "two cues: $cues")
        val top = cues[0]
        assertEquals(CueAlignment.TopLeft, top.layout.alignment, "align:start with line:10% is the top left")
        assertEquals(0.1f, assertNotNull(top.layout.positionY), 1e-6f)
        assertEquals(CueLayout(), cues[1].layout, "a cue with no settings keeps the default place")
        // The packet path places each cue exactly as the file parser does.
        assertEquals(WebVttParser.parse(vtt).map { it.layout }, cues.map { it.layout })
    }

    private fun decode(bytes: ByteArray): List<SubtitleCue.Text> = runBlocking {
        val item = MediaItem.from(MediaIo.ofBytes(bytes), label = "subtitles.vtt")
        val source = KiteFFmpegSourceFactory().open(item) as KiteFFmpegSource
        try {
            val stream = assertNotNull(source.streams.firstOrNull { it.kind == TrackKind.Subtitle }, "no subtitle stream")
            assertEquals("webvtt", stream.codec)
            source.selectStreams(setOf(stream.index))
            val decoder = assertNotNull(KiteFFmpegSubtitleDecoderFactory().create(stream))
            val cues = ArrayList<SubtitleCue.Text>()
            try {
                while (true) {
                    val packet = source.readPacket() ?: break
                    try {
                        decoder.send(packet)
                    } finally {
                        packet.close()
                    }
                    cues += decoder.receive().filterIsInstance<SubtitleCue.Text>()
                }
            } finally {
                decoder.close()
            }
            cues
        } finally {
            source.close()
        }
    }
}
