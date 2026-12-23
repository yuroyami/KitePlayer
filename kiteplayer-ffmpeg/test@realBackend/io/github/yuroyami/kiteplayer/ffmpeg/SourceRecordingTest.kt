package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The FFmpeg source's recording, written from real media and read back. The house clip has a
 * keyframe every second.
 */
class SourceRecordingTest {

    @Test
    fun aRecordingStartsAtTheNextKeyframeAndHoldsWhatWasRead() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-keyframe.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            // Half a second in, so the file has to wait for the keyframe at one second.
            source.readUntil(500_000)
            source.startRecording(path)
            assertEquals(path, source.recordingPath)
            source.readUntil(3_000_000)
            source.stopRecording()
            assertNull(source.recordingPath)
        } finally {
            source.close()
        }

        val recorded = openSource(path)
        try {
            assertEquals(listOf(TrackKind.Video, TrackKind.Audio), recorded.streams.map { it.kind })
            val seconds = assertNotNull(recorded.duration, "the file must state its duration").micros / 1e6
            assertTrue(seconds in 1.5..2.5, "two seconds were recorded and the file holds $seconds")
            val video = recorded.streams.first { it.kind == TrackKind.Video }
            recorded.selectStreams(setOf(video.index))
            val first = assertNotNull(recorded.readPacket(), "the file holds no picture")
            first.use { assertTrue(it.isKeyframe, "the file must start on a keyframe") }
        } finally {
            recorded.close()
        }
    }

    @Test
    fun aRecordingHoldsEveryAudioAndSubtitleTrack() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-tracks.mkv")
        val source = openSource("$mediaDir/multitrack.mkv")
        val codecs = source.streams.map { it.codec }
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            source.readUntil(2_000_000)
            source.stopRecording()
        } finally {
            source.close()
        }

        val recorded = openSource(path)
        try {
            assertEquals(listOf("h264", "aac", "aac", "subrip", "subrip"), codecs)
            assertEquals(codecs, recorded.streams.map { it.codec })
        } finally {
            recorded.close()
        }
    }

    /**
     * A track selected while the recording runs is in the file. The copy streams were declared
     * from the streams selected at the start, and every packet of a later one was dropped (#868).
     */
    @Test
    fun aTrackSelectedDuringTheRecordingIsInTheFile() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-late-track.mkv")
        val source = openSource("$mediaDir/multitrack.mkv")
        val audio = source.streams.filter { it.kind == TrackKind.Audio }
        val video = source.streams.first { it.kind == TrackKind.Video }
        try {
            source.selectStreams(setOf(video.index, audio[0].index))
            source.startRecording(path)
            source.readUntil(1_000_000)
            source.selectStreams(setOf(video.index, audio[0].index, audio[1].index))
            source.readUntil(2_500_000)
            source.stopRecording()
        } finally {
            source.close()
        }

        val recorded = openSource(path)
        try {
            val second = recorded.streams.filter { it.kind == TrackKind.Audio }.getOrNull(1)
            assertNotNull(second, "the second sound track is not in the file: ${recorded.streams.map { it.codec }}")
            recorded.selectStreams(setOf(second.index))
            val packet = assertNotNull(recorded.readPacket(), "the second sound track holds no packet")
            packet.close()
        } finally {
            recorded.close()
        }
    }

    @Test
    fun aSubtitleFormatMatroskaCannotHoldIsLeftOut() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-movtext.mkv")
        val source = openSource("$mediaDir/movtext.mp4")
        val warnings = mutableListOf<PlaybackWarning>()
        source.onWarning = { warnings += it }
        try {
            assertEquals(listOf("h264", "aac", "mov_text"), source.streams.map { it.codec })
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            source.readUntil(2_000_000)
            source.stopRecording()
        } finally {
            source.close()
        }

        assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.RecordingStopped>())
        val recorded = openSource(path)
        try {
            assertEquals(listOf("h264", "aac"), recorded.streams.map { it.codec })
        } finally {
            recorded.close()
        }
    }

    /** With only the sound read, no keyframe of the picture ever comes, and the file held nothing (#1150). */
    @Test
    fun aRecordingOfTheSoundAloneHoldsIt() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-sound.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(setOf(source.streams.first { it.kind == TrackKind.Audio }.index))
            source.startRecording(path)
            source.readUntil(3_000_000)
            source.stopRecording()
        } finally {
            source.close()
        }
        val recorded = openSource(path)
        try {
            val seconds = assertNotNull(recorded.duration, "the file must state its duration").micros / 1e6
            assertTrue(seconds in 2.5..3.5, "three seconds were recorded and the file holds $seconds")
        } finally {
            recorded.close()
        }
    }

    @Test
    fun aRecordingWithNothingInItSaysSo() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val source = openSource("$mediaDir/sync1080p30.mp4")
        val warnings = mutableListOf<PlaybackWarning>()
        source.onWarning = { warnings += it }
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(recordingScratchPath("kiteplayer-recording-empty.mkv"))
            source.stopRecording()
        } finally {
            source.close()
        }
        assertTrue("nothing was recorded" in warnings.filterIsInstance<PlaybackWarning.RecordingStopped>().single().reason)
    }

    /** A camera's timecode track is data, which failed the file header and with it the recording (#1086). */
    @Test
    fun aDataStreamIsLeftOutAndTheRestIsRecorded() = runBlocking {
        assertEquals(listOf("mpeg4", "aac"), recordedCodecs("timecode.mov"))
    }

    /** A font travels with the subtitles that need it. */
    @Test
    fun aFileWithAFontIsRecorded() = runBlocking {
        assertEquals(listOf("h264", "ass"), recordedCodecs("typeset.mkv"))
    }

    /** The codecs of the tracks in a recording of the first two seconds of [name], which must not stop early. */
    private suspend fun recordedCodecs(name: String): List<String> {
        val mediaDir = formatMatrixMediaDir() ?: error("no testmedia directory")
        val path = recordingScratchPath("kiteplayer-recording-of-${name.substringBefore('.')}.mkv")
        val source = openSource("$mediaDir/$name")
        val warnings = mutableListOf<PlaybackWarning>()
        source.onWarning = { warnings += it }
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            source.readUntil(2_000_000)
            source.stopRecording()
        } finally {
            source.close()
        }
        assertEquals(emptyList(), warnings.filterIsInstance<PlaybackWarning.RecordingStopped>())
        val recorded = openSource(path)
        return try {
            recorded.streams.map { it.codec }
        } finally {
            recorded.close()
        }
    }

    @Test
    fun aSeekEndsTheRecordingWithAWarningAndLeavesAValidFile() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-seek.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        val warnings = mutableListOf<PlaybackWarning>()
        source.onWarning = { warnings += it }
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            source.readUntil(1_500_000)
            source.seekToKeyframe(Pts(6_000_000))
            assertNull(source.recordingPath, "a seek must end the recording")
            assertEquals(path, warnings.filterIsInstance<PlaybackWarning.RecordingStopped>().single().path)
            // Nothing read after the seek may reach the file.
            source.readUntil(8_000_000)
        } finally {
            source.close()
        }

        val recorded = openSource(path)
        try {
            val seconds = assertNotNull(recorded.duration, "the file must state its duration").micros / 1e6
            assertTrue(seconds in 1.0..2.0, "a second and a half was recorded and the file holds $seconds")
        } finally {
            recorded.close()
        }
    }

    @Test
    fun closingTheSourceFinishesTheFile() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-close.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        source.selectStreams(source.streams.map { it.index }.toSet())
        source.startRecording(path)
        source.readUntil(2_000_000)
        source.close()

        val recorded = openSource(path)
        try {
            val seconds = assertNotNull(recorded.duration, "the file must state its duration").micros / 1e6
            assertTrue(seconds in 1.5..2.5, "two seconds were recorded and the file holds $seconds")
        } finally {
            recorded.close()
        }
    }

    @Test
    fun aSecondStartIsRefusedAndTheFirstRecordingGoesOn() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val path = recordingScratchPath("kiteplayer-recording-first.mkv")
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            source.startRecording(path)
            assertFailsWith<IllegalStateException> {
                source.startRecording(recordingScratchPath("kiteplayer-recording-second.mkv"))
            }
            assertEquals(path, source.recordingPath)
        } finally {
            source.close()
        }
    }

    @Test
    fun aPathThatCannotBeCreatedIsRefused() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val source = openSource("$mediaDir/sync1080p30.mp4")
        try {
            source.selectStreams(source.streams.map { it.index }.toSet())
            assertFailsWith<IllegalArgumentException> {
                source.startRecording(recordingScratchPath("kiteplayer-no-such-directory/recording.mkv"))
            }
            assertNull(source.recordingPath)
        } finally {
            source.close()
        }
    }

    private suspend fun openSource(path: String): KiteFFmpegSource =
        KiteFFmpegSourceFactory().open(MediaItem(path)) as KiteFFmpegSource

    /** Reads and drops packets until one is timed at [micros] or later, or the media ends. */
    private suspend fun KiteFFmpegSource.readUntil(micros: Long) {
        while (true) {
            val packet = readPacket() ?: return
            val pts = packet.pts?.micros
            packet.close()
            if (pts != null && pts >= micros) return
        }
    }
}
