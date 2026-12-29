@file:OptIn(KiteFFmpegLowLevelApi::class)

package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.KiteFFmpegLowLevelApi
import io.github.yuroyami.kiteffmpeg.Rational
import io.github.yuroyami.kiteffmpeg.StreamInfo
import io.github.yuroyami.kiteffmpeg.Timecode
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.spi.FrameCounter
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The rate of a stream whose pictures all stand at its steps, or null (#1788). In a file that counts its pictures, the average
 * is over all of them, so one left out moves it away from the base rate. A Matroska file only states a rate, and can be wrong.
 */
internal fun StreamInfo.fixedRate(): Rational? {
    if (declaredFrameCount == null) return null
    val average = video?.frameRate?.takeIf { it.num > 0 && it.den > 0 } ?: return null
    val base = video?.baseFrameRate?.takeIf { it.num > 0 && it.den > 0 } ?: return null
    return average.takeIf { average.num.toLong() * base.den == base.num.toLong() * average.den && average.num < average.den * MOST_PICTURES }
}

private const val MOST_PICTURES = 1_000L

/** Counts the pictures of a film with a fixed [rate], the first at [firstUs] and [count] in all. */
internal class SteadyFrames(
    private val firstUs: Long,
    private val rate: Rational,
    private val count: Long,
    private val start: Timecode?,
) : FrameCounter {

    // A film of a day at 60000/1001 stays far below the largest Long: 8.64e10 * 6e4.
    private fun timeOf(number: Long): Long = firstUs + number * 1_000_000 * rate.den / rate.num

    override fun numberAt(micros: Long): Long {
        val number = (micros - firstUs + ROUNDING_US) * rate.num / (rate.den * 1_000_000L)
        return number.coerceAtLeast(0L)
    }

    override fun microsOf(number: Long): Long? {
        return if (number in 0 until count) timeOf(number) else null
    }

    override fun timecodeOf(number: Long): String? = start?.plus(number)?.toString()

    override fun numberOf(timecode: String): Long? {
        val start = start ?: return null
        // The file says whether numbers are skipped, whatever sign the caller wrote.
        val text = timecode.trim()
        val last = text.indexOfLast { it == ':' || it == ';' || it == '.' }
        if (last < 0) return null
        val wanted = Timecode.parse(text.replaceRange(last, last + 1, if (start.isDropFrame) ";" else ":"), start.rate) ?: return null
        // A film can run past midnight, and the timecode begins again there.
        val day = Timecode.ofFrame(-1, start.rate, start.isDropFrame).frameNumber + 1
        return (wanted.frameNumber - start.frameNumber).mod(day).takeIf { it < count }
    }

    companion object {
        /** Counts [times] by [rate] when each stands at its step, to the rounding of the file. */
        fun of(times: LongArray, rate: Rational, start: Timecode?): SteadyFrames? =
            SteadyFrames(times[0], rate, times.size.toLong(), start)
                .takeIf { steady -> times.indices.all { kotlin.math.abs(times[it] - steady.timeOf(it.toLong())) <= ROUNDING_US } }

        /** Matroska rounds a time to a millisecond. Two pictures of 240 a second are four apart. */
        private const val ROUNDING_US = 1_000L
    }
}

/** Counts pictures by the times of all of them, [times], in the order in which they show. */
internal class ListedFrames(private val times: LongArray) : FrameCounter {
    override fun numberAt(micros: Long): Long {
        var low = 0
        var high = times.size
        while (low < high) {
            val middle = (low + high) / 2
            if (times[middle] <= micros) low = middle + 1 else high = middle
        }
        return (low - 1).coerceAtLeast(0).toLong()
    }

    override fun microsOf(number: Long): Long? = if (number in times.indices) times[number.toInt()] else null

    override fun timecodeOf(number: Long): String? = null

    override fun numberOf(timecode: String): Long? = null
}

/**
 * Reads the time of every picture of stream [index] of [item] with an open of its own, on the timeline that the player has for
 * it. Null when a picture has no time.
 */
internal suspend fun listFrames(item: MediaItem, index: Int, start: Timecode?): FrameCounter? {
    val opened = openItem(item)
    try {
        val source = opened.source
        val stream = source.streams.firstOrNull { it.index == index } ?: return null
        val mapper = TimestampMapper(source.startTimeMicros)
        var times = LongArray(4_096)
        var count = 0
        source.openPacketReader(listOf(stream)).use { reader ->
            while (true) {
                if (count % 256 == 0) currentCoroutineContext().ensureActive()
                val at = (reader.read() ?: break).use { packet -> mapper.mapTimestamp(packet.ptsMicros)?.micros } ?: return null
                // A picture before the start is decoded for the others and never shown.
                if (at < 0) continue
                if (count == times.size) times = times.copyOf(count * 2)
                times[count++] = at
            }
        }
        if (count == 0) return null
        val sorted = times.copyOf(count).also { it.sort() }.distinct().toLongArray()
        val rate = stream.video?.frameRate?.takeIf { it.num > 0 && it.den > 0 }
        return rate?.let { SteadyFrames.of(sorted, it, start) } ?: ListedFrames(sorted)
    } finally {
        opened.input.close()
    }
}
