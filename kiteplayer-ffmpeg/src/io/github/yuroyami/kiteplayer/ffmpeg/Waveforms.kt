package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.MediaType
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.TrackId
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlinx.coroutines.withContext

/**
 * A file drawn as [peaks] and [rms], one entry per bucket of [bucketDuration], both in 0..1 and
 * mono-mixed. A bucket nothing was decoded into reads zero in both. Two waveforms are equal when
 * every field is, the contents of both arrays included.
 */
public class Waveform(
    public val bucketDuration: Duration,
    public val peaks: FloatArray,
    public val rms: FloatArray,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is Waveform && bucketDuration == other.bucketDuration &&
            peaks.contentEquals(other.peaks) && rms.contentEquals(other.rms)

    override fun hashCode(): Int {
        var result = bucketDuration.hashCode()
        result = 31 * result + peaks.contentHashCode()
        return 31 * result + rms.contentHashCode()
    }

    override fun toString(): String =
        "Waveform(bucketDuration=$bucketDuration, peaks=${peaks.contentToString()}, " +
            "rms=${rms.contentToString()})"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        bucketDuration: Duration = this.bucketDuration,
        peaks: FloatArray = this.peaks,
        rms: FloatArray = this.rms,
    ): Waveform = Waveform(
        bucketDuration = bucketDuration,
        peaks = peaks,
        rms = rms,
    )
}

/** Audio apps draw the file. This decodes it into the shape they draw. */
public object Waveforms {

    /**
     * Decodes the primary audio stream, or [stream], into [buckets] equal time slices of peak
     * and RMS, the channels averaged to mono first. Reads the whole stream; seconds on a long
     * album, which it runs on the blocking-work dispatcher by itself, as [Thumbnails.at] does, so a
     * caller on the main thread may call it as it is (#923). Samples are placed by counting them from the start
     * at the stream's rate, so a file with gaps in its timeline draws them closed up.
     *
     * @throws IllegalArgumentException for [buckets] below one, an item with no such audio
     *         stream, or a stream whose duration is unknown and so cannot be divided
     * @throws io.github.yuroyami.kiteffmpeg.FFmpegException when the open or the decode fails
     */
    @Throws(Exception::class)
    public suspend fun of(item: MediaItem, buckets: Int = 1000, stream: TrackId? = null): Waveform =
        withContext(blockingWork) { waveformOf(item, buckets, stream) }

    private suspend fun waveformOf(item: MediaItem, buckets: Int, stream: TrackId?): Waveform {
        require(buckets > 0) { "buckets must be positive, was $buckets" }
        openSource(item).use { source ->
            val chosen = if (stream == null) {
                source.primaryAudio
            } else {
                source.streams.firstOrNull { it.index == stream.value && it.type == MediaType.Audio }
            } ?: throw IllegalArgumentException(
                if (stream == null) "${item.label} has no audio stream to draw" else "${item.label} has no audio stream $stream",
            )
            val durationMicros = chosen.durationMicros?.takeIf { it > 0 } ?: source.durationMicros?.takeIf { it > 0 }
                ?: throw IllegalArgumentException("${item.label} has no known duration to divide into buckets")

            val peaks = FloatArray(buckets)
            val squares = DoubleArray(buckets)
            val counts = IntArray(buckets)
            var samplesSoFar = 0L
            source.decodedFrames(chosen).collect { frame ->
                frame.use { decoded ->
                    val info = decoded.info
                    if (info.sampleCount == 0 || info.sampleRate <= 0) return@use
                    val floats = AudioSamples.toFloatInterleaved(decoded)
                    val channels = info.channelCount
                    for (sample in 0 until info.sampleCount) {
                        var mono = 0f
                        for (channel in 0 until channels) mono += floats[sample * channels + channel]
                        mono /= channels
                        val micros = (samplesSoFar + sample) * 1_000_000L / info.sampleRate
                        val bucket = (micros * buckets / durationMicros).toInt().coerceIn(0, buckets - 1)
                        val magnitude = abs(mono)
                        if (magnitude > peaks[bucket]) peaks[bucket] = magnitude
                        squares[bucket] += mono.toDouble() * mono
                        counts[bucket]++
                    }
                    samplesSoFar += info.sampleCount
                }
            }
            val rms = FloatArray(buckets) { if (counts[it] == 0) 0f else sqrt(squares[it] / counts[it]).toFloat() }
            return Waveform((durationMicros / buckets).microseconds, peaks, rms)
        }
    }
}
