package io.github.yuroyami.kiteplayer.test

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.HwdecStatus
import io.github.yuroyami.kiteplayer.LiveWindow
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoSize
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.AudioDecoderFactory
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame
import io.github.yuroyami.kiteplayer.spi.SubtitleDecoder
import io.github.yuroyami.kiteplayer.spi.SubtitleDecoderFactory
import io.github.yuroyami.kiteplayer.spi.SubtitleFileParser
import io.github.yuroyami.kiteplayer.spi.SubtitleFileReading
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoDecoderFactory
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.subtitle.EastAsianText
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.SubtitleText
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlin.time.Duration.Companion.ZERO

private const val PICTURE_US = 40_000L
private const val KEYFRAME_US = 1_000_000L
private const val SAMPLE_RATE = 48_000
private const val SOUND_FRAMES = 960
private const val SOUND_US = 20_000L
private const val HELD = 3

/**
 * Opens the [TestMedia] that [find] names for an item.
 *
 * The engine's own tests have a backend of their own, `ScriptedBackend` in the tests of `kiteplayer-core`, and
 * it is apart on purpose (#1925): that one breaks the rules of a real file to test the engine, and this one keeps
 * them, so that an app's test sees what a well made film does.
 */
internal class TestBackend(private val waits: StateFlow<Boolean>, private val find: (MediaItem) -> TestMedia) : MediaBackend {

    val opened = mutableListOf<MediaItem>()

    override fun subtitleFileParser(): SubtitleFileParser = object : SubtitleFileParser {
        override fun parse(text: String, vttHint: Boolean): List<SubtitleCue> = SubtitleText.parse(text, vttHint)
        override fun decode(bytes: ByteArray, encoding: String): String? = EastAsianText.decode(bytes, encoding)
        override suspend fun parseOther(bytes: ByteArray, text: String, uri: String): SubtitleFileReading? = SubtitleText.parseBytes(bytes)
    }

    override suspend fun open(media: MediaItem): BackendSession {
        opened += media
        val found = find(media)
        if (found.openTakes > ZERO) delay(found.openTakes)
        waits.first { !it }
        found.failsToOpen?.let { throw unavailable(media.uri, it) }
        return Session(TestSource(media.uri, found, waits), found)
    }

    private class Session(override val source: TestSource, media: TestMedia) : BackendSession {
        override val videoDecoders: List<VideoDecoderFactory> = listOf(
            object : VideoDecoderFactory {
                override val name: String get() = "test"
                override suspend fun create(stream: PlayerStreamInfo, hwdec: HwdecPolicy): VideoDecoder? =
                    media.tracks[stream.index].size?.let(::Pictures)
            },
        )
        override val audioDecoders: List<AudioDecoderFactory> = listOf(
            object : AudioDecoderFactory {
                override val name: String get() = "test"
                override suspend fun create(stream: PlayerStreamInfo): AudioDecoder = Sounds()
            },
        )
        override val subtitleDecoders: List<SubtitleDecoderFactory> = listOf(
            object : SubtitleDecoderFactory {
                override val name: String get() = "test"
                override suspend fun create(stream: PlayerStreamInfo): SubtitleDecoder = Lines()
            },
        )

        override fun close() = source.close()
    }
}

private fun unavailable(uri: String, reason: SourceFailureReason) =
    PlaybackException(PlaybackError.SourceUnavailable(uri, null, "the test media says so", reason = reason))

/** Reads the packets of [media] in the order of their times, from where the last seek put it. */
private class TestSource(private val uri: String, private val media: TestMedia, private val waits: StateFlow<Boolean>) : PlayerMediaSource {

    /** Where each track goes on: a time for pictures and sound, and the number of the next cue for subtitles. */
    private val next = LongArray(media.tracks.size)
    private var selected: Set<Int> = emptySet()
    private val endUs = media.duration?.inWholeMicroseconds ?: Long.MAX_VALUE
    private val failsAtUs = media.failsAt?.inWholeMicroseconds ?: Long.MAX_VALUE

    override val streams: List<PlayerStreamInfo> = media.tracks.mapIndexed { index, track ->
        PlayerStreamInfo(
            index = index,
            kind = track.kind,
            codec = when (track.kind) {
                TrackKind.Video -> "h264"
                TrackKind.Audio -> "aac"
                TrackKind.Subtitle -> "subrip"
            },
            language = track.language,
            title = track.title,
            isDefault = track.isDefault,
            videoSize = track.size,
            frameRate = if (track.kind == TrackKind.Video) 25.0 else null,
            sampleRate = if (track.kind == TrackKind.Audio) SAMPLE_RATE else null,
            channels = if (track.kind == TrackKind.Audio) 2 else null,
            isSparse = track.kind == TrackKind.Subtitle,
        )
    }

    override val duration: Pts? get() = media.duration?.let { Pts(it.inWholeMicroseconds) }
    override val seekable: Boolean get() = media.seekable
    override val metadata: Map<String, String> get() = media.tags
    override val chapters: List<Chapter> get() = media.chapters
    override val timestampsMayJump: Boolean get() = false
    override val liveWindow: LiveWindow? get() = null

    override fun selectStreams(indices: Set<Int>) {
        selected = indices
    }

    private fun startOf(index: Int): Long {
        val track = media.tracks[index]
        return if (track.kind == TrackKind.Subtitle) track.cues.getOrNull(next[index].toInt())?.startMicros ?: Long.MAX_VALUE else next[index]
    }

    override suspend fun readPacket(): PlayerPacket? {
        waits.first { !it }
        // A line comes before the picture of its own time, as in a file.
        val index = selected.minWithOrNull(compareBy({ startOf(it) }, { media.tracks[it].kind != TrackKind.Subtitle })) ?: return null
        val startUs = startOf(index)
        if (startUs >= minOf(endUs, failsAtUs)) {
            if (failsAtUs < endUs) throw unavailable(uri, media.failsWith)
            return null
        }
        val track = media.tracks[index]
        return when (track.kind) {
            TrackKind.Subtitle -> {
                val cue = track.cues[next[index]++.toInt()]
                TestPacket(index, startUs, cue.endMicros - startUs, isKeyframe = true, cue)
            }
            TrackKind.Video -> TestPacket(index, startUs, PICTURE_US, isKeyframe = startUs % KEYFRAME_US == 0L).also { next[index] = startUs + PICTURE_US }
            TrackKind.Audio -> TestPacket(index, startUs, SOUND_US, isKeyframe = true).also { next[index] = startUs + SOUND_US }
        }
    }

    override suspend fun seekToKeyframe(target: Pts): Pts? {
        waits.first { !it }
        val landing = target.micros.coerceIn(0, endUs) / KEYFRAME_US * KEYFRAME_US
        media.tracks.forEachIndexed { index, track ->
            next[index] = if (track.kind == TrackKind.Subtitle) {
                // A line that began before still shows here.
                (track.cues.indexOfFirst { it.endMicros > landing }.takeIf { it >= 0 } ?: track.cues.size).toLong()
            } else {
                landing
            }
        }
        return Pts(landing)
    }

    override fun close() = Unit
}

private class TestPacket(
    override val streamIndex: Int,
    startUs: Long,
    lengthUs: Long,
    override val isKeyframe: Boolean,
    val cue: SubtitleCue? = null,
) : PlayerPacket {
    override val pts: Pts = Pts(startUs)
    override val dts: Pts get() = pts
    override val duration: Pts = Pts(lengthUs)
    override val sizeBytes: Int get() = 1_000
    override val bytePosition: Long? get() = null
    override fun copyBytes(): ByteArray = ByteArray(sizeBytes)
    override fun close() = Unit
}

/** What the decoders share: a short row of outputs, and the end of the stream. */
private class Row<T : AutoCloseable> {
    private val waiting = ArrayDeque<T>()
    private var ending = false
    var generation: Generation = Generation.Initial
        private set
    var isDrained: Boolean = false
        private set

    fun send(packet: PlayerPacket?, decode: (PlayerPacket) -> T): Boolean {
        if (waiting.size >= HELD) return false
        if (packet == null) ending = true else waiting += decode(packet)
        return true
    }

    fun receive(): T? = waiting.removeFirstOrNull().also { if (it == null && ending) isDrained = true }

    fun clear(newGeneration: Generation = generation) {
        waiting.forEach { it.close() }
        waiting.clear()
        generation = newGeneration
        ending = false
        isDrained = false
    }
}

private class Pictures(private val size: VideoSize) : VideoDecoder {
    private val row = Row<VideoFrame>()
    override val hardware: HwdecStatus get() = HwdecStatus.Software
    override val isDrained: Boolean get() = row.isDrained
    override suspend fun send(packet: PlayerPacket?): Boolean = row.send(packet) { GreyFrame(checkNotNull(it.pts), it.duration, size, row.generation) }
    override suspend fun receive(): VideoFrame? = row.receive()
    override suspend fun flush(newGeneration: Generation) = row.clear(newGeneration)
    override fun close() = row.clear()
}

/** A plain grey picture, which any renderer can read. */
private class GreyFrame(
    override val pts: Pts,
    override val duration: Pts?,
    override val size: VideoSize,
    override val generation: Generation,
) : SoftwareReadableFrame {
    override val pixelFormat: PlayerPixelFormat get() = PlayerPixelFormat.Yuv420p
    override val colorSpace: ColorSpaceInfo = ColorSpaceInfo.guessFor(size.width, size.height)
    override val hardwareSurface: HwSurfaceKind? get() = null
    override val planeCount: Int get() = 3
    override fun planeStride(index: Int): Int = if (index == 0) size.width else (size.width + 1) / 2
    override fun planeHeight(index: Int): Int = if (index == 0) size.height else (size.height + 1) / 2
    override fun copyPlane(index: Int, into: ByteArray, offset: Int) = into.fill(127, offset, offset + planeStride(index) * planeHeight(index))
    override fun close() = Unit
}

private class Sounds : AudioDecoder {
    private val row = Row<AudioBuffer>()
    override val outputFormat: AudioFormat = AudioFormat(SAMPLE_RATE, 2, SampleFormat.F32)
    override val isDrained: Boolean get() = row.isDrained
    override suspend fun send(packet: PlayerPacket?): Boolean = row.send(packet) { Silence(checkNotNull(it.pts), outputFormat, row.generation) }
    override suspend fun receive(): AudioBuffer? = row.receive()
    override suspend fun flush(newGeneration: Generation) = row.clear(newGeneration)
    override fun close() = row.clear()
}

private class Silence(override val pts: Pts, override val format: AudioFormat, override val generation: Generation) : AudioBuffer {
    override val frameCount: Int get() = SOUND_FRAMES
    override fun copyChannel(channel: Int, into: FloatArray, offset: Int) = into.fill(0f, offset, offset + frameCount)
    override fun close() = Unit
}

private class Lines : SubtitleDecoder {
    private val cues = mutableListOf<SubtitleCue>()

    override suspend fun send(packet: PlayerPacket?): Boolean {
        (packet as? TestPacket)?.cue?.let { cues += it }
        return true
    }

    override suspend fun receive(): List<SubtitleCue> = cues.toList().also { cues.clear() }
    override suspend fun flush(newGeneration: Generation) = cues.clear()
    override fun close() = cues.clear()
}
