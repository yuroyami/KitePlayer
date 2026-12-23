package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.from
import io.github.yuroyami.kiteplayer.ofBytes
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A caption track of its own decodes to text cues, each screen as it is sent (#542). The MOV's only
 * track is EIA-608 (c608), made with ffmpeg from Scenarist SCC lines that pop up HELLO at 0.33 s and
 * erase it at 1.33 s; a last line of padding keeps the erase in the file, because the MOV muxer
 * drops a final packet that has no duration.
 */
class CaptionTrackTest {

    @Test
    fun anEia608TrackShowsEachScreenFromThePacketThatChangedIt() = runBlocking {
        val item = MediaItem.from(MediaIo.ofBytes(CAPTION_TRACK), label = "captions.mov")
        val source = KiteFFmpegSourceFactory().open(item) as KiteFFmpegSource
        try {
            val stream = assertNotNull(source.streams.firstOrNull { it.kind == TrackKind.Subtitle }, "no caption stream")
            assertEquals("eia_608", stream.codec)
            source.selectStreams(setOf(stream.index))
            val decoder = assertNotNull(KiteFFmpegCaptionDecoderFactory(source).create(stream))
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
            // HELLO from its end of caption until the next screen, and the erase a second later,
            // which clears it.
            val screens = cues.map { it as SubtitleCue.Text }
            assertEquals(listOf("HELLO", ""), screens.map { it.plainText }, "$screens")
            assertEquals(1_000_000L, screens[1].startMicros - screens[0].startMicros, "the erase comes a second after the caption")
            assertTrue(screens.all { it.endMicros == SubtitleCue.OPEN_END }, "each screen holds until the next: $screens")
        } finally {
            source.close()
        }
    }

    @Test
    fun aCaptionNothingErasesShowsAtItsPacketAndHoldsToTheEnd() = runBlocking {
        // HELLO pops up at one second and nothing erases it. Buffered, only the drain at the end
        // of the stream gave it (#480); in real time its packet does, and the drain adds nothing.
        val item = MediaItem.from(MediaIo.ofBytes(HELD_CAPTION.encodeToByteArray()), label = "held.scc")
        val source = KiteFFmpegSourceFactory().open(item) as KiteFFmpegSource
        try {
            val stream = assertNotNull(source.streams.firstOrNull { it.kind == TrackKind.Subtitle }, "no caption stream")
            assertEquals("eia_608", stream.codec)
            source.selectStreams(setOf(stream.index))
            val decoder = assertNotNull(KiteFFmpegCaptionDecoderFactory(source).create(stream))
            try {
                val decoded = ArrayList<SubtitleCue>()
                while (true) {
                    val packet = source.readPacket() ?: break
                    try {
                        decoder.send(packet)
                    } finally {
                        packet.close()
                    }
                    decoded += decoder.receive()
                }
                val caption = decoded.single() as SubtitleCue.Text
                assertEquals("HELLO", caption.plainText)
                assertEquals(SubtitleCue.OPEN_END, caption.endMicros, "the caption holds to the end")
                assertTrue(decoder.send(null))
                assertEquals(emptyList(), decoder.receive(), "the drain has nothing more to give")
            } finally {
                decoder.close()
            }
        } finally {
            source.close()
        }
    }

    private companion object {
        /** One pop-on caption, HELLO at one second, that nothing erases, as Scenarist SCC text. */
        const val HELD_CAPTION =
            "Scenarist_SCC V1.0\n\n00:00:01:00\t9420 9420 94ae 94ae 9440 9440 c845 4c4c 4f80 942f 942f\n\n"
    }
}
