@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import io.github.yuroyami.kiteplayer.Progress
import io.github.yuroyami.kiteplayer.internal.itemAlbum
import io.github.yuroyami.kiteplayer.internal.itemArtist
import io.github.yuroyami.kiteplayer.internal.itemTitle
import io.github.yuroyami.kiteplayer.internal.itemTrackNumber
import io.github.yuroyami.kiteplayer.internal.viewerMayGoBack
import io.github.yuroyami.kiteplayer.internal.viewerMayLeave
import io.github.yuroyami.kiteplayer.internal.viewerMaySeek
import io.github.yuroyami.kiteplayer.internal.viewerReach
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What the platform's media session should show and accept, as one value.
 *
 * The lock screen, the headset buttons, the car and the notification all read the same few facts.
 * Working them out from a player snapshot is the part every application was writing again, and
 * getting slightly wrong. This is that mapping's answer, and it holds no platform types, so it is
 * testable on any target.
 */
public class MediaSessionState(
    public val phase: MediaSessionPhase,
    public val position: Duration,
    /**
     * Null for a live stream, where a scrub bar has nothing to scrub along. Null too while an item
     * opens, and for a file that states no length: [live] tells them apart.
     */
    public val duration: Duration?,
    public val speed: Double,
    public val canSeek: Boolean,
    /** False for a song. iOS names the media type on its card from this. */
    public val hasVideo: Boolean,
    public val title: String?,
    public val artist: String?,
    public val album: String?,
    public val hasNext: Boolean,
    public val hasPrevious: Boolean,
    /** True for a live stream, once it is open. */
    public val live: Boolean = false,
    /** The app's own name for the item, from [io.github.yuroyami.kiteplayer.MediaItem.id], or null (#1559). */
    public val mediaId: String? = null,
    /** The chapters of the item, the app's own or the file's (#1682). A browser and Apple's card are told of them. */
    public val chapters: List<Chapter> = emptyList(),
    /** The chapter that plays now, or null outside every chapter (#1682). */
    public val chapter: Chapter? = null,
    /**
     * Whether a step ahead moves anything. False at the furthest place seen of an item whose rules allow no jump
     * past it ([io.github.yuroyami.kiteplayer.ViewerRules]) (#1810).
     */
    public val canSkipForward: Boolean = canSeek,
    /** The number of the song on its album, by the tags of the file or the cue sheet inside it, or null (#1882). */
    public val trackNumber: Int? = null,
) {
    /** The constructor from before [live], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        phase: MediaSessionPhase,
        position: Duration,
        duration: Duration?,
        speed: Double,
        canSeek: Boolean,
        hasVideo: Boolean,
        title: String?,
        artist: String?,
        album: String?,
        hasNext: Boolean,
        hasPrevious: Boolean,
    ) : this(phase, position, duration, speed, canSeek, hasVideo, title, artist, album, hasNext, hasPrevious, live = false, mediaId = null, chapters = emptyList(), chapter = null, canSkipForward = canSeek, trackNumber = null)

    /** True only while sound is moving. */
    public val playing: Boolean get() = phase == MediaSessionPhase.Playing

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaSessionState) return false
        return phase == other.phase &&
            position == other.position &&
            duration == other.duration &&
            speed.compareTo(other.speed) == 0 &&
            canSeek == other.canSeek &&
            hasVideo == other.hasVideo &&
            title == other.title &&
            artist == other.artist &&
            album == other.album &&
            hasNext == other.hasNext &&
            hasPrevious == other.hasPrevious &&
            live == other.live &&
            mediaId == other.mediaId &&
            chapters == other.chapters &&
            chapter == other.chapter &&
            canSkipForward == other.canSkipForward &&
            trackNumber == other.trackNumber
    }

    override fun hashCode(): Int {
        var result = phase.hashCode()
        result = 31 * result + position.hashCode()
        result = 31 * result + duration.hashCode()
        result = 31 * result + speed.hashCode()
        result = 31 * result + canSeek.hashCode()
        result = 31 * result + hasVideo.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + artist.hashCode()
        result = 31 * result + album.hashCode()
        result = 31 * result + hasNext.hashCode()
        result = 31 * result + hasPrevious.hashCode()
        result = 31 * result + live.hashCode()
        result = 31 * result + mediaId.hashCode()
        result = 31 * result + chapters.hashCode()
        result = 31 * result + chapter.hashCode()
        result = 31 * result + canSkipForward.hashCode()
        result = 31 * result + trackNumber.hashCode()
        return result
    }

    override fun toString(): String =
        "MediaSessionState(phase=$phase, position=$position, duration=$duration, speed=$speed, " +
            "canSeek=$canSeek, hasVideo=$hasVideo, title=$title, artist=$artist, album=$album, " +
            "hasNext=$hasNext, hasPrevious=$hasPrevious, live=$live, mediaId=$mediaId, " +
            "chapters=$chapters, chapter=$chapter, canSkipForward=$canSkipForward, trackNumber=$trackNumber)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        phase: MediaSessionPhase = this.phase,
        position: Duration = this.position,
        duration: Duration? = this.duration,
        speed: Double = this.speed,
        canSeek: Boolean = this.canSeek,
        hasVideo: Boolean = this.hasVideo,
        title: String? = this.title,
        artist: String? = this.artist,
        album: String? = this.album,
        hasNext: Boolean = this.hasNext,
        hasPrevious: Boolean = this.hasPrevious,
        live: Boolean = this.live,
        mediaId: String? = this.mediaId,
        chapters: List<Chapter> = this.chapters,
        chapter: Chapter? = this.chapter,
        canSkipForward: Boolean = this.canSkipForward,
        trackNumber: Int? = this.trackNumber,
    ): MediaSessionState = MediaSessionState(
        phase = phase,
        position = position,
        duration = duration,
        speed = speed,
        canSeek = canSeek,
        hasVideo = hasVideo,
        title = title,
        artist = artist,
        album = album,
        hasNext = hasNext,
        hasPrevious = hasPrevious,
        live = live,
        mediaId = mediaId,
        chapters = chapters,
        chapter = chapter,
        canSkipForward = canSkipForward,
        trackNumber = trackNumber,
    )

    /** The copy from before [live], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        phase: MediaSessionPhase = this.phase,
        position: Duration = this.position,
        duration: Duration? = this.duration,
        speed: Double = this.speed,
        canSeek: Boolean = this.canSeek,
        hasVideo: Boolean = this.hasVideo,
        title: String? = this.title,
        artist: String? = this.artist,
        album: String? = this.album,
        hasNext: Boolean = this.hasNext,
        hasPrevious: Boolean = this.hasPrevious,
    ): MediaSessionState = copy(
        phase, position, duration, speed, canSeek, hasVideo, title, artist, album, hasNext, hasPrevious, live = this.live,
        mediaId = this.mediaId, chapters = this.chapters, chapter = this.chapter,
        canSkipForward = this.canSkipForward && canSeek, trackNumber = this.trackNumber,
    )
}

/**
 * The four things a lock screen can show. Buffering is kept apart from paused, because a stalled
 * stream that looks paused invites a press of play that does nothing.
 */
public enum class MediaSessionPhase { Playing, Paused, Buffering, Stopped }

/**
 * Reads a snapshot and a progress sample into the state a platform session wants.
 *
 * The item's own [io.github.yuroyami.kiteplayer.MediaItem.title], artist and album come first, then
 * the container's tags in [PlayerSnapshot.metadata], and the file name stands in when neither names
 * a title. Next and previous follow the play order, so they answer for what the listener is
 * actually hearing rather than for the list order, and looping the whole queue makes both true.
 * Opening counts as buffering, and idle, ended and failed all count as stopped, except a queue that waits at the end
 * of an item for a play ([PlayerSnapshot.pauseAtItemEnd]), which counts as paused. An open item is live
 * when it has no length and either a window of the past or nothing to seek in, so a file that states
 * no length is not (#1319). The rules of the item ([io.github.yuroyami.kiteplayer.ViewerRules]) take away what the
 * viewer may not do (#1810).
 */
@OptIn(KitePlayerInternalApi::class)
public fun PlayerSnapshot.toMediaSessionState(progress: Progress): MediaSessionState {
    return MediaSessionState(
        phase = when (status) {
            PlaybackStatus.Playing -> MediaSessionPhase.Playing
            PlaybackStatus.Paused -> MediaSessionPhase.Paused
            PlaybackStatus.Opening, PlaybackStatus.Buffering -> MediaSessionPhase.Buffering
            // A queue that waits at the end of an item goes on with a play, as a paused one does (#1757). A repeated
            // item goes on by itself after the silence of a round (#1763).
            PlaybackStatus.Ended -> if (resumesByItself || pauseAtItemEnd && hasNext) MediaSessionPhase.Paused else MediaSessionPhase.Stopped
            PlaybackStatus.Idle, PlaybackStatus.Failed -> MediaSessionPhase.Stopped
        },
        position = progress.position,
        duration = duration,
        speed = speed,
        canSeek = viewerMaySeek(this),
        hasVideo = videoSize != null,
        title = itemTitle(),
        artist = itemArtist(),
        album = itemAlbum(),
        hasNext = hasNext && viewerMayLeave(this, progress),
        hasPrevious = hasPrevious && viewerMayGoBack(this, progress),
        live = duration == null && (progress.liveWindow != null || !seekable) && when (status) {
            PlaybackStatus.Playing, PlaybackStatus.Paused, PlaybackStatus.Buffering -> true
            PlaybackStatus.Opening, PlaybackStatus.Idle, PlaybackStatus.Ended, PlaybackStatus.Failed -> false
        },
        mediaId = media?.id,
        chapters = chapters,
        // The latest one that holds the position, as KitePlayer.chapterAt answers.
        chapter = chapters.lastOrNull { it.start <= progress.position && it.end.let { end -> end == null || progress.position < end } },
        canSkipForward = viewerMaySeek(this) && viewerReach(this, progress, progress.position).let { it == null || it > progress.position },
        trackNumber = itemTrackNumber(),
    )
}

/**
 * The same with the kind of [previous] while an item opens. The player knows whether an item has a
 * picture only once it is open, and a queue of films is not a song between two of them (#1319).
 */
internal fun PlayerSnapshot.toMediaSessionState(progress: Progress, previous: MediaSessionState?): MediaSessionState {
    val state = toMediaSessionState(progress)
    return if (status == PlaybackStatus.Opening && previous != null) state.copy(hasVideo = previous.hasVideo) else state
}

/**
 * Whether the system's previous button is offered: whenever a press does something, which is going
 * back an item or starting a seekable one again (#424). On the first item of a queue, or a single
 * file, that still lets a listener start the song again from the lock screen.
 */
internal val MediaSessionState.offersPrevious: Boolean get() = hasPrevious || canSeek

/**
 * Whether the system's skip-by-interval buttons are offered. Apple's lock screen, Control Centre
 * and CarPlay draw one pair beside play, and with both the track and the interval pairs on they
 * draw the interval pair, so a queue lost its next track there (#836). The interval pair is on only
 * for a seekable item with no neighbour in the queue, such as a single long item or a podcast.
 */
internal val MediaSessionState.offersSkipInterval: Boolean get() = canSeek && !hasNext && !hasPrevious

/**
 * The part of the state a platform's metadata carries.
 *
 * Split out so the two halves can be pushed at their own rates. Position moves five times a
 * second, and the title does not; pushing the title at the position's rate would rewrite the
 * lock screen's text several times a second for nothing.
 */
internal data class MediaSessionMetadata(
    val title: String?,
    val artist: String?,
    val album: String?,
    val duration: Duration?,
    val hasVideo: Boolean,
    val live: Boolean = false,
    val mediaId: String? = null,
    val chapters: List<Chapter> = emptyList(),
    val trackNumber: Int? = null,
)

internal fun MediaSessionState.metadata(): MediaSessionMetadata =
    MediaSessionMetadata(title, artist, album, duration, hasVideo, live, mediaId, chapters, trackNumber)

/** The part of the state that sets the buttons and the rate. Any change here is pushed at once. */
internal data class MediaSessionTransport(
    val phase: MediaSessionPhase,
    val speed: Double,
    val canSeek: Boolean,
    val hasNext: Boolean,
    val hasPrevious: Boolean,
    val duration: Duration?,
    val chapter: Chapter?,
    val canSkipForward: Boolean = canSeek,
)

internal fun MediaSessionState.transport(): MediaSessionTransport =
    MediaSessionTransport(phase, speed, canSeek, hasNext, hasPrevious, duration, chapter, canSkipForward)

/**
 * Whether a platform must be told about this state, [elapsed] after it was told about [previous].
 *
 * Every platform walks the position on by itself from the last position and rate it was given, so
 * steady playback is no news. A change of phase, rate, buttons or length is. So is a position that
 * no longer matches what the platform shows by now: a seek, or a stall it cannot see.
 */
internal fun MediaSessionState.needsPush(previous: MediaSessionState?, elapsed: Duration): Boolean {
    if (previous == null) return true
    if (transport() != previous.transport()) return true
    if (!playing) return position != previous.position
    val shown = previous.position + elapsed * speed
    return (position - shown).absoluteValue > driftTolerance(speed)
}

/**
 * How far the truth may sit from what the platform shows before it is corrected. A progress sample
 * can be up to one interval old, so the allowance grows with the rate.
 */
internal fun driftTolerance(speed: Double): Duration = 1.seconds * maxOf(speed, 1.0)
