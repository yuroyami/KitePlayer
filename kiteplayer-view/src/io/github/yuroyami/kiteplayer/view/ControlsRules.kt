@file:OptIn(KitePlayerInternalApi::class, ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.StreamVariant
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.roundToInt
import kotlin.native.HiddenFromObjC
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/*
 * The rules of the default controls, once for every set of them (#1272): the Compose controls of
 * kiteplayer-compose-ui and the native ones of this module both draw what these answer.
 */

/** What a seek bar stands for: a whole item, or the window of a live stream (#1371). */
@KitePlayerInternalApi
@HiddenFromObjC
public class SeekSpan(public val start: Duration, public val end: Duration, public val live: Boolean) {
    public val length: Duration get() = end - start

    public fun fractionOf(at: Duration): Float = ((at - start) / length).toFloat().coerceIn(0f, 1f)

    /** The moment at [fraction], to the nearest millisecond: a Float carries noise in its last digits, which no seek needs. */
    public fun at(fraction: Float): Duration =
        if (fraction >= 1f) end else start + (length.inWholeMilliseconds * fraction.coerceIn(0f, 1f).toDouble()).roundToLong().milliseconds
}

/** The span of the seek bar, or null when there is nothing to place a position against. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun seekSpanOf(player: PlayerSnapshot, progress: Progress): SeekSpan? {
    player.duration?.takeIf { it > Duration.ZERO }?.let { return SeekSpan(Duration.ZERO, it, live = false) }
    return progress.liveWindow?.takeIf { it.edge > it.start }?.let { SeekSpan(it.start, it.edge, live = true) }
}

/** How far the picture is behind the live edge, or null when the item is no live stream with a window. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun behindLiveOf(player: PlayerSnapshot, progress: Progress): Duration? {
    val span = seekSpanOf(player, progress)?.takeIf { it.live } ?: return null
    return (span.end - progress.position).coerceAtLeast(Duration.ZERO)
}

/**
 * True when a stream [behind] its edge still counts as live. A player holds a few segments between
 * itself and the edge, and the newest one is listed only once it is whole.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun countsAsLive(behind: Duration): Boolean = behind < LiveSlack

private val LiveSlack: Duration = 30.seconds

/**
 * One scrub of a seek bar, and the steps of its keys. It reads the player through [snapshot],
 * [progress] and [position], and asks for a place through [seek], or for the live edge through
 * [seekToLive]. [changed] hears each new target, and null when the scrub ends.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public class SeekScrub(
    private val snapshot: () -> PlayerSnapshot,
    private val progress: () -> Progress,
    private val position: () -> Duration,
    private val seek: (Duration) -> Unit,
    private val seekToLive: () -> Unit,
    private val changed: (Duration?) -> Unit = {},
) {
    /** The item a scrub began on, with the span it had there: a live window moves on meanwhile. */
    private class Began(val media: MediaItem?, val queueIndex: Int, val from: Duration, val wasLive: Boolean, val span: SeekSpan)

    private var began: Began? = null

    /** Where the scrub would land, or null when no scrub runs. */
    public var target: Duration? = null
        private set

    public val running: Boolean get() = began != null

    /** The span the bar shows now: that of the scrub while one runs, and the player's otherwise. */
    public val span: SeekSpan? get() = began?.span ?: seekSpanOf(snapshot(), progress())

    public val seekable: Boolean get() = snapshot().seekable && span != null

    /** Starts a scrub at [fraction] of the span. Ignored when the item cannot seek. */
    public fun begin(fraction: Float) {
        endIfItemChanged()
        val player = snapshot()
        val span = span
        if (!player.seekable || span == null) return
        if (began == null) {
            val at = progress().position
            began = Began(player.media, player.queueIndex, at, span.live && countsAsLive(span.end - at), span)
        }
        moveTo(fraction)
    }

    /** Moves a running scrub to [fraction] of the span. Ignored when no scrub runs. */
    public fun move(fraction: Float) {
        if (endIfItemChanged() || began == null || !seekable) return
        moveTo(fraction)
    }

    /** Ends a scrub where it stands. The player is already on its way there. */
    public fun end() {
        if (began == null) return
        began = null
        target = null
        changed(null)
    }

    /** Ends a scrub and returns the player to where it was when the scrub started. */
    public fun cancel() {
        if (endIfItemChanged()) return
        val start = began ?: return
        val moved = target != null
        end()
        if (moved) if (start.wasLive) seekToLive() else seek(start.from)
    }

    /**
     * Ends the scrub when the player shows another item than the one it began on, and asks for
     * nothing (#1494): a place in the old item means nothing in the new one. True when it ended.
     * Call it for each new snapshot.
     */
    public fun endIfItemChanged(): Boolean {
        val start = began ?: return false
        val player = snapshot()
        if (player.media == start.media && player.queueIndex == start.queueIndex) return false
        end()
        return true
    }

    /** Jumps [delta] from the position, or from the target while a scrub runs. False when that moves nothing. */
    public fun step(delta: Duration): Boolean {
        endIfItemChanged()
        val span = span
        if (span == null || !seekable) return false
        val from = target ?: position()
        val to = (from + delta).coerceIn(span.start, span.end)
        if (to == from) return false
        if (began != null) moveTo(span.fractionOf(to)) else ask(to, span)
        return true
    }

    private fun moveTo(fraction: Float) {
        val span = span ?: return
        var to = span.at(fraction)
        // The end of an item under a held finger is the start of the next one, so a scrub stops
        // just short of it while there is a next one (#1494).
        if (!span.live && queueStep(snapshot(), 1)) to = to.coerceAtMost(span.end - minOf(EndMargin, span.length / 20))
        if (to == target) return
        target = to
        ask(to, span)
        changed(to)
    }

    private fun ask(to: Duration, span: SeekSpan) {
        if (span.live && to >= span.end) seekToLive() else seek(to)
    }

    private companion object {
        val EndMargin: Duration = 1.seconds
    }
}

/** How much of the span a drag across the whole picture stands for: all of it, or ten minutes of a longer one. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun pictureScrubShare(span: SeekSpan): Float = (minOf(PictureScrubSpan, span.length) / span.length).toFloat()

/** The most of an item a drag across the whole picture stands for. */
private val PictureScrubSpan: Duration = 10.minutes

/** What a finger on the picture that moved from where it went down is doing (#1373). */
@KitePlayerInternalApi
@HiddenFromObjC
public enum class PictureDrag {
    /** It has not moved far enough to say. */
    Undecided,

    /** It goes sideways, so it scrubs. */
    Scrubs,

    /** It goes up or down, so it belongs to whoever holds the player. */
    NotOurs,
}

/** Whether a finger that moved [dx] and [dy] scrubs, given the platform's [slop] in the same unit. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun pictureDrag(dx: Float, dy: Float, slop: Float): PictureDrag = when {
    dx * dx + dy * dy <= slop * slop -> PictureDrag.Undecided
    abs(dx) > abs(dy) -> PictureDrag.Scrubs
    else -> PictureDrag.NotOurs
}

/** True when the queue has an item one step in [direction], counting a queue that repeats as round. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun queueStep(player: PlayerSnapshot, direction: Int): Boolean {
    if (player.queue.size < 2 || player.queueIndex < 0) return false
    if (player.loop == LoopMode.All) return true
    // Next and previous follow the play order, which a shuffle changes.
    val order = player.queueOrder.ifEmpty { player.queue.indices.toList() }
    val place = order.indexOf(player.queueIndex)
    if (place < 0) return false
    return (place + direction) in order.indices
}

/**
 * The buffered ranges as fractions of [span]. When the player reports no ranges, as for HLS or
 * with the byte cache off, this is one range from the position to as far as the demuxer has read.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun bufferedFractions(progress: Progress, span: SeekSpan?): List<ClosedFloatingPointRange<Float>> {
    if (span == null) return emptyList()
    val ranges = progress.bufferedRanges.ifEmpty {
        if (progress.bufferedAhead > Duration.ZERO) listOf(progress.position..progress.position + progress.bufferedAhead) else emptyList()
    }
    return ranges.map { span.fractionOf(it.start)..span.fractionOf(it.endInclusive) }.filter { it.endInclusive > it.start }
}

/** The slider value for a player [volume]: its cube root, so the slider follows hearing. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun volumeLevelOf(volume: Float): Float = cbrt(volume.coerceIn(0f, 1f))

/** The player volume for a slider [level]: its cube. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun volumeOf(level: Float): Float = level.coerceIn(0f, 1f).let { it * it * it }

/** The commands that the entries of a menu give. */
@KitePlayerInternalApi
@HiddenFromObjC
public sealed interface MenuChoice {
    public class Track(public val kind: TrackKind, public val id: TrackId?) : MenuChoice {
        /** Off ends the second subtitle track of [player] too, and the player refuses one track in both places (#1385). */
        public fun endsSecondSubtitle(player: PlayerSnapshot): Boolean {
            val second = player.tracks.selectedSecondarySubtitle
            return kind == TrackKind.Subtitle && second != null && (id == null || id == second)
        }
    }
    public class Variant(public val index: Int?) : MenuChoice
    public class Speed(public val speed: Double) : MenuChoice
}

/** One entry of a menu. [key] stays the same for the same track, quality or speed while the list around it changes. */
@KitePlayerInternalApi
@HiddenFromObjC
public class MenuEntry(public val key: String, public val label: String, public val selected: Boolean, public val choice: MenuChoice)

/** The tracks of [kind], subtitles after an off entry. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun trackEntries(player: PlayerSnapshot, kind: TrackKind, words: PlayerControlsStrings): List<MenuEntry> {
    // Two subtitle tracks can show at once, and the menu marks both (#1385).
    val shown = listOfNotNull(player.tracks.selected(kind), player.tracks.selectedSecondarySubtitle.takeIf { kind == TrackKind.Subtitle })
    val tracks = player.tracks.all.filter { it.kind == kind }
    val names = distinctNames(tracks, words.trackName, trackDetails(words))
    val listed = tracks.mapIndexed { index, track ->
        MenuEntry("track:${track.id}", names[index], track.id in shown, MenuChoice.Track(kind, track.id))
    }
    if (kind != TrackKind.Subtitle || listed.isEmpty()) return listed
    return listOf(MenuEntry("off", words.subtitlesOff, shown.isEmpty(), MenuChoice.Track(kind, null))) + listed
}

/** The qualities, the best first, after an automatic entry. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun qualityEntries(player: PlayerSnapshot, words: PlayerControlsStrings): List<MenuEntry> {
    val variants = player.tracks.variants
    if (variants.isEmpty()) return emptyList()
    // A chosen variant is kept on the item; without one the player picks and steps by itself.
    val chosen = player.media?.demux?.variant?.takeIf { index -> variants.any { it.index == index } }
    val ranked = variants.sortedWith(compareByDescending<StreamVariant> { it.height ?: 0 }.thenByDescending { it.bitrate })
    val names = distinctNames(ranked, words.variantName, VariantDetails)
    return listOf(MenuEntry("automatic", words.automaticQuality, chosen == null, MenuChoice.Variant(null))) +
        ranked.mapIndexed { index, variant ->
            MenuEntry("variant:${variant.index}", names[index], variant.index == chosen, MenuChoice.Variant(variant.index))
        }
}

/** The speeds of [speeds] that a player takes. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun speedEntries(player: PlayerSnapshot, speeds: List<Double>, words: PlayerControlsStrings): List<MenuEntry> =
    speeds.filter { it >= KitePlayer.SPEED_MIN && it <= KitePlayer.SPEED_MAX }.map { speed ->
        MenuEntry("speed:$speed", words.speedName(speed), abs(speed - player.speed) < SPEED_MATCH, MenuChoice.Speed(speed))
    }

/** The speeds the speed menu offers. */
@KitePlayerInternalApi
@HiddenFromObjC
public val DefaultControlsSpeeds: List<Double> = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0)

/** Close enough to call a speed the one that plays: a speed set from text can carry rounding. */
private const val SPEED_MATCH = 1e-6

/**
 * The names of [items], no two of them equal when a detail can tell them apart (#1376). The first
 * detail of [details] that differs inside a group of equal names joins them, then the next one for
 * those still equal. What stays equal after all of them is numbered.
 */
private fun <T> distinctNames(items: List<T>, name: (T) -> String, details: List<(T) -> String?>): List<String> {
    val names = items.map(name).toMutableList()
    fun equalOnes() = names.indices.groupBy { names[it] }.values.filter { it.size > 1 }
    for (detail in details) {
        for (group in equalOnes()) {
            val found = group.map { detail(items[it]) }
            if (found.distinct().size < 2) continue
            group.forEachIndexed { place, index -> found[place]?.let { names[index] = "${names[index]}, $it" } }
        }
    }
    for (group in equalOnes()) group.forEachIndexed { place, index -> names[index] = "${names[index]} (${place + 1})" }
    return names
}

private fun trackDetails(words: PlayerControlsStrings): List<(TrackInfo) -> String?> = listOf(
    { track -> track.channels?.let(words.channelsName) },
    { track -> track.codec.takeIf { it.isNotEmpty() }?.uppercase() },
    { track -> track.bitrate?.takeIf { it > 0 }?.let(::bitrateText) },
)

private val VariantDetails: List<(StreamVariant) -> String?> = listOf(
    { variant -> if (variant.isStereo3d) "3D" else null },
    { variant -> variant.degrees?.let { "$it\u00B0" } },
    { variant -> supplementalName(variant.supplementalCodecs) ?: if (variant.hdr) "HDR" else null },
    { variant -> variant.frameRate?.let { "${it.roundToInt()} fps" } },
    { variant -> bitrateText(variant.bitrate) },
    { variant -> codecFamily(variant.codecs) },
)

/** What the codecs on top of an HDR picture are called, or null. */
private fun supplementalName(codecs: String?): String? {
    val names = codecs?.split(',')?.map { it.trim().lowercase() } ?: return null
    if (names.any { it.startsWith("dv") || it.startsWith("dav1") }) return "Dolby Vision"
    return if (names.any { it.substringAfter('/', "").split('/').any { brand -> brand.startsWith("cdm4") } }) "HDR10+" else null
}

/** The picture codec of an RFC 6381 list as a viewer may know it. */
private fun codecFamily(codecs: String?): String? {
    for (codec in codecs.orEmpty().split(',').map { it.trim().lowercase() }) {
        when (codec.substringBefore('.')) {
            "avc1", "avc3" -> return "H.264"
            "hvc1", "hev1" -> return "HEVC"
            "dvh1", "dvhe" -> return "Dolby Vision"
            "av01" -> return "AV1"
            "vp09", "vp9" -> return "VP9"
            "vvc1", "vvi1" -> return "VVC"
        }
    }
    return null
}

/** True when a play button offers play: the player was not asked to play, or its item failed. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun showsPlay(player: PlayerSnapshot): Boolean = !player.playRequested || player.status == PlaybackStatus.Failed

/** The buttons beside the transport, in the order a row shows them. */
@KitePlayerInternalApi
@HiddenFromObjC
public enum class SideButton { Mute, Audio, Subtitles, Quality, Speed, PictureInPicture, FullScreen }

/** What [placeSideButtons] answers: the buttons with a place of their own, and those one more menu holds. */
@KitePlayerInternalApi
@HiddenFromObjC
public class SideButtons(public val shown: List<SideButton>, public val inMore: List<SideButton>)

/**
 * Which of [wanted] have a place in [room], each [size] wide. When not all do, one place is kept for
 * the button of a menu that holds the rest, and the others go to the buttons a viewer needs most:
 * full screen, then the subtitles (#1497).
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun placeSideButtons(wanted: Collection<SideButton>, room: Float, size: Float): SideButtons =
    placeControls(wanted, emptyList(), room, topRoom = 0f, size).side

/**
 * What [placeControls] answers. The buttons of the application are named by their place in the list it
 * was given.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public class ControlsPlaces(
    /** The buttons of the player. */
    public val side: SideButtons,
    /** The application's buttons in the top row, in order. */
    public val top: List<Int>,
    /** The application's buttons in the bottom row, in order. */
    public val bottom: List<Int>,
    /** The application's buttons in the menu for more, from both rows. */
    public val inMore: List<Int>,
) {
    /** True when the menu for more holds something, so its button has a place. */
    public val hasMore: Boolean get() = side.inMore.isNotEmpty() || inMore.isNotEmpty()
}

/**
 * [placeSideButtons] with the buttons of the application among them, which stand in the rows [own]
 * names (#1772). The bottom row has [room] and the top row [topRoom]. An own button of the bottom row
 * keeps its place longer than the quality and the speed, and not as long as the audio, the subtitles
 * and full screen. One of the top row with no place there goes to the menu too.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun placeControls(
    wanted: Collection<SideButton>,
    own: List<PlayerControlsPlace>,
    room: Float,
    topRoom: Float,
    size: Float,
): ControlsPlaces {
    // A little over, so a width that is exactly enough does not lose a button to rounding.
    fun placesIn(width: Float) = ((width + 0.5f) / size).toInt().coerceAtLeast(0)
    val ordered = wanted.sorted()
    val (top, bottom) = own.indices.partition { own[it] == PlayerControlsPlace.Top }
    val onTop = top.take(placesIn(topRoom))
    val places = placesIn(room)
    if (ordered.size + bottom.size <= places && onTop.size == top.size) {
        return ControlsPlaces(SideButtons(ordered, emptyList()), onTop, bottom, emptyList())
    }
    // The menu for more takes one place of its own.
    var left = (places - 1).coerceAtLeast(0)
    val first = SideButtonsBeforeOwn.filter(ordered::contains).take(left).also { left -= it.size }
    val ownKept = bottom.take(left).also { left -= it.size }
    val kept = first + SideButtonsAfterOwn.filter(ordered::contains).take(left)
    return ControlsPlaces(
        SideButtons(ordered.filter { it in kept }, ordered.filterNot { it in kept }),
        onTop,
        ownKept,
        own.indices.filterNot { it in onTop || it in ownKept },
    )
}

/** Which buttons keep their place longest, before and after the application's own. */
private val SideButtonsBeforeOwn = listOf(SideButton.FullScreen, SideButton.Subtitles, SideButton.Audio)
private val SideButtonsAfterOwn = listOf(SideButton.Quality, SideButton.Speed, SideButton.PictureInPicture, SideButton.Mute)

/** The entry an application leaves this button out by, or null for one that shows only with an action. */
@KitePlayerInternalApi
@HiddenFromObjC
public val SideButton.standard: PlayerControlsStandardButton?
    get() = when (this) {
        SideButton.Mute -> PlayerControlsStandardButton.Volume
        SideButton.Audio -> PlayerControlsStandardButton.Audio
        SideButton.Subtitles -> PlayerControlsStandardButton.Subtitles
        SideButton.Quality -> PlayerControlsStandardButton.Quality
        SideButton.Speed -> PlayerControlsStandardButton.Speed
        SideButton.PictureInPicture, SideButton.FullScreen -> null
    }

/** What a key of a keyboard, a remote or a headset asks of the controls wherever the focus is (#1377). */
@KitePlayerInternalApi
@HiddenFromObjC
public enum class ControlsCommand { TogglePlay, Play, Pause, Next, Previous, Forward, Back }

/**
 * Whether the controls show the turning mark round the play button: the player opens, waits for data (#1375), or is
 * paused for a while and goes on by itself, as after a call (#1758).
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun isWaiting(player: PlayerSnapshot): Boolean =
    player.status == PlaybackStatus.Opening || player.status == PlaybackStatus.Buffering || player.resumesByItself

/** How long a wait lasts before the controls show it, so a short one flashes nothing. */
@KitePlayerInternalApi
@HiddenFromObjC
public val LoadingDelay: Duration = 500.milliseconds
