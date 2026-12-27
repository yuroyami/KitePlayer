package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.jsonText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO

/**
 * How the playback of one item went (#1539): how long the start took, how often it stopped to load, which
 * quality the viewer got, and why it ended.
 *
 * [PlayerEvent.ItemFinished] brings it when the item ends, and [KitePlayer.playbackSummary] reads the one of
 * the item that plays now. It holds no address, no title and no login, so a service can send it as it is:
 * [toJson] writes it.
 *
 * One value covers one showing of an item, from its open to its end. Each turn of a repeat is a showing of its
 * own, and so is what plays after a viewer seeks back from the end. A turn of an A-B loop is not, because
 * nothing ends there. Every moment of a showing counts in exactly one of [starting], [playing], [paused],
 * [loading], [seeking] and [adBreaks].
 */
public class PlaybackSummary(
    /** [MediaItem.id], or null when the item has none. */
    public val itemId: String? = null,
    /** The place of the item in the queue, counting from 0, or -1 outside a queue. */
    public val queueIndex: Int = -1,
    /** Why the showing ended, or null while it goes on. */
    public val end: SummaryEnd? = null,
    /** The kind of the [PlaybackError] that ended it, such as `SourceUnavailable`, or null. */
    public val error: String? = null,
    /** Why the source could not be read, when that is the [error]. */
    public val errorReason: SourceFailureReason? = null,
    /** True when the player opened the item while the one before it still played. */
    public val openedAhead: Boolean = false,
    /**
     * From the open to the first picture, or null when none showed, as for sound alone. Null too for an item
     * that goes on without an open: a turn of a repeat, or a clip of the file that already plays.
     */
    public val timeToFirstPicture: Duration? = null,
    /** The time until the item first played: the open, and the first wait for data. */
    public val starting: Duration = ZERO,
    /** The time it really played, whatever the speed. */
    public val playing: Duration = ZERO,
    /** The time the viewer had it paused. */
    public val paused: Duration = ZERO,
    /** The time it stood still to load, after it had played. A wait for a lost network counts too. */
    public val loading: Duration = ZERO,
    /** How often it stopped to load. */
    public val stops: Int = 0,
    /** The time spent on seeks while it was to play. */
    public val seeking: Duration = ZERO,
    /** How many seeks the app asked for that landed. A drag over the seek bar counts those that it reached. */
    public val seeks: Int = 0,
    /** The time that ad breaks played in its place (#1010). */
    public val adBreaks: Duration = ZERO,
    /** How long each quality played, in the order they first did. */
    public val qualities: List<QualityTime> = emptyList(),
    /** Pictures that came too late to show, and packets skipped for the same reason. */
    public val droppedPictures: Long = 0,
    /** The bytes read from the source, as [PlaybackStats.ioBytesTotal] counts them. */
    public val bytes: Long = 0,
) {
    /** [timeToFirstPicture] in milliseconds, or null. For Java, which cannot read a [Duration]. */
    public val timeToFirstPictureMillis: Long? get() = timeToFirstPicture?.inWholeMilliseconds

    /** [starting] in milliseconds. For Java, which cannot read a [Duration]. */
    public val startingMillis: Long get() = starting.inWholeMilliseconds

    /** [playing] in milliseconds. For Java, which cannot read a [Duration]. */
    public val playingMillis: Long get() = playing.inWholeMilliseconds

    /** [paused] in milliseconds. For Java, which cannot read a [Duration]. */
    public val pausedMillis: Long get() = paused.inWholeMilliseconds

    /** [loading] in milliseconds. For Java, which cannot read a [Duration]. */
    public val loadingMillis: Long get() = loading.inWholeMilliseconds

    /** [seeking] in milliseconds. For Java, which cannot read a [Duration]. */
    public val seekingMillis: Long get() = seeking.inWholeMilliseconds

    /** [adBreaks] in milliseconds. For Java, which cannot read a [Duration]. */
    public val adBreaksMillis: Long get() = adBreaks.inWholeMilliseconds

    /**
     * This summary as one JSON object on one line, with the names of the properties here and every time in
     * milliseconds. A property with no value is left out.
     */
    public fun toJson(): String = buildString {
        append('{')
        fun put(name: String, value: Any?) {
            if (value == null) return
            if (length > 1) append(',')
            append('"').append(name).append("\":").append(value)
        }
        put("itemId", itemId?.let(::jsonText))
        put("queueIndex", queueIndex)
        put("end", end?.let { jsonText(it.name) })
        put("error", error?.let(::jsonText))
        put("errorReason", errorReason?.let { jsonText(it.name) })
        put("openedAhead", openedAhead)
        put("timeToFirstPictureMillis", timeToFirstPictureMillis)
        put("startingMillis", startingMillis)
        put("playingMillis", playingMillis)
        put("pausedMillis", pausedMillis)
        put("loadingMillis", loadingMillis)
        put("stops", stops)
        put("seekingMillis", seekingMillis)
        put("seeks", seeks)
        put("adBreaksMillis", adBreaksMillis)
        put(
            "qualities",
            qualities.joinToString(",", "[", "]") { quality ->
                listOfNotNull(
                    quality.width?.let { "\"width\":$it" },
                    quality.height?.let { "\"height\":$it" },
                    quality.bitrate?.let { "\"bitrate\":$it" },
                    "\"playingMillis\":${quality.playingMillis}",
                ).joinToString(",", "{", "}")
            },
        )
        put("droppedPictures", droppedPictures)
        put("bytes", bytes)
        append('}')
    }

    private fun fields(): List<Any?> = listOf(
        itemId, queueIndex, end, error, errorReason, openedAhead, timeToFirstPicture, starting, playing, paused,
        loading, stops, seeking, seeks, adBreaks, qualities, droppedPictures, bytes,
    )

    override fun equals(other: Any?): Boolean = this === other || other is PlaybackSummary && fields() == other.fields()

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String = "PlaybackSummary(${toJson()})"
}

/** How long one quality of an item played, in a [PlaybackSummary]. */
public class QualityTime(
    /** The picture width in pixels, or null when it is not known. */
    public val width: Int?,
    /** The picture height in pixels, or null when it is not known. */
    public val height: Int?,
    /** The peak bitrate of the stream's variant in bits per second, or null for media with no variants. */
    public val bitrate: Long?,
    /** How long it played. */
    public val playing: Duration,
) {
    /** [playing] in milliseconds. For Java, which cannot read a [Duration]. */
    public val playingMillis: Long get() = playing.inWholeMilliseconds

    override fun equals(other: Any?): Boolean = this === other || other is QualityTime &&
        width == other.width && height == other.height && bitrate == other.bitrate && playing == other.playing

    override fun hashCode(): Int = listOf(width, height, bitrate, playing).hashCode()

    override fun toString(): String = "QualityTime(width=$width, height=$height, bitrate=$bitrate, playing=$playing)"
}

/** Why one showing of an item ended, in a [PlaybackSummary]. */
public enum class SummaryEnd {
    /** It played to its end. */
    Ended,

    /** The app stopped or closed the player. */
    Stopped,

    /** Another item took its place before it ended. */
    Replaced,

    /** An error ended it. */
    Failed,

    /** The player opened it ahead and threw it away, so nobody saw it. Its [PlaybackSummary.bytes] were read for nothing. */
    NeverShown,
}
