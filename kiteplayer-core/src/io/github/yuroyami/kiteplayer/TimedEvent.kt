package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.id3Texts
import kotlin.time.Duration

/**
 * A timed event a stream announces (#702): an ad break, a programme boundary or any other moment
 * the stream's author marked, as the stream wrote it.
 *
 * The player reads them and reports them raw. It does not decide what an event means: a cue-out
 * tag, a splice or a date range of a given class means what the stream's author agreed with the
 * application, and the player only says when playback reaches it. Each kind keeps every field its
 * own format gives, so an application can read the meaning its partner gave it.
 *
 * [KitePlayer.timedEvents] holds the events of the current item that the player knows of, for an
 * application that draws them on its seek bar, and [PlayerEvent.TimedEventReached] announces each
 * one as playback reaches it, by the rules of [PlayerEvent.MarkerReached]: once when playback
 * crosses its [position], and again after a seek back over it. A seek that lands past an event
 * does not announce it.
 *
 * The kinds:
 *
 * - [HlsDateRange]: an HLS `EXT-X-DATERANGE` tag.
 * - [DashEvent]: a DASH event, from an `EventStream` of the manifest or an `emsg` box of a segment.
 * - [Scte35Splice]: a SCTE-35 splice information section of an MPEG transport stream.
 * - [TimedMetadata]: an ID3 tag inside an HLS segment or an MPEG transport stream.
 * - [PeriodStart]: the start of a Period of a DASH presentation that plays its Periods as one item.
 *
 * Each kind is a plain class, so that it can gain a property without a binary break. New kinds may
 * be added to this interface, so a `when` over it needs an `else` branch.
 */
public sealed interface TimedEvent {
    /**
     * Where the event is, on the item's timeline, as [KitePlayer.position] counts it. On
     * [io.github.yuroyami.kiteplayer.spi.PlayerPacket.newTimedEvents] it is on the source's own
     * timeline, the one its packets' timestamps use, and the player moves it onto the item's.
     */
    public val position: Duration

    /** How long the event lasts, or null when the stream states no length. */
    public val duration: Duration?

    /** [position] in milliseconds. For Java, which cannot read a [Duration]. */
    public val positionMillis: Long get() = position.inWholeMilliseconds
}

/**
 * An HLS `EXT-X-DATERANGE` tag (RFC 8216, section 4.3.2.7).
 *
 * The tag dates itself by the time of day, and the player places it on the item's timeline through
 * the `EXT-X-PROGRAM-DATE-TIME` tags of the media playlist, which RFC 8216 requires beside any date
 * range. A date range whose start the playlist's segments do not reach yet is placed after the last
 * segment, as far as the dates say.
 *
 * A live playlist may list the same date range again on each reload, and may add attributes to it
 * later, such as the `END-DATE` of a break that has ended. The player keeps one event for each
 * [id], the one it read last, and announces it once per pass over its [position].
 *
 * An interstitial, a date range of the class `com.apple.hls.interstitial`, is reported here like any
 * other, as its asset starts when the player plays it (see [PlayerConfig.interstitials]).
 *
 * @property id the `ID` attribute, unique within the playlist.
 * @property className the `CLASS` attribute, or null when the tag has none.
 * @property startDateMillis the `START-DATE`, in milliseconds since 1970 UTC.
 * @property duration the `DURATION` attribute, or else the time from `START-DATE` to `END-DATE`, or
 *   null when the tag states neither.
 * @property plannedDuration the `PLANNED-DURATION` attribute, the expected length of a range whose
 *   real length is not known yet, or null.
 * @property endOnNext true when the tag has `END-ON-NEXT=YES`: the range ends where the next one of
 *   its class starts.
 * @property attributes every attribute of the tag as it wrote it, the ones above included, with
 *   the quotes of a quoted string removed. `SCTE35-CMD`, `SCTE35-OUT` and `SCTE35-IN` stay in the
 *   hexadecimal text the tag gives. `X-ASSET-URI` and `X-ASSET-LIST` are the exception: a relative
 *   address comes resolved against the media playlist that holds the tag.
 */
public class HlsDateRange(
    override val position: Duration,
    public val id: String,
    public val className: String?,
    public val startDateMillis: Long,
    override val duration: Duration?,
    public val plannedDuration: Duration?,
    public val endOnNext: Boolean,
    public val attributes: Map<String, String>,
) : TimedEvent {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HlsDateRange) return false
        return position == other.position &&
            id == other.id &&
            className == other.className &&
            startDateMillis == other.startDateMillis &&
            duration == other.duration &&
            plannedDuration == other.plannedDuration &&
            endOnNext == other.endOnNext &&
            attributes == other.attributes
    }

    override fun hashCode(): Int {
        var result = position.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + className.hashCode()
        result = 31 * result + startDateMillis.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + plannedDuration.hashCode()
        result = 31 * result + endOnNext.hashCode()
        result = 31 * result + attributes.hashCode()
        return result
    }

    override fun toString(): String =
        "HlsDateRange(position=$position, id=$id, className=$className, startDateMillis=$startDateMillis, " +
            "duration=$duration, plannedDuration=$plannedDuration, endOnNext=$endOnNext, attributes=$attributes)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        position: Duration = this.position,
        id: String = this.id,
        className: String? = this.className,
        startDateMillis: Long = this.startDateMillis,
        duration: Duration? = this.duration,
        plannedDuration: Duration? = this.plannedDuration,
        endOnNext: Boolean = this.endOnNext,
        attributes: Map<String, String> = this.attributes,
    ): HlsDateRange = HlsDateRange(
        position = position,
        id = id,
        className = className,
        startDateMillis = startDateMillis,
        duration = duration,
        plannedDuration = plannedDuration,
        endOnNext = endOnNext,
        attributes = attributes,
    )
}

/**
 * A DASH event (ISO/IEC 23009-1, 5.10): an `Event` of an `EventStream` the manifest lists in a
 * Period, or an `emsg` box a segment carries, of a scheme the manifest declares with
 * `InbandEventStream`.
 *
 * The player keeps one event for each [schemeIdUri], [value] and [id], as the standard asks a
 * client to, so an `emsg` box that every segment of a stream repeats is announced once per pass.
 *
 * @property schemeIdUri the scheme that says what the event means.
 * @property value the `value` of the scheme, or null when it states none.
 * @property id the event's `id`, or null when it states none.
 * @property messageData the event's message as bytes: the `messageData` attribute or the text of
 *   the `Event` element in UTF-8 for an event of the manifest, decoded first when the event stream
 *   says it is Base64, and the `message_data` of an `emsg` box. Empty when the event has none. The
 *   array is the event's own, so do not change it.
 * @property inband true for an `emsg` box of a segment, false for an event of the manifest.
 */
public class DashEvent(
    override val position: Duration,
    override val duration: Duration?,
    public val schemeIdUri: String,
    public val value: String?,
    public val id: String?,
    public val messageData: ByteArray,
    public val inband: Boolean,
) : TimedEvent {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DashEvent) return false
        return position == other.position &&
            duration == other.duration &&
            schemeIdUri == other.schemeIdUri &&
            value == other.value &&
            id == other.id &&
            messageData.contentEquals(other.messageData) &&
            inband == other.inband
    }

    override fun hashCode(): Int {
        var result = position.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + schemeIdUri.hashCode()
        result = 31 * result + value.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + messageData.contentHashCode()
        result = 31 * result + inband.hashCode()
        return result
    }

    override fun toString(): String =
        "DashEvent(position=$position, duration=$duration, schemeIdUri=$schemeIdUri, value=$value, id=$id, " +
            "messageData=${messageData.size} bytes, inband=$inband)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        position: Duration = this.position,
        duration: Duration? = this.duration,
        schemeIdUri: String = this.schemeIdUri,
        value: String? = this.value,
        id: String? = this.id,
        messageData: ByteArray = this.messageData,
        inband: Boolean = this.inband,
    ): DashEvent = DashEvent(
        position = position,
        duration = duration,
        schemeIdUri = schemeIdUri,
        value = value,
        id = id,
        messageData = messageData,
        inband = inband,
    )
}

/**
 * A SCTE-35 splice information section (ANSI/SCTE 35) of an MPEG transport stream.
 *
 * [position] is where the splice takes effect: the `splice_time` of a `splice_insert` or a
 * `time_signal`, with the section's `pts_adjustment`, or, for a splice that is immediate or states
 * no time, where the section arrived. [duration] is the `break_duration` of a `splice_insert`
 * that states one. The player decodes nothing else: what the splice means, an advertisement going
 * out or coming back in or a programme boundary, is in [section].
 *
 * @property commandType the `splice_command_type`, one of the constants of the companion, or any
 *   other value the section states.
 * @property section the whole `splice_info_section`, from its `table_id` to its CRC, as the stream
 *   carried it. The array is the event's own, so do not change it.
 */
public class Scte35Splice(
    override val position: Duration,
    override val duration: Duration?,
    public val commandType: Int,
    public val section: ByteArray,
) : TimedEvent {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Scte35Splice) return false
        return position == other.position &&
            duration == other.duration &&
            commandType == other.commandType &&
            section.contentEquals(other.section)
    }

    override fun hashCode(): Int {
        var result = position.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + commandType
        result = 31 * result + section.contentHashCode()
        return result
    }

    override fun toString(): String =
        "Scte35Splice(position=$position, duration=$duration, commandType=$commandType, section=${section.size} bytes)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        position: Duration = this.position,
        duration: Duration? = this.duration,
        commandType: Int = this.commandType,
        section: ByteArray = this.section,
    ): Scte35Splice = Scte35Splice(
        position = position,
        duration = duration,
        commandType = commandType,
        section = section,
    )

    /** The values of `splice_command_type` that ANSI/SCTE 35 defines. */
    public companion object {
        public const val SPLICE_NULL: Int = 0x00
        public const val SPLICE_SCHEDULE: Int = 0x04
        public const val SPLICE_INSERT: Int = 0x05
        public const val TIME_SIGNAL: Int = 0x06
        public const val BANDWIDTH_RESERVATION: Int = 0x07
        public const val PRIVATE_COMMAND: Int = 0xFF
    }
}

/**
 * An ID3 tag that a stream carries at a moment of its timeline (#1416). A radio station names the song
 * with one, and a sports or an advertisement service marks a moment of the programme.
 *
 * @property duration how long the tag holds, for the few streams that state it, or null.
 * @property id3 the whole tag from its `ID3` header, as the stream carried it, for the frames that
 *   [texts] leaves out, such as `PRIV` and `GEOB`. The array is the event's own, so do not change it.
 */
public class TimedMetadata(
    override val position: Duration,
    override val duration: Duration?,
    public val id3: ByteArray,
) : TimedEvent {
    /**
     * The text frames of the tag by their identifier, such as `TIT2` for the title and `TPE1` for the
     * artist. A `TXXX` frame is under `TXXX:` and its description. Several values of one frame are
     * joined with a semicolon and a space. Empty when the tag has no text or cannot be read.
     */
    public val texts: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) { id3Texts(id3) }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TimedMetadata) return false
        return position == other.position && duration == other.duration && id3.contentEquals(other.id3)
    }

    override fun hashCode(): Int {
        var result = position.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + id3.contentHashCode()
        return result
    }

    override fun toString(): String = "TimedMetadata(position=$position, duration=$duration, texts=$texts, id3=${id3.size} bytes)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        position: Duration = this.position,
        duration: Duration? = this.duration,
        id3: ByteArray = this.id3,
    ): TimedMetadata = TimedMetadata(position = position, duration = duration, id3 = id3)
}

/**
 * The start of a Period of a DASH presentation whose Periods play as one item (#403), the boundary
 * a server that inserts advertisements into the stream draws around each one. The first Period
 * starts one too, at the start of the item.
 *
 * @property id the Period's `id`, or null when it has none.
 * @property start where the Period starts in the presentation, as the manifest states or implies it.
 * @property duration how long the Period lasts, or null when neither the manifest nor the Periods
 *   around it say.
 */
public class PeriodStart(
    override val position: Duration,
    public val id: String?,
    public val start: Duration,
    override val duration: Duration?,
) : TimedEvent {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PeriodStart) return false
        return position == other.position &&
            id == other.id &&
            start == other.start &&
            duration == other.duration
    }

    override fun hashCode(): Int {
        var result = position.hashCode()
        result = 31 * result + id.hashCode()
        result = 31 * result + start.hashCode()
        result = 31 * result + duration.hashCode()
        return result
    }

    override fun toString(): String = "PeriodStart(position=$position, id=$id, start=$start, duration=$duration)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        position: Duration = this.position,
        id: String? = this.id,
        start: Duration = this.start,
        duration: Duration? = this.duration,
    ): PeriodStart = PeriodStart(
        position = position,
        id = id,
        start = start,
        duration = duration,
    )
}
