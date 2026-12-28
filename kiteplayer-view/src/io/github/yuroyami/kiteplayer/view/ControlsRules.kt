@file:OptIn(KitePlayerInternalApi::class, ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.LoopMode
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.SleepTimer
import io.github.yuroyami.kiteplayer.StreamVariant
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackInfo
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.VideoTransform
import io.github.yuroyami.kiteplayer.internal.itemAlbum
import io.github.yuroyami.kiteplayer.internal.itemArtist
import io.github.yuroyami.kiteplayer.internal.itemTitle
import io.github.yuroyami.kiteplayer.internal.viewerMayGoBack
import io.github.yuroyami.kiteplayer.internal.viewerMayLeave
import io.github.yuroyami.kiteplayer.internal.viewerMaySeek
import io.github.yuroyami.kiteplayer.internal.viewerPlace
import io.github.yuroyami.kiteplayer.internal.viewerTopSpeed
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.ceil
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

    public val seekable: Boolean get() = viewerMaySeek(snapshot()) && span != null

    /** Starts a scrub at [fraction] of the span. Ignored when the item cannot seek. */
    public fun begin(fraction: Float) {
        endIfItemChanged()
        val player = snapshot()
        val span = span
        if (!viewerMaySeek(player) || span == null) return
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
        val to = viewerPlace(snapshot(), progress(), from, (from + delta).coerceIn(span.start, span.end))
        if (to == null || to == from) return false
        if (began != null) moveTo(span.fractionOf(to)) else ask(to, span)
        return true
    }

    private fun moveTo(fraction: Float) {
        val span = span ?: return
        var to = span.at(fraction)
        // The end of an item under a held finger is the start of the next one, so a scrub stops
        // just short of it while there is a next one (#1494).
        if (!span.live && queueStep(snapshot(), 1)) to = to.coerceAtMost(span.end - minOf(EndMargin, span.length / 20))
        // Under a rule against jumps ahead, a scrub stops at the furthest place seen (#1810).
        to = viewerPlace(snapshot(), progress(), position(), to) ?: return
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

    /** It goes up or down where that changes the brightness or the volume (#1622). */
    Levels,
}

/**
 * Whether a finger that moved [dx] and [dy] scrubs, given the platform's [slop] in the same unit. With [levels] a
 * steep one changes a level, and one between the two directions does nothing.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun pictureDrag(dx: Float, dy: Float, slop: Float, levels: Boolean = false): PictureDrag = when {
    dx * dx + dy * dy <= slop * slop -> PictureDrag.Undecided
    abs(dx) > abs(dy) -> PictureDrag.Scrubs
    levels && abs(dy) > 1.5f * abs(dx) -> PictureDrag.Levels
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

/** True when the next button does something, which an item that must be seen first may forbid (#1810). */
@KitePlayerInternalApi
@HiddenFromObjC
public fun canGoNext(player: PlayerSnapshot, progress: Progress): Boolean = queueStep(player, 1) && viewerMayLeave(player, progress)

/** True when the previous button does something: the item can start again, or the queue has one before it. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun canGoPrevious(player: PlayerSnapshot, progress: Progress): Boolean =
    (player.seekable || queueStep(player, -1)) && viewerMayGoBack(player, progress)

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

    /** A chapter, by the place it starts at. */
    public class ChapterAt(public val start: Duration) : MenuChoice

    /** A way to fill the player, with the shape of the picture, or null for its own. */
    public class PictureSize(public val scale: VideoScale, public val aspect: Float?) : MenuChoice

    /** A sleep timer, or null for none. */
    public class Sleep(public val timer: SleepTimer?) : MenuChoice

    /** What is so already. */
    public data object Keep : MenuChoice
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
    speeds.filter { it >= KitePlayer.SPEED_MIN && it <= viewerTopSpeed(player) }.map { speed ->
        MenuEntry("speed:$speed", words.speedName(speed), abs(speed - player.speed) < SPEED_MATCH, MenuChoice.Speed(speed))
    }

/** What the row at the top of the controls calls the item (#1771), or null with nothing open. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun titleOf(player: PlayerSnapshot): String? = if (player.media == null) null else player.itemTitle()?.takeIf { it.isNotBlank() }

/** The second line of that row: who plays the item, else the album or the series it is in. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun subtitleOf(player: PlayerSnapshot): String? =
    listOf(player.itemArtist(), player.itemAlbum()).firstOrNull { !it.isNullOrBlank() && it != titleOf(player) }

/** The least height of a player, in the units of a finger, that shows a title in a row of its own. */
@KitePlayerInternalApi
@HiddenFromObjC
public const val TITLE_LEAST_HEIGHT: Float = 240f

/** The room a title keeps beside the buttons of its row. */
@KitePlayerInternalApi
@HiddenFromObjC
public const val TITLE_LEAST_WIDTH: Float = 96f

/** Whether a player as high as [height] shows the title: a low one does only when the row is there anyway. */
internal fun PlayerControlsSnapshot.showsTitleAt(height: Float): Boolean =
    title != null && (height >= TITLE_LEAST_HEIGHT || canGoBack || buttons.any { it.place == PlayerControlsPlace.Top })

/** The place in the list of the chapter that plays at [position], or -1 for none. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun chapterIndexAt(player: PlayerSnapshot, position: Duration): Int = player.chapters.indexOfLast { chapter ->
    val end = chapter.end
    chapter.start <= position && (end == null || position < end)
}

/** The title of the chapter at [position] for the seek bar, or null where there is none (#1619). */
@KitePlayerInternalApi
@HiddenFromObjC
public fun chapterTitleAt(player: PlayerSnapshot, position: Duration): String? =
    player.chapters.getOrNull(chapterIndexAt(player, position))?.title?.takeIf { it.isNotBlank() }

/**
 * Where the next chapter begins, or for a negative [by] the present one, and the one before it within its
 * first three seconds. Null when there is none.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun chapterStep(player: PlayerSnapshot, position: Duration, by: Int): Duration? {
    if (!viewerMaySeek(player)) return null
    val starts = player.chapters.map { it.start }
    return if (by > 0) starts.firstOrNull { it > position } else starts.lastOrNull { it <= position - 3.seconds } ?: starts.firstOrNull()
}

/** The chapters, the one at [position] marked. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun chapterEntries(player: PlayerSnapshot, position: Duration, words: PlayerControlsStrings): List<MenuEntry> {
    if (!viewerMaySeek(player)) return emptyList()
    val now = chapterIndexAt(player, position)
    return player.chapters.mapIndexed { index, chapter ->
        MenuEntry("chapter:$index", words.chapterName(chapter), index == now, MenuChoice.ChapterAt(chapter.start))
    }
}

/** Where chapters begin on a seek bar that stands for [span], as fractions of it, without the one at its start. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun chapterMarks(player: PlayerSnapshot, span: SeekSpan?): List<Float> {
    if (span == null || span.live) return emptyList()
    return player.chapters.map { it.start }.filter { it > span.start && it < span.end }.map(span::fractionOf).distinct().sorted()
}

/** Where the markers that ask for a dot stand on a seek bar that stands for [span], as fractions of it. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun markerDots(player: PlayerSnapshot, span: SeekSpan?): List<Float> {
    if (span == null || span.live) return emptyList()
    return player.markers.filter { it.showsOnSeekBar && it.position in span.start..span.end }.map { span.fractionOf(it.position) }
}

/**
 * The [marks] a bar can show with [least] of its length between two of them. When that would leave out
 * more than half, the bar shows none, because the rest would say nothing about the chapters.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun readableMarks(marks: List<Float>, least: Float): List<Float> {
    val kept = mutableListOf<Float>()
    for (mark in marks) if (mark - (kept.lastOrNull() ?: 0f) >= least && 1f - mark >= least) kept += mark
    return if (kept.size * 2 >= marks.size) kept else emptyList()
}

/** The ways the picture fills the player. Empty for an item with no picture. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun pictureSizeEntries(player: PlayerSnapshot, words: PlayerControlsStrings): List<MenuEntry> {
    if (player.videoSize == null) return emptyList()
    val aspect = player.videoTransform.aspectOverride
    fun own(key: String, label: String, scale: VideoScale) =
        MenuEntry("size:$key", label, aspect == null && player.videoScale == scale, MenuChoice.PictureSize(scale, null))
    return listOf(
        own("fit", words.pictureFit, VideoScale.Fit),
        own("fill", words.pictureFill, VideoScale.Fill),
        own("stretch", words.pictureStretch, VideoScale.Stretch),
    ) + PictureShapes.map { (label, shape) ->
        MenuEntry("size:$label", label, aspect != null && abs(aspect - shape) < 0.01f, MenuChoice.PictureSize(VideoScale.Fit, shape))
    }
}

private val PictureShapes: List<Pair<String, Float>> = listOf("16:9" to 16f / 9f, "4:3" to 4f / 3f, "21:9" to 64f / 27f)

/** The framing of the picture after a viewer chose [choice]: a zoom and a shift of before are gone, and a turn stays. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun framingFor(choice: MenuChoice.PictureSize, now: VideoTransform): VideoTransform =
    now.copy(aspectOverride = choice.aspect, zoom = 1f, panX = 0f, panY = 0f)

/**
 * A pinch over the picture (#1625). It goes from the whole picture to one that fills the player, and past
 * that it zooms, up to four times. The two sizes hold the picture a little, so it settles on them.
 *
 * Made when the second finger comes down, with the width over height of the player.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public class PicturePinch private constructor(
    private val fillsAt: Float,
    private val from: Float,
    private var scale: VideoScale,
    private val framing: VideoTransform,
) {
    private var zoom: Float = framing.zoom

    /**
     * The fingers are [factor] times as far apart as at the start. Asks for a new way to fill the player
     * through [setScale] and for a new framing through [setFraming], and only for what changed.
     */
    public fun move(factor: Float, setScale: (VideoScale) -> Unit, setFraming: (VideoTransform) -> Unit) {
        if (!factor.isFinite() || factor <= 0f) return
        val size = from * factor
        val fits = if (fillsAt < 1.05f) size < 1.1f else size < (1f + fillsAt) / 2f
        val nextScale = if (fits) VideoScale.Fit else VideoScale.Fill
        val wanted = if (fits || size <= fillsAt * 1.1f) 1f else (size / fillsAt).coerceAtMost(4f)
        // Hundredths, so a finger that trembles asks for nothing new.
        val nextZoom = (wanted * 100).roundToInt() / 100f
        if (nextScale != scale) setScale(nextScale)
        scale = nextScale
        if (nextZoom != zoom) setFraming(framing.copy(zoom = nextZoom, panX = 0f, panY = 0f))
        zoom = nextZoom
    }

    public companion object {
        /** A pinch of the picture of [player], or null when there is no picture to change. */
        public fun begin(player: PlayerSnapshot, playerAspect: Float): PicturePinch? {
            val shape = player.shownAspect?.takeIf { it > 0f } ?: return null
            if (player.videoSize == null || !playerAspect.isFinite() || playerAspect <= 0f) return null
            val fillsAt = maxOf(shape / playerAspect, playerAspect / shape)
            val zoom = player.videoTransform.zoom
            val from = if (player.videoScale == VideoScale.Fit) zoom else fillsAt * zoom
            return PicturePinch(fillsAt, from, player.videoScale, player.videoTransform)
        }
    }
}

/** The choices of the sleep timer, with how long a running one still has (#1627). */
@KitePlayerInternalApi
@HiddenFromObjC
public fun sleepEntries(player: PlayerSnapshot, progress: Progress, words: PlayerControlsStrings): List<MenuEntry> {
    if (player.media == null) return emptyList()
    val timer = player.sleepTimer
    val left = progress.sleepTimeLeft
    val leftText = sleepMinutesLeft(progress)?.let(words.sleepLeft)
    fun named(name: String, selected: Boolean) = if (selected && leftText != null) "$name, $leftText" else name
    val chapterEnd = chapterEndAt(player, progress.position)
    val atChapterEnd = timer is SleepTimer.At && timer.position == chapterEnd
    return buildList {
        add(MenuEntry("sleep:off", words.sleepOff, timer == null, MenuChoice.Sleep(null)))
        if (timer != null && timer != SleepTimer.EndOfItem && !atChapterEnd && leftText != null) {
            add(MenuEntry("sleep:left", leftText, true, MenuChoice.Keep))
        }
        if (timer is SleepTimer.After && left != null) {
            add(MenuEntry("sleep:more", words.sleepMore(MORE_SLEEP), false, MenuChoice.Sleep(SleepTimer.After(left + MORE_SLEEP.minutes))))
        }
        for (minutes in SleepMinutes) {
            add(MenuEntry("sleep:$minutes", words.sleepMinutes(minutes), false, MenuChoice.Sleep(SleepTimer.After(minutes.minutes))))
        }
        if (player.duration != null) {
            val selected = timer == SleepTimer.EndOfItem
            add(MenuEntry("sleep:item", named(words.sleepAtEnd, selected), selected, MenuChoice.Sleep(SleepTimer.EndOfItem)))
        }
        if (chapterEnd != null) {
            add(MenuEntry("sleep:chapter", named(words.sleepAtChapterEnd, atChapterEnd), atChapterEnd, MenuChoice.Sleep(SleepTimer.At(chapterEnd))))
        }
    }
}

/** The minutes the sleep timer still has, the one that runs counted whole, and 0 for less than one. Null for no timer. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun sleepMinutesLeft(progress: Progress): Int? = progress.sleepTimeLeft?.let { left ->
    if (left < 1.minutes) 0 else ceil(left / 1.minutes).toInt()
}

/** Where the chapter at [position] ends, or null when it is the last one, which ends with the item. */
private fun chapterEndAt(player: PlayerSnapshot, position: Duration): Duration? {
    val index = chapterIndexAt(player, position)
    val chapter = player.chapters.getOrNull(index) ?: return null
    val end = chapter.end ?: player.chapters.getOrNull(index + 1)?.start ?: return null
    return end.takeIf { it > position && player.duration?.let { all -> it < all } != false }
}

/** The sleep timers in minutes that the menu offers. */
private val SleepMinutes: List<Int> = listOf(15, 30, 45, 60)

/** How many minutes one press gives a running sleep timer. */
private const val MORE_SLEEP = 15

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
internal fun <T> distinctNames(items: List<T>, name: (T) -> String, details: List<(T) -> String?>): List<String> {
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

internal fun trackDetails(words: PlayerControlsStrings): List<(TrackInfo) -> String?> = listOf(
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
public enum class SideButton {
    Mute, Audio, Subtitles, Quality, Speed, PictureInPicture, FullScreen, Chapters, PictureSize, SleepTimer, Sound, SubtitleLook, Statistics, Lock;

    /** True for one that always stands inside the menu for more, because few viewers need it often. */
    public val onlyInMore: Boolean get() = this >= Chapters
}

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
 * and full screen. One of the top row with no place there goes to the menu too, where the buttons that
 * are [SideButton.onlyInMore] always stand.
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
    val (always, ordered) = wanted.sorted().partition { it.onlyInMore }
    val (top, bottom) = own.indices.partition { own[it] == PlayerControlsPlace.Top }
    val onTop = top.take(placesIn(topRoom))
    val places = placesIn(room)
    if (always.isEmpty() && ordered.size + bottom.size <= places && onTop.size == top.size) {
        return ControlsPlaces(SideButtons(ordered, emptyList()), onTop, bottom, emptyList())
    }
    // The menu for more takes one place of its own.
    var left = (places - 1).coerceAtLeast(0)
    if (ordered.size + bottom.size <= left) {
        return ControlsPlaces(SideButtons(ordered, always), onTop, bottom, top.drop(onTop.size))
    }
    val first = SideButtonsBeforeOwn.filter(ordered::contains).take(left).also { left -= it.size }
    val ownKept = bottom.take(left).also { left -= it.size }
    val kept = first + SideButtonsAfterOwn.filter(ordered::contains).take(left)
    return ControlsPlaces(
        SideButtons(ordered.filter { it in kept }, ordered.filterNot { it in kept } + always),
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
        SideButton.Chapters -> PlayerControlsStandardButton.Chapters
        SideButton.PictureSize -> PlayerControlsStandardButton.PictureSize
        SideButton.SleepTimer -> PlayerControlsStandardButton.SleepTimer
        SideButton.Sound -> PlayerControlsStandardButton.Sound
        SideButton.SubtitleLook -> PlayerControlsStandardButton.SubtitleLook
        SideButton.Statistics -> PlayerControlsStandardButton.Statistics
        SideButton.Lock -> PlayerControlsStandardButton.Lock
        SideButton.PictureInPicture, SideButton.FullScreen -> null
    }

/** The side button whose menu [command] opens, or whose work it does, or null for a command with no such button. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun sideButtonOf(command: PlayerControlsCommand): SideButton? = when (command) {
    PlayerControlsCommand.ToggleMute -> SideButton.Mute
    PlayerControlsCommand.AudioMenu, PlayerControlsCommand.NextAudio -> SideButton.Audio
    PlayerControlsCommand.SubtitleMenu, PlayerControlsCommand.NextSubtitles, PlayerControlsCommand.ToggleSubtitles -> SideButton.Subtitles
    PlayerControlsCommand.QualityMenu -> SideButton.Quality
    PlayerControlsCommand.SpeedMenu, PlayerControlsCommand.Faster, PlayerControlsCommand.Slower -> SideButton.Speed
    PlayerControlsCommand.FullScreen -> SideButton.FullScreen
    PlayerControlsCommand.PictureInPicture -> SideButton.PictureInPicture
    PlayerControlsCommand.Statistics -> SideButton.Statistics
    else -> null
}

/**
 * Whether [command] has something to do now (#1624), for controls whose seek bar can move ([seekable]), which show a
 * live stream ([live]) or the buttons of a queue ([hasQueue]), offer to skip something ([skips]), and which have a button when [shows] says so. A key
 * with nothing to do is left to the application.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun canRun(
    command: PlayerControlsCommand,
    player: PlayerSnapshot,
    seekable: Boolean,
    live: Boolean,
    hasQueue: Boolean,
    skips: Boolean,
    progress: Progress = Progress(),
    shows: (SideButton) -> Boolean,
): Boolean = when (command) {
    PlayerControlsCommand.TogglePlay, PlayerControlsCommand.Play, PlayerControlsCommand.Pause, PlayerControlsCommand.ShowShortcuts -> true
    PlayerControlsCommand.Next -> hasQueue && canGoNext(player, progress)
    PlayerControlsCommand.Previous -> hasQueue && canGoPrevious(player, progress)
    PlayerControlsCommand.Forward, PlayerControlsCommand.Back, PlayerControlsCommand.ToStart, PlayerControlsCommand.ToEnd,
    PlayerControlsCommand.ToTenth,
    -> seekable
    PlayerControlsCommand.NextChapter, PlayerControlsCommand.PreviousChapter -> seekable && player.chapters.size > 1
    PlayerControlsCommand.NextPicture -> player.videoSize != null
    PlayerControlsCommand.PreviousPicture -> player.videoSize != null && viewerMaySeek(player)
    PlayerControlsCommand.GoLive -> live
    PlayerControlsCommand.Skip -> skips
    PlayerControlsCommand.Retry -> player.status == PlaybackStatus.Failed && player.error?.let(::retryHelps) == true
    else -> sideButtonOf(command)?.let(shows) == true
}

/** Whether a key held down does [command] again and again. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun runsOn(command: PlayerControlsCommand): Boolean = when (command) {
    PlayerControlsCommand.Forward, PlayerControlsCommand.Back, PlayerControlsCommand.NextPicture, PlayerControlsCommand.PreviousPicture -> true
    else -> false
}

/** The entry of [shortcuts] that [key] uses now, or null when it has nothing to do. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun shortcutOf(
    shortcuts: List<PlayerControlsShortcut>,
    key: PlayerControlsKey,
    shift: Boolean,
    can: (PlayerControlsCommand) -> Boolean,
): PlayerControlsShortcut? = shortcuts.firstOrNull { it.key == key && it.shift == shift && it.command.let { command -> command == null || can(command) } }

/** The place of the application's button that Shift and [key] press: 1 the first of its list, up to 9. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun ownButtonOf(key: PlayerControlsKey, shift: Boolean): Int? = key.digit?.takeIf { shift && it > 0 }?.minus(1)

/** The part of the item that the number on [key] stands for. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun tenthOf(key: PlayerControlsKey): Float = (key.digit ?: 0) / 10f

/** The entry after the chosen one of [entries], and after the last one the first. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun nextEntry(entries: List<MenuEntry>): MenuEntry? =
    if (entries.isEmpty()) null else entries[(entries.indexOfFirst { it.selected } + 1) % entries.size]

/** The next higher speed of [entries] for [by] 1 and the next lower one for -1, or null at the end of the list. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun speedStep(entries: List<MenuEntry>, player: PlayerSnapshot, by: Int): MenuEntry? {
    val others = entries.filterNot { it.selected }.mapNotNull { entry -> (entry.choice as? MenuChoice.Speed)?.let { it.speed to entry } }
    return if (by > 0) others.filter { it.first > player.speed }.minByOrNull { it.first }?.second
    else others.filter { it.first < player.speed }.maxByOrNull { it.first }?.second
}

/** Turns the subtitles off, and on again with the track that showed last. */
@KitePlayerInternalApi
@HiddenFromObjC
public class SubtitleSwitch {
    private var last: String? = null

    /** The entry of the subtitle menu that a press takes, or null with no subtitles. */
    public fun press(entries: List<MenuEntry>): MenuEntry? {
        val (off, tracks) = entries.partition { (it.choice as? MenuChoice.Track)?.id == null }
        val shown = tracks.firstOrNull { it.selected }
        if (shown != null) {
            last = shown.key
            return off.firstOrNull()
        }
        return tracks.firstOrNull { it.key == last } ?: tracks.firstOrNull()
    }
}

/** What the list of the keys calls [command]. */
private fun nameOf(command: PlayerControlsCommand, words: PlayerControlsStrings): String = when (command) {
    PlayerControlsCommand.TogglePlay -> "${words.play}, ${words.pause}"
    PlayerControlsCommand.Play -> words.play
    PlayerControlsCommand.Pause -> words.pause
    PlayerControlsCommand.Next -> words.next
    PlayerControlsCommand.Previous -> words.previous
    PlayerControlsCommand.Forward -> words.stepForward
    PlayerControlsCommand.Back -> words.stepBack
    PlayerControlsCommand.NextChapter -> words.nextChapter
    PlayerControlsCommand.PreviousChapter -> words.previousChapter
    PlayerControlsCommand.ToStart -> words.toStart
    PlayerControlsCommand.ToEnd -> words.toEnd
    PlayerControlsCommand.ToTenth -> words.toTenth
    PlayerControlsCommand.NextPicture -> words.nextPicture
    PlayerControlsCommand.PreviousPicture -> words.previousPicture
    PlayerControlsCommand.Faster -> words.faster
    PlayerControlsCommand.Slower -> words.slower
    PlayerControlsCommand.ToggleMute -> words.mute
    PlayerControlsCommand.ToggleSubtitles -> words.toggleSubtitles
    PlayerControlsCommand.NextSubtitles -> words.nextSubtitles
    PlayerControlsCommand.NextAudio -> words.nextAudio
    PlayerControlsCommand.AudioMenu -> words.audio
    PlayerControlsCommand.SubtitleMenu -> words.subtitles
    PlayerControlsCommand.QualityMenu -> words.quality
    PlayerControlsCommand.SpeedMenu -> words.speed
    PlayerControlsCommand.GoLive -> words.live
    PlayerControlsCommand.Retry -> words.retry
    PlayerControlsCommand.FullScreen -> words.fullScreen
    PlayerControlsCommand.PictureInPicture -> words.pictureInPicture
    PlayerControlsCommand.ShowShortcuts -> words.shortcuts
    PlayerControlsCommand.Skip -> words.skip
    PlayerControlsCommand.Statistics -> words.statistics
}

/** The keys of [shortcuts] that do something now, each line with every key of one action, as `Space, K: Play, Pause`. */
@KitePlayerInternalApi
@HiddenFromObjC
public fun shortcutLines(shortcuts: List<PlayerControlsShortcut>, words: PlayerControlsStrings, can: (PlayerControlsCommand) -> Boolean): List<String> =
    shortcuts.filter { it === shortcutOf(shortcuts, it.key, it.shift, can) }
        .groupBy { shortcut -> shortcut.command?.let { nameOf(it, words) } ?: shortcut.name.orEmpty() }
        .map { (name, keys) ->
            val digits = keys.all { it.key.digit != null && !it.shift } && keys.size > 2
            val text = if (digits) "${keys.first().key.label} \u2013 ${keys.last().key.label}" else keys.joinToString { (if (it.shift) "Shift+" else "") + it.key.label }
            "$text: $name"
        }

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
