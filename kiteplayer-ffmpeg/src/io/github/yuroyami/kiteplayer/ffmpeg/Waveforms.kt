package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.MediaType
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.TrackId
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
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
     * and RMS, the channels averaged to mono first. A stream whose codec changes along it is read
     * run after run, and a later stream run gives the sound in the language of the first (#706).
     * [stream] names a stream of the first run. Reads the whole stream; seconds on a long
     * album, which it runs on the blocking-work dispatcher by itself, as [Thumbnails.at] does, so a
     * caller on the main thread may call it as it is (#923). Samples are placed by counting them from the start
     * at the stream's rate, so a file with gaps in its timeline draws them closed up. The buckets
     * cover the sound that was read, not the length the file states or FFmpeg guesses (#1208).
     *
     * @throws IllegalArgumentException for [buckets] below one, an item with no such audio
     *         stream, or a stream that holds no sound and states no length
     * @throws io.github.yuroyami.kiteffmpeg.FFmpegException when the open or the decode fails
     * @throws io.github.yuroyami.kiteplayer.PlaybackException when the item's own reader fails during the open
     */
    @Throws(Exception::class)
    public suspend fun of(item: MediaItem, buckets: Int = 1000, stream: TrackId? = null): Waveform =
        withContext(blockingWork) { waveformOf(item, buckets, stream) }

    /**
     * [of] while it reads, for a bar that shows at once and fills in (#1723): the waveform so far a few times a second, and
     * the whole one last. The part that is not read yet is zero. Until the end the buckets cover the length that the file
     * states, so in a file that states none the shape moves together as it grows. It throws what [of] throws, and
     * reading stops when its collector does.
     */
    public fun filling(item: MediaItem, buckets: Int = 1000, stream: TrackId? = null): Flow<Waveform> = flow {
        emit(waveformOf(item, buckets, stream) { emit(it) })
    }.flowOn(blockingWork).conflate()

    private suspend fun waveformOf(item: MediaItem, buckets: Int, stream: TrackId?, part: (suspend (Waveform) -> Unit)? = null): Waveform {
        require(buckets > 0) { "buckets must be positive, was $buckets" }
        val slices = SoundSlices(buckets)
        var totalMicros = 0L
        var statedMicros: Long? = null
        var language: String? = null
        var told = TimeSource.Monotonic.markNow()
        // The buckets span every stream run, and each run's samples count from where it starts (#706).
        eachRun(item) { place, source ->
            val chosen = if (place.first) {
                if (stream == null) {
                    source.primaryAudio
                } else {
                    source.streams.firstOrNull { it.index == stream.value && it.type == MediaType.Audio }
                } ?: throw IllegalArgumentException(
                    if (stream == null) "${item.label} has no audio stream to draw" else "${item.label} has no audio stream $stream",
                )
            } else {
                source.laterRunAudio(language) ?: return@eachRun
            }
            if (place.first) {
                language = chosen.language
                // The runs are listed with their lengths, and one may have no sound.
                totalMicros = place.totalUs ?: 0L
                statedMicros = chosen.durationMicros?.takeIf { it > 0 } ?: source.durationMicros?.takeIf { it > 0 }
            }
            var samplesSoFar = 0L
            val planeBytes = PlaneBytes()
            source.decodedFrames(chosen).collect { frame ->
                frame.use { decoded ->
                    val info = decoded.info
                    if (info.sampleCount == 0 || info.sampleRate <= 0) return@use
                    val floats = planeBytes.of(decoded) { bytes, count -> decodeToFloat(bytes, info, byteCount = count) }
                    slices.add(place.atUs, samplesSoFar, info.sampleRate, floats, info.channelCount, info.sampleCount)
                    samplesSoFar += info.sampleCount
                    totalMicros = maxOf(totalMicros, place.atUs + samplesSoFar * 1_000_000L / info.sampleRate)
                }
                if (part != null && told.elapsedNow() >= PART_EVERY && totalMicros > 0L) {
                    part(slices.waveform(maxOf(totalMicros, statedMicros ?: 0L)))
                    told = TimeSource.Monotonic.markNow()
                }
            }
        }
        // A stream that held no sound at all is drawn silent, for as long as it says it is.
        if (totalMicros == 0L) {
            totalMicros = statedMicros ?: throw IllegalArgumentException("${item.label} holds no sound to divide into buckets")
        }
        return slices.waveform(totalMicros)
    }

    /** How often [filling] gives what it has. */
    private val PART_EVERY = 200.milliseconds
}

/**
 * The peaks and squares of a sound whose length is known only at its end (#1208), in slices of time
 * short enough that a fold into [buckets] places each to within a sixteenth of a bucket. The slices
 * start at a microsecond, and double whenever the sound outgrows them.
 */
internal class SoundSlices(private val buckets: Int) {
    private val capacity = (buckets.toLong() * SLICES_PER_BUCKET * 2).coerceAtMost(MAX_SLICES).toInt().coerceAtLeast(buckets)
    private val peaks = FloatArray(capacity)
    private val squares = DoubleArray(capacity)
    private val counts = LongArray(capacity)
    private var widthMicros = 1L

    /**
     * Takes the [count] sample frames of interleaved [samples], mixed to mono. The first is sample
     * [first] of a sound of [sampleRate] that starts at [startMicros]. The place of a slice's end is
     * worked out once for each slice, because a division for each sample took as long as the decode (#1875).
     */
    fun add(startMicros: Long, first: Long, sampleRate: Int, samples: FloatArray, channels: Int, count: Int) {
        var at = 0
        while (at < count) {
            val atMicros = startMicros + (first + at) * MICROS / sampleRate
            while (atMicros / widthMicros >= capacity) halve()
            val slice = (atMicros / widthMicros).toInt()
            // The first sample at or past the end of the slice, rounded up as its own time is rounded down.
            val endMicros = (slice + 1L) * widthMicros - startMicros
            val until = minOf((endMicros * sampleRate + MICROS - 1) / MICROS - first, count.toLong()).toInt()
            var peak = peaks[slice]
            var square = squares[slice]
            for (sample in at until until) {
                var mono = 0f
                for (channel in 0 until channels) mono += samples[sample * channels + channel]
                mono /= channels
                val magnitude = abs(mono)
                if (magnitude > peak || magnitude.isNaN()) peak = maxOf(peak, magnitude)
                square += mono.toDouble() * mono
            }
            peaks[slice] = peak
            squares[slice] = square
            counts[slice] += until - at
            at = until
        }
    }

    /** Joins each two slices into one of twice the length. */
    private fun halve() {
        for (into in 0 until (capacity + 1) / 2) {
            val left = into * 2
            val right = left + 1
            val paired = right < capacity
            peaks[into] = if (paired) maxOf(peaks[left], peaks[right]) else peaks[left]
            squares[into] = squares[left] + if (paired) squares[right] else 0.0
            counts[into] = counts[left] + if (paired) counts[right] else 0L
        }
        for (rest in (capacity + 1) / 2 until capacity) {
            peaks[rest] = 0f
            squares[rest] = 0.0
            counts[rest] = 0L
        }
        widthMicros *= 2
    }

    /** The slices folded into the buckets of a sound of [totalMicros]. */
    fun waveform(totalMicros: Long): Waveform {
        val bucketPeaks = FloatArray(buckets)
        val bucketSquares = DoubleArray(buckets)
        val bucketCounts = LongArray(buckets)
        for (slice in 0 until capacity) {
            if (counts[slice] == 0L) continue
            val bucket = (slice * widthMicros * buckets / totalMicros).coerceIn(0L, buckets - 1L).toInt()
            bucketPeaks[bucket] = maxOf(bucketPeaks[bucket], peaks[slice])
            bucketSquares[bucket] += squares[slice]
            bucketCounts[bucket] += counts[slice]
        }
        val rms = FloatArray(buckets) { if (bucketCounts[it] == 0L) 0f else sqrt(bucketSquares[it] / bucketCounts[it]).toFloat() }
        return Waveform(totalMicros.microseconds / buckets, bucketPeaks, rms)
    }

    private companion object {
        const val SLICES_PER_BUCKET = 16

        const val MICROS = 1_000_000L

        /** The most slices kept, about 20 MB of them. */
        const val MAX_SLICES = 1_000_000L
    }
}

/**
 * The sound a stream run after the first is read from: the stream in [language], the first run's
 * language, else the run's primary sound, or null for a run with none (#706).
 */
internal fun io.github.yuroyami.kiteffmpeg.MediaSource.laterRunAudio(language: String?): io.github.yuroyami.kiteffmpeg.StreamInfo? =
    language?.let { wanted -> streams.firstOrNull { it.type == MediaType.Audio && it.language == wanted } } ?: primaryAudio
