@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.DroppedPlayers
import io.github.yuroyami.kiteplayer.internal.AttachedEffect
import io.github.yuroyami.kiteplayer.internal.CoreCommand
import io.github.yuroyami.kiteplayer.internal.PlaybackCore
import io.github.yuroyami.kiteplayer.internal.RecordingPlace
import io.github.yuroyami.kiteplayer.internal.SeekResult
import io.github.yuroyami.kiteplayer.internal.SubtitleEncodings
import io.github.yuroyami.kiteplayer.internal.platformPlaybackDispatchers
import io.github.yuroyami.kiteplayer.internal.ownWords
import io.github.yuroyami.kiteplayer.internal.withoutVariant
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.experimental.ExperimentalObjCName
import kotlin.native.ObjCName

/**
 * The player.
 *
 * One media item at a time, played through a backend that is passed in rather than discovered. Everything
 * about what is happening is read from the flows below; everything a caller can ask for is one of
 * the calls below. There is nothing else, and that is the point: a member here means the engine implements
 * it, and a feature that is not implemented is absent rather than present and ignored.
 *
 * ### What it is made of
 *
 * The state and the decisions live in one session actor, with workers beside it for demux, video decode,
 * audio decode, audio feed, video schedule, subtitle raster, external subtitle parse and release. Each runs on a
 * serial lane of its own, so it does one thing at a time, but a lane is not a thread: on the JVM, Android
 * and the native targets all nine are lanes over the shared `Dispatchers.Default` and `Dispatchers.IO`
 * pools, and on the web they share the page's one thread. This class is the outside of that.
 * Accepted state-changing commands are actor messages: awaited calls carry one reply each, while
 * fire-and-forget calls discard or omit theirs. The two close routes instead share one terminal result. After the actor
 * returns, its independent close finalizer alone publishes the terminal snapshot and result. Calling from
 * any thread or coroutine is safe and no two callers can race each other into a state neither asked for.
 *
 * ### Which calls wait
 *
 * A call that takes time suspends until it is done: [open], [seek], [stop], the queue and chapter
 * moves, [selectTrack] and the others marked `suspend`. [play], [pause] and the setters only change
 * what the player is asked to do, so they return at once and the state flows show the result.
 * [requestSeek] is the seek that does not wait, for a dragged seek bar. [close] returns at once
 * because `AutoCloseable` requires it, and [closeAndAwait] waits for the teardown.
 *
 * ### State against events
 *
 * [state], [progress] and [stats] are state: they conflate, and a collector that misses an intermediate
 * value still ends up correct. [events] is for occurrences that are the information themselves. Nothing a
 * caller must count is delivered as an event, and a failure is on [state] as well as in [events], because
 * a collector that subscribes after the failure would otherwise never learn of it.
 *
 * ### Errors
 *
 * A suspending call that fails throws [PlaybackException], which carries the typed [PlaybackError].
 * Cancelling the caller's coroutine stays a `CancellationException` and is never turned into a playback
 * failure. A call made in the wrong order, or with a value outside its documented range, throws
 * [IllegalStateException], [IllegalArgumentException] or [UnsupportedOperationException] instead: those
 * are mistakes in the calling code, not failures of the media or the device, and telling them apart is
 * what lets an application decide whether to show the user anything.
 *
 * ### What is not here
 *
 * The player asks no license server, so a stream under digital rights management fails its open with a
 * typed error. An MP4 file, and an HLS or DASH stream of such files, play under Common
 * Encryption with the keys of [MediaItem.drm]. The player does not cast to another device, and it has no menus of an optical disc.
 */
// The Swift package has a class of its own named KitePlayer, so Swift reads this one by another name (#1090).
@OptIn(ExperimentalObjCName::class)
@ObjCName(swiftName = "KitePlayerCore")
public class KitePlayer internal constructor(private val core: PlaybackCore) : AutoCloseable {

    /** Held for its life only: on native it goes with the player and tells that the player is gone (#1816). */
    private var dropWatch: Any? = null

    /** Everything about the player that changes rarely. Position is deliberately not in it. */
    public val state: StateFlow<PlayerSnapshot> = core.snapshots

    /** Position and buffered extent, republished on `PlayerConfig.progressInterval`. */
    public val progress: StateFlow<Progress> = core.progress

    /** Diagnostics, republished on `PlayerConfig.statsInterval`. */
    public val stats: StateFlow<PlaybackStats> = core.stats

    /**
     * The subtitle cues showing right now, in draw order. Empty when none are.
     *
     * Its own flow rather than a field on [state], because it changes on every cue edge, which on a
     * dense track is several times a second: a consumer watching the track list or the status would
     * otherwise be woken at that rate for a value it never reads.
     *
     * This is what the renderer is drawing, published from the same decision, so the two cannot
     * disagree. It is for an application that wants to draw its own subtitles, read them aloud, log
     * them, or show them somewhere other than over the video.
     */
    public val subtitleCues: StateFlow<List<io.github.yuroyami.kiteplayer.subtitle.SubtitleCue>> =
        core.subtitleCues

    /**
     * The open item's cover picture: the one the app gave in [MediaItem.cover], or the one its file
     * carries. Null when it has none, until the player has read it, and once nothing is open (#425). The media session shows it on the lock screen and in the
     * notification when the application gives no picture of its own.
     *
     * Its own flow rather than a field on [state], because a picture is large, and every consumer of
     * the snapshot would otherwise compare it on every change. It is read once per item, from the
     * bytes the file already holds or from the app's own source, and nothing is decoded for it.
     */
    public val coverArt: StateFlow<CoverArt?> = core.coverArt

    /**
     * The picture of the chapter that plays (#1730), or null while it has none, for a screen that shows [coverArt] then. It
     * comes from [Chapter.imageUri], from the chapter list at [MediaItem.chaptersUri] or from inside an MP3 file. A chapter that
     * the list hides changes it too.
     *
     * The player reads a picture only while something collects this, and once for each time a chapter begins. The one before
     * stays until the next is read. One that cannot be read is null and costs a [PlaybackWarning.ChaptersUnreadable].
     */
    public val chapterPicture: Flow<CoverArt?> = core.chapterPicture

    /**
     * True once the open item has shown a picture, by the measure of [PlayerEvent.FirstFrameRendered], and false again for
     * the next item and with nothing open (#1728). A view that comes late reads it, where the event is gone. It stays
     * false for sound alone, and for an item that fails before its first picture.
     */
    public val pictureShown: StateFlow<Boolean> = core.pictureShown

    /**
     * The colours of the picture on the screen as a grid of [columns] by [rows] fields, about [timesPerSecond] times a
     * second (#1668), for a page around the player that glows with the film or for lamps that follow it. See
     * [PictureColors] for what a colour is.
     *
     * Nothing is read while nobody collects it. A reading takes a small copy of the picture and not the whole of it, and it
     * comes only with a new picture and only when a colour changed. A paused player gives the colours of the picture it
     * holds once; one whose source cannot seek waits for the next picture.
     *
     * Every frame that FFmpeg decodes can be read. A picture from Android's own decoder is read back from the screen's
     * Surface or from the graphics chip. The player in a Web Worker has no such stream.
     *
     * @throws IllegalArgumentException when a side of the grid is not 1 to 32, or the rate is not above 0 and at most 60.
     */
    @Throws(IllegalArgumentException::class)
    public fun pictureColors(columns: Int = 8, rows: Int = 6, timesPerSecond: Double = 10.0): Flow<PictureColors> {
        require(columns in 1..PictureColors.MOST_FIELDS && rows in 1..PictureColors.MOST_FIELDS) {
            "a grid has 1 to ${PictureColors.MOST_FIELDS} fields each way, was $columns by $rows"
        }
        require(timesPerSecond > 0.0 && timesPerSecond <= 60.0) { "the rate must be above 0 and at most 60, was $timesPerSecond" }
        return core.pictureColors(columns, rows, (1_000_000_000.0 / timesPerSecond).toLong())
    }

    /**
     * The timed events of the open item that the player knows of, by position (#702): the ad
     * breaks, programme boundaries and other moments the stream announces, for an application that
     * draws them on its seek bar. [PlayerEvent.TimedEventReached] announces each one as playback
     * reaches it. See [TimedEvent].
     *
     * Empty when nothing is open and when the item announces nothing. The list grows as the player
     * reads: the events of a playlist or a manifest come with its first reading, an in-band event
     * when the player reads the part of the stream that carries it, which is usually seconds
     * before playback reaches it. A live stream keeps its newest [MAX_TIMED_EVENTS] events.
     *
     * Its own flow rather than a field on [state], because a live stream adds to it all the time.
     */
    public val timedEvents: StateFlow<List<TimedEvent>> = core.timedEvents

    /**
     * The HLS interstitial asset that plays now in place of the main content, or null (#1010).
     *
     * While it is not null, [PlayerSnapshot.media], [PlayerSnapshot.queueIndex] and [position]
     * stay those of the main content, the position held where the interstitial starts, and a seek
     * addresses the main content.
     * [InterstitialPlayback.position] gives how far the asset has played, at
     * [PlayerConfig.progressInterval]. See [InterstitialPlayback].
     *
     * Its own flow rather than a field on [state], because its position moves while the main
     * content's does not.
     */
    public val interstitial: StateFlow<InterstitialPlayback?> = core.interstitial

    /**
     * Ends the interstitial asset that plays now, and returns true, or returns false when none
     * plays or it may not be skipped now: its date range's `X-RESTRICT` names `SKIP` (#1010), its
     * [Interstitial.skippable] is false, or less of it played than [Interstitial.skipAfter] or its
     * [Interstitial.assetSkipAfter] (#1594).
     *
     * The next asset of the interstitial's list plays, or the main content resumes after the last
     * by the rule that `docs/interstitials.md` gives, the time the skipped asset played counting
     * as its played time. [PlayerEvent.InterstitialEnded] fires with [InterstitialEnd.Skipped].
     */
    @Throws(Exception::class)
    public suspend fun skipInterstitial(): Boolean = core.skipInterstitial()

    /**
     * Warnings, failures and the occurrences worth naming. Replays nothing to a late collector.
     *
     * One buffer of 64 events serves every collector, so when any one of them falls that far behind,
     * the next event reaches none of them, and [PlaybackStats.droppedEvents] counts it. A collector
     * that must see every event collects [losslessEvents] instead.
     */
    public val events: SharedFlow<PlayerEvent> = core.events

    /**
     * The same events as [events], with none ever dropped (#414).
     *
     * Each collector has a queue of its own with no limit, so it gets every event that happens while
     * it collects, in order, however slow it or any collector of [events] is. The price is that
     * queue: a collector that stops taking events holds every one it has not taken. Collection
     * subscribes before its first suspension, so a collector started undispatched misses nothing
     * from that moment on. Like [events], it replays nothing.
     */
    public val losslessEvents: Flow<PlayerEvent> = core.losslessEvents

    /**
     * How the item that plays now goes so far: the time it played, stood still and was paused, its qualities
     * and more (#1539). Null when no item is open, and once it ended, which [PlayerEvent.ItemFinished] tells
     * with the last value. The counts of bytes and dropped pictures are those of the last [stats]. Callable
     * from any thread.
     */
    public fun playbackSummary(): PlaybackSummary? = core.playbackSummary()

    /**
     * The position now, without waiting for the next [progress] sample.
     *
     * While playing it reads the clock of the sound, or of the picture where there is no sound, so it
     * is exact at every call and cheap enough to ask on each display frame. This is what a seek bar
     * being dragged reads; [progress] is what a label bound to a screen collects.
     */
    public fun position(): Duration = core.position()

    /**
     * A coherent audible clock for visualisation and synchronised UI, independent of the seek bar.
     *
     * Includes its monotonic timestamp, effective rate, audio generation and device timing quality.
     * Read once per display frame and apply the estimated display delay in media time. See
     * [AudioClockSnapshot] for validity and clock-domain rules.
     */
    public fun audioClock(): AudioClockSnapshot = core.audioClock()

    /**
     * Opens [media] and returns once the first frame is on screen and the player is paused on it.
     *
     * Legal from Idle, Ended and Failed. From anything else it throws: replacing what is playing needs an
     * explicit [stop] first, so that a caller cannot half replace a session by accident. Cancelling this
     * call leaves the player Idle rather than half open.
     *
     * @throws PlaybackException when the media cannot be reached, is not media, holds nothing this build
     *         can decode, or no audio device could be opened for a file with no video to fall back on.
     */
    @Throws(Exception::class)
    public suspend fun open(media: MediaItem) {
        core.noteTransport()
        core.open(media)
    }

    /**
     * Asks for playback, and returns at once.
     *
     * Idempotent, and remembered rather than refused while an open or a seek is still running: playback
     * starts as soon as every selected stream can supply it. A caller that wants to know when that
     * happened watches [state].
     *
     * An item that ended starts again from its beginning. An item that failed is opened again at the
     * position it reached, so this is what a button "Try again" calls (#1375).
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun play() {
        core.noteTransport()
        core.play()
    }

    /**
     * Asks for a pause, and returns at once.
     *
     * The engine freezes its clocks only after the device is quiet and its last anchor has been consumed,
     * so resuming does not jump. With [AudioFades.pause] set, the player stops at the end of that fade.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun pause() {
        pause(PauseReason.App)
    }

    /**
     * Asks for a pause as [pause] does, and says why (#1758). Controls that an app draws itself pass
     * [PauseReason.Viewer]. [PlayerSnapshot.pauseReason] shows it. A pause of a player that is already paused
     * replaces the reason.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun pause(reason: PauseReason) {
        if (reason == PauseReason.Viewer || reason == PauseReason.Remote) core.viewerActed()
        core.noteTransport()
        core.pause(reason)
    }

    /**
     * Says that the viewer did something, which starts the count of [PlayerConfig.viewerCheck] again and answers its
     * question (#1790). The ready made controls and the media session report their presses by themselves. Call this for
     * a press on controls that the app draws itself. It does nothing on a closed player.
     */
    public fun reportViewerAct() {
        core.viewerActed()
    }

    /**
     * Gives memory back to the system now: what is read ahead past a few seconds, and the bytes that the reader keeps (#1696).
     * Playback goes on, and for the next minute the player reads only a few seconds ahead. After that it reads as far ahead as
     * before. The player does this by itself when the system warns, see [PlayerConfig.savesMemory]. A stream that cannot go back,
     * such as a live one, keeps what it has read. [diagnosticsDump] says how many bytes went.
     */
    public fun releaseMemory() {
        core.giveBackMemory()
    }

    /** A pause by a guard that will call [play] itself later, which [PlayerSnapshot.resumesByItself] shows. */
    @KitePlayerInternalApi
    @HiddenFromObjC
    public fun pauseForNow(reason: PauseReason) {
        core.noteTransport()
        core.pause(reason, resumes = true)
    }

    /**
     * A count of the transport commands callers gave: play, pause, stop, and every open or queue
     * move. It only grows. A guard that pauses the player on its own, for a call or for the screen
     * going off, reads it right after its pause and resumes later only if the count has not moved,
     * so it never undoes a play or a pause somebody made in between.
     */
    public val transportMark: Long get() = core.transportMark

    /**
     * Seeks and returns when the target frame is on screen, or when a later request replaced this one.
     *
     * A replaced request is not a failure: the position moved, just not to where this call asked for.
     * Concurrent callers all complete exactly once. [PlayerEvent.SeekCompleted] carries where the seek
     * landed. For [SeekMode.Precise] that is the first frame at or after the target, or the target
     * itself when it falls inside a picture that stays on screen, such as a slide: that picture shows
     * then, and past the last picture the last one does.
     *
     * A live HLS or DASH stream that lists a window of recent segments, [Progress.liveWindow], can
     * seek inside it (#677): the player opens the stream again at the segment that holds [to] and
     * decodes forward to it. A target outside the window is moved to the nearer end of it.
     *
     * @param to a finite position at or after zero. Past the end of the media it is clamped to the end.
     * @throws IllegalArgumentException when [to] is infinite or negative.
     * @throws IllegalStateException when nothing is open, or when the seek had to be aborted
     *         because the pipeline could not be brought to a safe boundary in time. An aborted
     *         seek changed nothing: playback continues at the old position. It is thrown too when the
     *         source moved and then gave nothing at all for ten seconds; a slow source that still
     *         delivers is waited for.
     * @throws UnsupportedOperationException when the source is not seekable and has no live window. A
     *         file can turn out so at its first seek: playback then goes on, from the old position
     *         where the file still allows it, and [PlayerSnapshot.seekable] is false from then on.
     */
    @Throws(Exception::class)
    public suspend fun seek(to: Duration, mode: SeekMode = SeekMode.Precise) {
        val result = core.seek(Pts.ofDuration(validPosition(to, "seek")), mode)
        if (result is SeekResult.Rejected) throw IllegalStateException(result.reason)
    }

    /**
     * Goes back to the live edge of a live HLS or DASH stream after a seek into its window (#677):
     * the player opens the stream again where a fresh open of it starts, a few segments from the
     * edge, or where the stream asks to start. The position stays on the item's timeline, so it
     * moves forward by the time spent behind the edge. Returns once playback is there.
     *
     * @throws UnsupportedOperationException when the open item has no [Progress.liveWindow].
     * @throws IllegalStateException when nothing is open, or as [seek] does.
     */
    @Throws(Exception::class)
    public suspend fun seekToLiveEdge() {
        core.seekToLiveEdge()
    }

    /**
     * Asks for a seek and returns at once, merging requests that arrive faster than the pipeline can
     * serve them.
     *
     * This is what a seek bar being dragged calls sixty times a second. Requests merge by the rules the
     * engine documents, and one that is superseded is dropped rather than queued. A seek that runs gets
     * up to 300 ms to show its first picture before it ends for a newer request, so a drag shows
     * pictures and the player stays close to the finger. Nothing is thrown when the source cannot seek:
     * a call that does not wait has nobody to throw to, so it is ignored. Use [seek] when the answer
     * matters.
     *
     * @param to a finite position at or after zero.
     * @throws IllegalArgumentException when [to] is infinite or negative.
     * @throws IllegalStateException after terminal close has been requested.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun requestSeek(to: Duration, mode: SeekMode = SeekMode.KeyframeThenRefine) {
        core.seekLater(Pts.ofDuration(validPosition(to, "requestSeek")), mode)
    }

    /**
     * Asks for a seek by [offset] from where playback is, negative for back, and returns at once
     * (#1279). What a skip button or a held arrow key calls: calls that arrive faster than the
     * pipeline can serve add up, so three calls of ten seconds move by thirty. A target outside the
     * item lands on its start or its end. A source that cannot seek ignores it, as [requestSeek] says.
     *
     * @throws IllegalArgumentException when [offset] is infinite.
     * @throws IllegalStateException after terminal close has been requested.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun requestSeekBy(offset: Duration, mode: SeekMode = SeekMode.KeyframeThenRefine) {
        require(offset.isFinite()) { "requestSeekBy needs a finite offset, was $offset" }
        core.seekByLater(offset, mode)
    }

    /**
     * The time of day at which [position] of the current item was broadcast, in milliseconds since
     * 1970 UTC, for a stream that states it: HLS with `EXT-X-PROGRAM-DATE-TIME` on its segments,
     * DASH with the manifest's `availabilityStartTime` (#444), and an RTSP or RTP camera, from its first
     * report on and by its own clock, which can be wrong (#1305). Null for a stream that states
     * nothing, or nothing for [position]. [Progress.timeOfDayMillis] publishes the answer for the
     * position as it moves, and [Progress.firstTimeOfDayMillis] and [Progress.lastTimeOfDayMillis]
     * the moments the stream lists.
     *
     * Answers at once, from any thread. The first segment the player reads starts the timeline of
     * positions, and a position's time of day is its segment's date plus the offset into it.
     */
    public fun timeOfDayAt(position: Duration): Long? = core.timeOfDayAt(position)

    /**
     * The position of the current item broadcast at [epochMillis], milliseconds since 1970 UTC, or
     * null when the stream states no time for that moment. The inverse of [timeOfDayAt].
     */
    public fun positionAtTimeOfDay(epochMillis: Long): Duration? = core.positionAtTimeOfDay(epochMillis)

    /**
     * Seeks to the moment broadcast at [epochMillis], milliseconds since 1970 UTC, as [seek] does to
     * the position [positionAtTimeOfDay] gives for it. A recording of a live stream, or an HLS event
     * playlist that has ended, can go to a time of day this way.
     *
     * @throws IllegalArgumentException when the stream states no position for [epochMillis].
     * @throws UnsupportedOperationException when the source is not seekable and has no live window.
     * @throws IllegalStateException as [seek] does.
     */
    @Throws(Exception::class)
    public suspend fun seekToTimeOfDay(epochMillis: Long, mode: SeekMode = SeekMode.Precise) {
        val position = requireNotNull(positionAtTimeOfDay(epochMillis)) {
            "the stream states no position for the time of day $epochMillis"
        }
        seek(position, mode)
    }

    /**
     * A clock for [setExternalClock] that follows a time of day (#444): for each question, [moment]
     * names the time of day, in milliseconds since 1970 UTC, whose broadcast should be heard at that
     * instant, and the clock answers its position. [moment] is asked on the session thread, with the
     * instant of the question on the player's own clock, and must return at once.
     *
     * Two players on one live stream that follow the same [moment], such as a shared wall clock less
     * a fixed delay, line up on the same broadcast moment rather than on media time, which differs
     * between two joins of one stream. On a stream that cannot seek, the clock's speed trim closes a
     * difference up to 150 ms, and a larger one stays, because the seek it would take is refused.
     */
    public fun timeOfDayClock(moment: (atNanos: Long) -> Long?): ExternalClock = ExternalClock { atNanos ->
        moment(atNanos)?.let(core::positionAtTimeOfDay)
    }

    /** The old name of [requestSeek]. It never waited, which the name did not say. */
    @Deprecated("Renamed to requestSeek: it asks for a seek and returns at once.", ReplaceWith("requestSeek(to, mode)"))
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun seekLater(to: Duration, mode: SeekMode = SeekMode.KeyframeThenRefine) {
        requestSeek(to, mode)
    }

    /**
     * Chooses which keyframe a [SeekMode.Keyframe] seek lands on, for the seeks asked for from now
     * on. [KeyframeChoice.InSeekDirection] is what a skip button wants in a file whose keyframes
     * are far apart. The precise modes are not affected.
     *
     * Seeded from [PlayerConfig.keyframeChoice].
     */
    public fun setKeyframeChoice(choice: KeyframeChoice) {
        core.setKeyframeChoice(choice)
    }

    /** The [KeyframeChoice] the next keyframe seek takes; see [setKeyframeChoice]. */
    public val keyframeChoice: KeyframeChoice get() = core.currentKeyframeChoice

    /**
     * Stops playback, tears the session down and returns to Idle.
     *
     * Preempts an open, a seek or a drain that is still running. Idempotent.
     */
    @Throws(Exception::class)
    public suspend fun stop() {
        core.noteTransport()
        core.stop()
    }

    /**
     * Sets the playback rate as a multiplier of real time, within [SPEED_MIN] to [SPEED_MAX].
     *
     * Real, on both halves. Audio runs through a time stretch, so 2x is twice as fast at the same
     * pitch rather than a chipmunk; the video schedule divides its frame durations by the rate; and
     * the shared clock runs at the rate, so audio, video and the reported position agree at every
     * speed, including for video-only media.
     *
     * A change while media plays is seamless: nothing stops, nothing is flushed, and the player
     * stays [PlaybackStatus.Playing]. The audio already buffered for the device plays out at the
     * old rate, so the new rate is heard after that buffer: about 200 ms, longer on Android where
     * the device's own buffer sets it. The clock and the picture change rate at that same moment.
     * Small changes, such as the half-percent nudges a watch-together app uses to stay in step,
     * are inaudible. It works the same way on a source that cannot seek.
     *
     * @param value finite, within [SPEED_MIN] to [SPEED_MAX].
     * @throws IllegalArgumentException outside that range.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setSpeed(value: Double) {
        checkSpeed(value)
        core.post(CoreCommand.SetSpeed(value, CompletableDeferred()))
    }

    /** [setSpeed] for a choice of the viewer, which an item with [ViewerRules.fasterSpeed] off takes back (#1810). */
    internal fun chooseSpeed(value: Double) {
        checkSpeed(value)
        core.post(CoreCommand.SetSpeed(value, CompletableDeferred(), byViewer = true))
    }

    /**
     * Says how far the viewer has seen the item at [queueIndex], or the open item when it is null, for an app whose server
     * knows it from another device (#1810). [Progress.furthest] reports it, and [ViewerSeeking.UpToFurthest] lets the viewer
     * jump up to it. A smaller place than the present one takes jumps back, but the position that
     * plays always counts as seen. Call it once the item or its queue is open: an open starts every item at zero.
     *
     * @throws IllegalArgumentException when [position] is negative or infinite, or [queueIndex] is negative.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setFurthestPosition(position: Duration, queueIndex: Int? = null) {
        require(position.isFinite() && position >= Duration.ZERO) { "the furthest position must be finite and not negative, was $position" }
        require(queueIndex == null || queueIndex >= 0) { "queueIndex must not be negative, was $queueIndex" }
        core.post(CoreCommand.SetFurthest(mapOf((queueIndex ?: -1) to position), CompletableDeferred()))
    }

    private fun checkSpeed(value: Double) = require(value.isFinite() && value >= SPEED_MIN && value <= SPEED_MAX) {
        "speed must be within $SPEED_MIN..$SPEED_MAX, was $value"
    }

    /**
     * Chooses whether [setSpeed] keeps pitch.
     *
     * True, the default, stretches the sound in time: 2x sounds like faster speech at its own
     * pitch. False plays it faster or slower like a tape instead, so pitch moves with the rate,
     * exactly mpv's `audio-pitch-correction=no`: 2x sounds a whole octave up. Musicians slowing a
     * piece down to transcribe it often want the false setting; everyone else wants the default.
     *
     * Seeded from [AudioConfig.preservePitch]. A live change is seamless, the same way a speed
     * change is, on every source. At 1.0 the two laws sound the same. Published as
     * [PlayerSnapshot.preservePitch].
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setPreservePitch(value: Boolean) {
        core.post(CoreCommand.SetPreservePitch(value, CompletableDeferred()))
    }

    /** The loudest volume that [setVolume] takes: [AudioConfig.volumeCeiling], and 1 when no boost is allowed. */
    public val volumeCeiling: Float get() = core.volumeCeiling

    /**
     * Sets the volume, from silence at 0 to unity at 1, and up to
     * [AudioConfig.volumeCeiling] when that has been raised to allow a boost.
     *
     * Applied as one multiply per sample as frames leave the ring, over a short ramp, so a change
     * never clicks and is audible within one device period. A boost is that same
     * multiply, and the ring's peak limiter turns down only what would pass full scale, so a quiet
     * passage gets louder and a peak already at full scale stays there without distortion.
     *
     * On Android the part at or below unity is the track's own volume instead, applied after its
     * buffer, so the ring plays at unity there and a change is heard after that buffer, about
     * 120 ms (#14). The ring's peak limiter then lets a loud passage past full scale as far as the
     * track's volume brings it back and the track takes it, so a peak is not squeezed at a volume
     * where it had room (#612).
     *
     * The ceiling is 1 by default, which refuses every boost: amplifying without being asked is
     * not a player's decision. Raise [AudioConfig.volumeCeiling] to offer one.
     *
     * @throws IllegalArgumentException when [value] is not finite or is outside 0 to the ceiling.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setVolume(value: Float) {
        val ceiling = core.volumeCeiling
        require(value.isFinite() && value >= 0f && value <= ceiling) {
            "volume must be between 0 and $ceiling, was $value"
        }
        core.post(CoreCommand.SetVolume(value, CompletableDeferred()))
    }

    /**
     * Moves the volume to [value] over the time [over] (#1759), as an app does to turn the music down slowly under a
     * voice. [PlayerSnapshot.volume] is [value] from the start, and what is heard goes there evenly. The next
     * [setVolume] goes on from the level that is heard then. A paused player goes on with the change.
     *
     * @throws IllegalArgumentException when [value] is refused by [setVolume], or [over] is negative or infinite.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setVolume(value: Float, over: Duration) {
        val ceiling = core.volumeCeiling
        require(value.isFinite() && value >= 0f && value <= ceiling) {
            "volume must be between 0 and $ceiling, was $value"
        }
        require(over.isFinite() && !over.isNegative()) { "a change of the volume takes a finite time of zero or more, was $over" }
        core.post(CoreCommand.SetVolume(value, CompletableDeferred(), over))
    }

    /**
     * Lowers the sound by [level], a factor from 1, no change, down to 0, without touching the
     * volume. The media session guards use it to duck under a notification: the volume the
     * listener set, and every control bound to it, stays where it is. A duck multiplies the
     * volume, so it can only make the sound quieter.
     *
     * @throws IllegalArgumentException when [level] is not finite or is outside 0 to 1.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setDuckLevel(level: Float) {
        require(level.isFinite() && level in 0f..1f) { "a duck level must be between 0 and 1, was $level" }
        core.post(CoreCommand.SetDuckLevel(level, CompletableDeferred()))
    }

    /**
     * Sets the stereo balance: -1 is hard left, 0 is centre, 1 is hard right.
     *
     * An attenuation of the channel being turned away from, never a boost of the other, so a
     * balanced track can never be louder than the same track centred. Only the first two channels
     * move; panning a centre or surround channel is a different feature.
     *
     * A change is heard after the audio already buffered has drained, which is the ring's depth:
     * at least 200 ms, and longer on Android where the device's own buffer sets it. That is the
     * cost of applying it on the way IN, and it is the right trade here because a balance is set
     * once and left, unlike the volume, which lives on the ring's read side precisely so that it
     * is heard within one device period.
     *
     * @throws IllegalArgumentException when [value] is not finite or is outside -1 to 1.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setBalance(value: Float) {
        checkBalance(value)
        core.post(CoreCommand.SetBalance(value, CompletableDeferred()))
    }

    /**
     * Sets what the two front speakers play (#462): each its own side, both the average of the two,
     * both the left or both the right, or the two swapped. It acts after the downmix, so a surround
     * film folded to two speakers obeys it too. A change crossfades, so it never clicks, and is
     * heard once the audio already buffered has played, as a [setBalance] change is. Published as
     * [PlayerSnapshot.stereoMode].
     */
    @Throws(IllegalStateException::class)
    public fun setStereoMode(mode: StereoMode) {
        core.post(CoreCommand.SetStereoMode(mode, CompletableDeferred()))
    }

    /**
     * Replaces the title, the artist and the album of the item that is playing, without opening it
     * again (#423), for a radio that publishes its song list somewhere else, or a stream whose
     * details the application learns later. Null clears a field. The item in [PlayerSnapshot.media]
     * and in the queue changes, and the media session and the notification follow.
     *
     * It and a station's own song title replace each other, whichever came last: this clears the
     * `StreamTitle` the stream sent, and the stream's next title shows over it.
     *
     * @throws IllegalStateException when nothing is open.
     */
    @Throws(IllegalStateException::class)
    public suspend fun setItemDetails(title: String?, artist: String?, album: String?) {
        core.setItemDetails(title, artist, album)
    }

    /**
     * Replaces the picture of the item that is playing, without opening it again (#1681), as for a
     * radio station with a new song. The item in [PlayerSnapshot.media] and in the queue holds [cover]
     * as its [MediaItem.cover] from then on. This returns at once: the picture that shows stays until
     * the new one is read, and stays when it cannot be. Null goes back to the file's own picture.
     *
     * @throws IllegalStateException when nothing is open.
     */
    @Throws(IllegalStateException::class)
    public suspend fun setItemCover(cover: CoverSource?) {
        core.setItemCover(cover)
    }

    /**
     * Gives the item that is playing a list of chapters, without opening it again (#1682), for a list
     * that arrives after the item started. The item in [PlayerSnapshot.media] and in the queue holds
     * [chapters] as its [MediaItem.chapters] from then on, and [keepsFileChapters] as its
     * [MediaItem.keepsFileChapters]. An empty list goes back to the file's own. [Chapters] reads the
     * common forms of a list. [PlayerEvent.ChapterChanged] then says which chapter plays now.
     *
     * @throws IllegalStateException when nothing is open.
     */
    @Throws(IllegalStateException::class)
    public suspend fun setItemChapters(chapters: List<Chapter>, keepsFileChapters: Boolean = false) {
        core.setItemChapters(chapters, keepsFileChapters)
    }

    /**
     * Turns the night mode on or off (#442): the quiet parts of the sound are brought up and the
     * loud parts down, so speech can be followed at a volume that does not wake the house, as a
     * receiver's night mode or mpv's `dynaudnorm` does. It acts on the output after the downmix, with
     * a gentle attack and release, and never passes full scale. Off, the default, costs nothing and
     * leaves every sample as it was. A change glides in and out, so it never clicks, and is heard
     * once the audio already buffered has played, as a [setBalance] change is. Published as
     * [PlayerSnapshot.nightMode].
     *
     * A Dolby Digital sound (AC-3 or E-AC-3) can carry a gain of its own for late hours. The night mode then uses that
     * one and not the player's, and the two never add up (#1820).
     */
    @Throws(IllegalStateException::class)
    public fun setNightMode(on: Boolean) {
        core.post(CoreCommand.SetNightMode(on, CompletableDeferred()))
    }

    /**
     * Moves the pitch by [semitones], up or down to an octave, without changing how fast the media
     * plays (#465), for a singer practising in another key or a learner following a voice that is
     * hard to hear, as VLC's pitch control does. It works with any [setSpeed], and with
     * [setPreservePitch] false the speed's own pitch change adds to it. The position, the clock and
     * the picture's sync are untouched, because a pitch changes no timing. Zero, the default, costs
     * nothing and leaves every sample as it was. A change has no seam and no gap, and is heard once
     * the audio already buffered has played, as a speed change is. Published as
     * [PlayerSnapshot.pitchSemitones].
     *
     * @throws IllegalArgumentException when [semitones] is not finite or is more than
     *         [PITCH_MAX_SEMITONES] either way.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setPitch(semitones: Double) {
        require(semitones.isFinite() && semitones >= -PITCH_MAX_SEMITONES && semitones <= PITCH_MAX_SEMITONES) {
            "the pitch must be between -$PITCH_MAX_SEMITONES and $PITCH_MAX_SEMITONES semitones, was $semitones"
        }
        core.post(CoreCommand.SetPitch(semitones, CompletableDeferred()))
    }

    /**
     * Shortens the silent stretches of the sound (#429), for a podcast or an audiobook: every pause
     * longer than a fifth of a second is cut down to a fifth of a second, with a short fade at each
     * side of the cut so it never clicks, as Media3's skip silence and the trim silence of podcast
     * players do. A pause shorter than that, between two words, is left as it is. It works with any
     * [setSpeed], and the two together are what a listener in a hurry turns on.
     *
     * The position, the subtitles, the lyrics and the lock screen follow every cut, because each one
     * is dated in the audio clock where it is heard. It acts only while no picture is shown, so on an
     * item with no video, one whose only picture is its cover, or one whose video is turned off with
     * [setVideoEnabled]; a picture would have to follow each cut. A live stream is never cut, because
     * cutting would only reach the live edge sooner and then wait for it. Off, the default, costs
     * nothing and leaves every sample as it was. A change is heard once the audio already buffered
     * has played, as a [setBalance] change is. Published as [PlayerSnapshot.skipSilence].
     */
    @Throws(IllegalStateException::class)
    public fun setSkipSilence(on: Boolean) {
        core.post(CoreCommand.SetSkipSilence(on, CompletableDeferred()))
    }

    /**
     * Raises or lowers the voices of a film by [db] decibels, as a receiver's dialogue level does.
     *
     * Where the film has a centre channel and the downmix folds it into speakers that are not a centre,
     * that channel moves (#442). In a stereo film the player finds what both sides have in common in the
     * range of a voice and moves that part, so music that stands at the sides stays nearly as it was
     * (#1789). Where loud music covers a part of a voice, that part moves less. A singer or an instrument in
     * the middle moves too. A recording in mono moves by half of the level,
     * in the range of a voice only. A device that has a centre speaker, and a surround sound without a
     * centre channel, hear no change. [PlayerSnapshot.dialogueSource] says which of these it is.
     *
     * Zero, the default, leaves every sample as it is. A change glides, so it never clicks, and is heard
     * once the audio already buffered has played, as a [setBalance] change is. Published as
     * [PlayerSnapshot.dialogueLevelDb].
     *
     * @throws IllegalArgumentException when [db] is not finite or is more than
     *         [DIALOGUE_LEVEL_MAX_DB] either way.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setDialogueLevel(db: Float) {
        require(db.isFinite() && db >= -DIALOGUE_LEVEL_MAX_DB && db <= DIALOGUE_LEVEL_MAX_DB) {
            "the dialogue level must be between -$DIALOGUE_LEVEL_MAX_DB and $DIALOGUE_LEVEL_MAX_DB dB, was $db"
        }
        core.post(CoreCommand.SetDialogueLevel(db, CompletableDeferred()))
    }

    /**
     * Changes the ReplayGain (#1267): which gain counts, what is added to each, and the gain of an item
     * that has none and names none in [MediaItem.replayGainDb]. The item that plays takes it at once,
     * with a short glide in place of a click, and is heard once the audio already buffered has
     * played, as a [setBalance] change is. It starts from [AudioConfig.replayGain] and is published as
     * [PlayerSnapshot.audioSettings]. [PlayerSnapshot.appliedReplayGainDb] is what the item gets.
     *
     * @throws IllegalArgumentException when [preampDb] or [fallbackDb] is not finite.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setReplayGain(mode: ReplayGainMode, preampDb: Float = 0f, fallbackDb: Float = 0f) {
        require(preampDb.isFinite()) { "the preamp must be finite, was $preampDb" }
        require(fallbackDb.isFinite()) { "the fallback gain must be finite, was $fallbackDb" }
        core.post(CoreCommand.SetReplayGain(mode, preampDb, fallbackDb, CompletableDeferred()))
    }

    /**
     * Turns the binaural downmix for headphones on or off, as [AudioConfig.binauralDownmix] describes
     * it (#1267). An app that hears the headphones come out turns it off here. The sound goes on in a
     * new output at the same position, which can be heard as a short gap, and the picture goes on.
     * Published as [PlayerSnapshot.audioSettings].
     */
    @Throws(IllegalStateException::class)
    public fun setBinauralDownmix(enabled: Boolean) {
        core.post(CoreCommand.SetBinauralDownmix(enabled, CompletableDeferred()))
    }

    /**
     * Plays each item at the same loudness, [lufs] (#1679), such as -16 for a phone or -23 for a quiet room. Null, the
     * default, turns it off. The volume of the listener stays as it is.
     *
     * The gain of an item comes from the first of these that is there:
     * - The ReplayGain or R128 tags of the file, then [MediaItem.replayGainDb].
     * - [MediaItem.loudness], which an app keeps from [measureLoudness] or [PlayerEvent.LoudnessMeasured].
     * - A measurement of the player: it reads the next song of the queue while the one before it plays, when that is a
     *   file on the device.
     * - The sound itself, for a stream, a film and the first song. The gain then follows what was heard so far, by
     *   at most half a decibel in a second, or 1.5 downwards in the first ten seconds, and by at most 12 dB up.
     *
     * A boost of a measured item stops where its highest sample reaches full scale, so a song with loud peaks can stay
     * softer than the target. With [ReplayGainMode.Album] in [setReplayGain], the songs of one album that follow each
     * other all get the gain of the first, so the album keeps its own quiet and loud songs.
     *
     * [PlayerSnapshot.appliedReplayGainDb] says what the item gets, and [PlayerSnapshot.audioSettings] the target.
     * A sound that passes through to a receiver is not changed.
     *
     * @throws IllegalArgumentException when [lufs] is outside -60..0
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setLoudnessTarget(lufs: Float?) {
        require(lufs == null || lufs in -60f..0f) { "the loudness target must be within -60..0 LUFS, was $lufs" }
        core.post(CoreCommand.SetLoudnessTarget(lufs, CompletableDeferred()))
    }

    /**
     * Takes the singer out of a song (#1735), for karaoke at home. [strength] goes from 0, off and the default,
     * to 1, which takes out all that the player finds.
     *
     * In a stereo song the player finds what both sides have in common between 120 Hz and 6 kHz, where a voice
     * is, and takes that out. The bass stays, and so does what stands on one side. In a sound with a centre
     * channel that is folded into other speakers, the whole centre channel goes, with the bass in it.
     *
     * This is a simple way, and it has limits. A voice that stands on one side stays, and so does the echo of
     * a voice. An instrument in the middle, such as a snare drum or a solo, goes with the voice. A sound in mono
     * does not change, because the voice and the music are one there. A song that has a track of its own without the
     * voice sounds better: [TrackInfo.isKaraoke] marks it.
     *
     * A change glides, so it never clicks, and is heard once the audio already buffered has played. It works
     * beside [setDialogueLevel]. Published as [PlayerSnapshot.audioSettings].
     *
     * @throws IllegalArgumentException when [strength] is not within 0..1.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setVocalRemoval(strength: Float) {
        require(strength in 0f..1f) { "the strength of the vocal removal must be within 0..1, was $strength" }
        core.post(CoreCommand.SetVocalRemoval(strength, CompletableDeferred()))
    }

    /**
     * Lets each ear hear a little of the other side (#1674), which makes old stereo records with an
     * instrument on one side only less tiring on headphones. [strength] goes from 0, off and the default,
     * to 1, where a low tone of one side is 3.5 dB softer in the other ear than in its own.
     *
     * Low tones cross with a delay of about 0.2 ms, as around a head, and high tones stay on their side. A
     * mono sound passes unchanged, and what the two sides add up to stays the same. It does nothing while
     * the binaural downmix or the system's spatial audio places the sound.
     *
     * With [onlyOnHeadphones], speakers stay as they are, and the player follows a change of output by
     * itself. Android, iOS and macOS say what plays the sound; a Bluetooth device that does not say what it
     * is counts as headphones. The desktop JVM and the browser do not say, so there it stays off.
     *
     * A change is heard once the audio already buffered has played. Published as [PlayerSnapshot.audioSettings].
     */
    @Throws(IllegalStateException::class)
    public fun setCrossfeed(strength: Float, onlyOnHeadphones: Boolean = false) {
        require(strength in 0f..1f) { "the strength of the crossfeed must be within 0..1, was $strength" }
        core.post(CoreCommand.SetCrossfeed(strength, onlyOnHeadphones, CompletableDeferred()))
    }

    /**
     * Changes how the sound leaves the device, as [AudioConfig.outputMode] and
     * [AudioConfig.passthrough] describe it (#1267), for a switch in the settings of a television app.
     * The sound goes on in a new output at the same position, which can be heard as a short gap, and
     * the picture goes on. When the device cannot do it, the sound plays as [AudioOutputMode.Pcm] with
     * one [PlaybackWarning.AudioOutputModeRefused]. The wish is published as
     * [PlayerSnapshot.audioSettings], and what the output does as [PlayerSnapshot.audioOutput].
     */
    @Throws(IllegalStateException::class)
    public fun setOutputMode(mode: AudioOutputMode, passthrough: PassthroughConfig = PassthroughConfig.Everything) {
        core.post(CoreCommand.SetOutputMode(mode, passthrough, CompletableDeferred()))
    }

    /**
     * Changes what the sound is for (#1808), as [AudioConfig.purpose] sets it at the start. A voice message
     * moves to the ear with [AudioPurpose.VoiceMessageAtEar] and back to the loudspeaker with
     * [AudioPurpose.VoiceMessage]. The sound goes on in a new output at the same position, which can be
     * heard as a short gap. Published as [PlayerSnapshot.audioSettings].
     */
    @Throws(IllegalStateException::class)
    public fun setAudioPurpose(purpose: AudioPurpose) {
        core.post(CoreCommand.SetAudioPurpose(purpose, CompletableDeferred()))
    }

    /**
     * The output devices to choose from with [setAudioOutputDevice], and again each time one comes,
     * goes or becomes the default (#1182). The devices are watched only while something collects.
     * Where the operating system owns the route, as on Android, iOS and the web, it gives one empty
     * list and ends.
     */
    public val audioOutputDevices: Flow<List<AudioOutputDevice>> get() = core.audioOutputDevices

    /**
     * Plays the sound on the output device that [id] names, one of [audioOutputDevices], or on the one of
     * [PlayerConfig.backends] when [id] is null, which is normally the system default (#1182). The
     * picture and the position go on, and the change can be heard as a short gap. The choice holds
     * for every later item and is published as [AudioSettings.outputDeviceId].
     *
     * A chosen device is kept: when it goes away during playback, the player fails with
     * [PlaybackError.AudioDeviceUnavailable] and does not move to another device by itself.
     *
     * @throws PlaybackException with [PlaybackError.AudioDeviceUnavailable] when the device is gone or
     *         does not open, or when this platform does not let an app choose one. The old device
     *         plays on.
     */
    @Throws(Exception::class)
    public suspend fun setAudioOutputDevice(id: String?) {
        core.setAudioOutputDevice(id)
    }

    private fun checkDelay(name: String, value: Duration) =
        require(value.isFinite() && value.absoluteValue <= DELAY_MAX) {
            "$name must be finite and at most $DELAY_MAX either way, was $value"
        }

    private fun checkAbLoop(a: Duration?, b: Duration?) {
        require(a != null || b == null) { "an A-B loop needs its A; B alone is not a loop" }
        // A point that playback never reaches makes a loop that never starts (#1248).
        require(a == null || a.isFinite() && a >= Duration.ZERO) { "A must be finite and not negative, was $a" }
        require(b == null || b.isFinite()) { "B must be finite, was $b; without a B the loop runs to the end of the media" }
        require(a == null || b == null || b > a) { "B must be after A: A=$a B=$b" }
    }

    private fun checkBalance(value: Float) = require(value.isFinite() && value >= -1f && value <= 1f) {
        "balance must be between -1 and 1, was $value"
    }

    /**
     * Parks or resumes video decoding in place, without reopening anything.
     *
     * Parked, no video packet reaches the decoder and the picture freezes on the last frame; audio
     * keeps playing and subtitles keep timing, because the container is still being read. While a
     * sound plays, the packets from the last keyframe on stay in the read-ahead, inside
     * [BufferPolicy.totalBytes], and go first when the sound needs the room. This is what an application going to the background wants, because the decoder stays
     * and the frozen picture is still there to look at until the new one arrives. Deselecting the
     * video track stops the picture in place too while a sound plays, but it closes the decoder and
     * takes the last picture off the screen, which suits a viewer who chose to only listen.
     *
     * Resumed while a sound plays, the sound goes on untouched and the picture joins it where it is:
     * the decoder catches up from the kept packets, or from ones read again when they did not fit.
     * Without a sound, or paused, a seekable source seeks precisely to where playback already is. A
     * source that cannot seek and kept no packets waits for the next keyframe.
     *
     * Parked frames are not counted as drops. A drop means the engine could not keep up, and this
     * is a decision.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setVideoEnabled(enabled: Boolean) {
        core.post(CoreCommand.SetVideoEnabled(enabled, CompletableDeferred()))
    }

    /**
     * Stops playback later, fading the sound down first. Null cancels an armed timer.
     *
     * The fade is the engine's own and rides the ring's gain, so it never touches the volume the
     * user set: the published value is unchanged throughout, and the level is restored the moment
     * the player pauses. That last part is what every hand-written sleep timer gets wrong, and it
     * is why the next play is not silent.
     *
     * [SleepTimer.After] counts wall time while playback is advancing, so a player paused for an
     * hour does not sleep through its own timer. [SleepTimer.At] fires at a media position.
     * [SleepTimer.EndOfItem] fires when the current item ends and does not advance a queue past it.
     *
     * @throws IllegalArgumentException when [fade] is negative, when an [SleepTimer.After] is not in the
     *         future, or when any of the times is infinite.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setSleepTimer(timer: SleepTimer?, fade: Duration = DEFAULT_SLEEP_FADE) {
        require(fade.isFinite() && fade >= Duration.ZERO) { "a sleep-timer fade must be finite and not negative, was $fade" }
        if (timer is SleepTimer.After) {
            require(timer.duration.isFinite() && timer.duration > Duration.ZERO) {
                "a sleep timer must be set at a finite time in the future, was ${timer.duration}"
            }
        }
        if (timer is SleepTimer.At) {
            require(timer.position.isFinite()) { "a sleep timer needs a finite position, was ${timer.position}" }
        }
        core.post(CoreCommand.SetSleepTimer(timer, fade, CompletableDeferred()))
    }

    /**
     * Sets the equaliser: ten bands, or filters of your own, such as those of a headphone profile that
     * [EqualizerSettings.parse] reads. [EqualizerSettings.Flat] turns it off.
     *
     * Flat is not just neutral, it is free: the filters are skipped entirely rather than run with
     * coefficients that happen to be the identity, so a player nobody has equalised pays nothing.
     *
     * A change crossfades from the old sound to the new one over ten milliseconds, so it never
     * clicks.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setEqualizer(settings: EqualizerSettings) {
        core.post(CoreCommand.SetEqualizer(settings, CompletableDeferred()))
    }

    /** Silences the sound without losing the [setVolume] setting. Ramped the same way. */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setMuted(value: Boolean) {
        core.post(CoreCommand.SetMuted(value, CompletableDeferred()))
    }

    /**
     * Sets what happens at the end of the media.
     *
     * [LoopMode.All] repeats the open queue, wrapping from the last item to the first.
     * With a queue of one, or plain [open]-ed media, it repeats the current item exactly like
     * [LoopMode.One], which is what a whole queue of one means.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setLoop(mode: LoopMode) {
        core.post(CoreCommand.SetLoop(mode, CompletableDeferred()))
    }

    /**
     * Repeats the item as often as [rounds] says, with its pause and its change of speed between two rounds (#1763).
     * After the last round, [loop][PlayerSnapshot.loop] is off and the queue goes on. The rounds belong to the item
     * that plays now, or to the next one to open when there is none, so set them after an open. A [memento] does not
     * hold them.
     *
     * @throws IllegalArgumentException when [mode] is not [LoopMode.One], because only that repeats an item.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setLoop(mode: LoopMode, rounds: LoopRounds) {
        require(mode == LoopMode.One) { "rounds need LoopMode.One, which repeats the item, was $mode" }
        core.post(CoreCommand.SetLoop(mode, CompletableDeferred(), rounds))
    }

    /**
     * Plays the queue in a shuffled order, or puts it back in the order it was given.
     *
     * Shuffle is an order OVER the queue, not a reorder OF it. The items in
     * [PlayerSnapshot.queue] never move, so the list an application shows stays the list someone
     * built, and turning shuffle off needs nothing put back. What moves is
     * [PlayerSnapshot.queueOrder], which [next], [previous] and the advance at the end of an item
     * all follow.
     *
     * Turning it on leaves the item that is playing playing, and makes it first in the new order.
     * An item added later joins the order somewhere after the one playing rather than always
     * last. [QueueConfig.shuffleRule] makes the order, for example one that keeps the songs of an artist
     * apart, and [setQueueOrder] takes one of your own. [seed] makes the order reproducible, which is what a test or a shared session needs.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setShuffle(enabled: Boolean, seed: Long? = null) {
        core.post(CoreCommand.SetShuffle(enabled, seed, CompletableDeferred()))
    }

    /**
     * Stops the queue at the end of each item, for a viewer who turned the automatic next episode off,
     * and for an app for children or for lessons (#1757).
     *
     * With [on], an item that another one follows ends with its last picture on the screen, and the player
     * waits there: [PlayerSnapshot.status] is [PlaybackStatus.Ended] and [PlayerSnapshot.playRequested]
     * is false, as after [SleepTimer.EndOfItem]. [play] then starts the next item. That one opens ahead, so it starts
     * without a wait, except after a photo and with [QueueConfig.gapless] off. [next] opens it paused, and a seek
     * goes back into the item that ended. The media controls of the system show a paused player.
     * At the end of the queue, [play] starts the last item again, as without this.
     *
     * It can change while an item plays, in its last second too. Off, the default, plays the queue through. A
     * repeated item and an A-B loop go on as before. A crossfade ([QueueConfig.crossfade]) needs the
     * items to follow each other, so there is none while this is on. Published as
     * [PlayerSnapshot.pauseAtItemEnd].
     */
    @Throws(IllegalStateException::class)
    public fun setPauseAtItemEnd(on: Boolean) {
        core.post(CoreCommand.SetPauseAtItemEnd(on, CompletableDeferred()))
    }

    /**
     * Replaces the choice of tracks that the next items play (#1727), and null forgets it. The item that plays now
     * keeps its tracks. The player fills the choice in by itself while [QueueConfig.keepTrackChoice] is on. An app
     * can store [PlayerSnapshot.keptTracks] and give it back here, also with that setting off.
     */
    @Throws(IllegalStateException::class)
    public fun setKeptTracks(tracks: KeptTracks?) {
        core.post(CoreCommand.SetKeptTracks(tracks, CompletableDeferred()))
    }

    /**
     * Arms or clears the A-B loop: while armed, playback that reaches [b] jumps straight back to
     * [a] and keeps going, which is how a phrase is practised and a scene is studied frame by
     * frame. Independent of [setLoop]; while armed, the A-B loop owns the end of the region and
     * the end of the media both.
     *
     * With [b] null the loop runs from [a] to the end of the media and wraps back to [a]. Both
     * null clears the loop. The armed points are published as [PlayerSnapshot.abLoopA] and
     * [PlayerSnapshot.abLoopB], and they belong to the player, not the media: like [setSpeed]
     * they survive seeks and the next [open].
     *
     * Each turn of the section is opened at [a] in the background before the one that plays
     * reaches [b], and its first sample follows the last one before [b] in the device's ring, the
     * way a gapless queue item follows the one before it: the phrase repeats in time, with no
     * silence and no [PlaybackStatus.Buffering] between turns, and nothing from past [b] is heard
     * or shown. Where that cannot happen, a turn jumps back by an ordinary precise seek, as
     * `docs/gapless-queue.md` describes. Either way the loop needs a seekable source. Arming it
     * while an unseekable one plays is refused, and the refusal is published as a
     * [PlaybackWarning.CommandRefused] on [events] and the warning history, because this member
     * does not wait for the engine. A loop armed earlier stays armed through the open of an
     * unseekable item, does not run on it, and that open publishes the same warning.
     *
     * @throws IllegalArgumentException when a point is negative or infinite, when [b] alone is given, or
     *         when [b] is not after [a].
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setAbLoop(a: Duration?, b: Duration? = null) {
        checkAbLoop(a, b)
        core.post(CoreCommand.SetAbLoop(a, b, CompletableDeferred()))
    }

    /**
     * An A-B loop that plays as often as [rounds] says, with a silent pause and a change of speed between two rounds
     * (#1763). The first round starts when playback reaches the section, and [PlayerSnapshot.loopRound] counts from
     * there. Rounds with no pause follow each other with no gap, as in the loop without a count.
     *
     * In the pause, the sound ends exactly at [b], the last picture stays and the status is
     * [PlaybackStatus.Paused]. When the section reaches the end of the media, the status is [PlaybackStatus.Ended]
     * instead. A `play` in the pause starts the next round at once, and a `pause` holds the player there.
     *
     * The loop ends after its last round, with a seek out of the section, and with another item. Then
     * [PlayerSnapshot.abLoopA] and [PlayerSnapshot.abLoopB] are null. A [memento] does not hold such a loop.
     *
     * @throws IllegalArgumentException when a point is negative or infinite, or when [b] is not after [a].
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setAbLoop(a: Duration, b: Duration?, rounds: LoopRounds) {
        checkAbLoop(a, b)
        core.post(CoreCommand.SetAbLoop(a, b, CompletableDeferred(), rounds))
    }

    /**
     * Draws the picture on screen again (#438), for a surface that was replaced and came back
     * empty, as an Android view's does when its application returns to the foreground. A paused or
     * ended player decodes the picture it shows once more and presents it, and its position and its
     * status stay as they are, so an ended player stays [PlaybackStatus.Ended] and [play] still
     * starts it from the beginning. A playing player needs nothing, because its next frame comes on
     * its own, and a source that cannot seek cannot decode a past picture again. Fire and forget.
     *
     * A change of the picture's look while paused redraws by itself on a renderer that cannot redraw
     * from a copy, so this is only for a surface the engine cannot know came back.
     */
    @Throws(IllegalStateException::class)
    public fun redrawPicture() {
        core.post(CoreCommand.RedrawPicture(CompletableDeferred()))
    }

    /**
     * Sets how the picture occupies its surface: whole picture letterboxed ([VideoScale.Fit],
     * the default), viewport filled with the overhang cropped ([VideoScale.Fill]), or both axes
     * stretched independently ([VideoScale.Stretch]).
     *
     * Legal at any time, renderer attached or not; the mode belongs to the player and every
     * renderer is told it on attach. Pixel aspect and container rotation are honoured in every
     * mode. The current mode is published as [PlayerSnapshot.videoScale].
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setVideoScale(mode: VideoScale) {
        core.post(CoreCommand.SetVideoScale(mode, CompletableDeferred()))
    }

    /**
     * Sets the live picture controls: brightness, contrast, saturation, hue and gamma, mpv's `eq`.
     *
     * Legal at any time, renderer attached or not, exactly like [setVideoScale]: the value
     * belongs to the player, every renderer is told it on attach, and a change lands on the very
     * next drawn frame with no decoder or pipeline work at all. Pass
     * [VideoAdjustments.Identity] to reset. Published as [PlayerSnapshot.videoAdjustments].
     *
     * Not every renderer draws them: the desktop canvas view, the web canvas and Apple's picture
     * in picture layer show the decoded picture as it is. With such a renderer attached the player
     * warns [PlaybackWarning.PictureControlsUnavailable] once, rather than drop the value with
     * nothing said (#610).
     *
     * @throws IllegalArgumentException outside the documented ranges: brightness -1..1,
     *         contrast 0..2, saturation 0..2, hue -180..180, all finite, and gamma
     *         0.5..2. [VideoAdjustments] refuses them when it is built.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setVideoAdjustments(value: VideoAdjustments) {
        core.post(CoreCommand.SetVideoAdjustments(value, CompletableDeferred()))
    }

    /**
     * Sets how much work the renderer spends on the picture beyond decoding it correctly:
     * dithering, debanding, and which kernel resamples the frame.
     *
     * Delivered exactly like [setVideoAdjustments]: the value belongs to the player, every renderer
     * is told it on attach, and a change lands on the next drawn frame with no pipeline work. A
     * renderer honours what it can and ignores the rest, so this never fails and never blocks. A
     * renderer with no shader of its own applies none of it, and the player then warns
     * [PlaybackWarning.RenderQualityUnavailable] once, rather than drop the value with nothing said.
     * The same warning comes when [RenderQuality.smoothMotion] is on and the renderer cannot mix frames.
     * [RenderQuality.Off] reproduces the plain decoded picture byte for byte.
     *
     * @throws IllegalArgumentException on a non-finite or negative debanding parameter.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setRenderQuality(value: RenderQuality) {
        core.post(CoreCommand.SetRenderQuality(value, CompletableDeferred()))
    }

    /**
     * Sets how HDR video reaches the screen. A renderer that can show HDR applies the change to its
     * next frame, and the Android Surface path to its next open. [PlayerSnapshot.videoDynamicRange]
     * says what the screen shows.
     */
    @Throws(IllegalStateException::class)
    public fun setHdrPolicy(value: HdrPolicy) {
        core.post(CoreCommand.SetHdrPolicy(value, CompletableDeferred()))
    }

    /**
     * Sets whether flashing video is dimmed (#500): while the picture flashes more than three times
     * in a second over a large part of it, the renderer dims it so each flash stays under the
     * general flash threshold, and lets it back once the flashing stops. A frame outside such a run
     * is never touched. [FlashGuard.FollowSystem], the default, follows Apple's Dim Flashing Lights
     * and is off elsewhere.
     *
     * Delivered like [setVideoAdjustments]: the value belongs to the player and every renderer is
     * told it on attach. A renderer with no guard ignores it; `docs/video-flash-guard.md` lists
     * which have one. Published as [PlayerSnapshot.flashGuard].
     */
    @Throws(IllegalStateException::class)
    public fun setFlashGuard(mode: FlashGuard) {
        core.post(CoreCommand.SetFlashGuard(mode, CompletableDeferred()))
    }

    /**
     * Limits the variant the player chooses from an adaptive stream, for the item that plays and for
     * every item after it, or lifts a limit with null: a data saver, or the limit of a subscription
     * (#1175). [maxBitrate] is in bits per second and [maxVideoHeight] in pixels.
     *
     * The automatic choice stays on, inside the limits. When the variant that plays is past them,
     * the player moves to the largest one inside them, or to the lowest one when none is; while
     * paused, with the next play. An item that states its own limits in [DemuxPolicy] keeps the
     * stricter of the two. A variant pinned with [selectVariant] is not moved.
     */
    @Throws(IllegalArgumentException::class)
    public fun setVariantLimits(maxBitrate: Long?, maxVideoHeight: Int?) {
        checkVariantLimits(maxBitrate, maxVideoHeight)
        core.setVariantLimits(maxBitrate, maxVideoHeight)
    }

    /** The bitrate limit [setVariantLimits] set, seeded from [PlayerConfig.maxBitrate]. Null for none. */
    public val maxBitrate: Long? get() = core.variantLimits.maxBitrate

    /** The picture height limit [setVariantLimits] set, seeded from [PlayerConfig.maxVideoHeight]. Null for none. */
    public val maxVideoHeight: Int? get() = core.variantLimits.maxVideoHeight

    /**
     * Makes playback follow [clock], or nothing when it is null. Legal at any time, and it lasts
     * across items until it is replaced. See [ExternalClock] for how each answer is followed, and
     * [PlayerConfig.externalClock] for the largest speed change it may use.
     */
    @Throws(IllegalStateException::class)
    public fun setExternalClock(clock: ExternalClock?) {
        core.post(CoreCommand.SetExternalClock(clock, CompletableDeferred()))
    }

    /**
     * Sets the framing controls: a forced display aspect, magnification, and pan, mpv's
     * `video-aspect-override`, `video-zoom` and `video-pan-x`/`-y`.
     *
     * Folded into the same one-pass geometry [setVideoScale] drives, so it costs nothing per
     * frame and composes with every scale mode: the aspect override reshapes the content, the
     * mode fits it, the zoom scales the fitted rectangle about its centre, and the pan moves it
     * by a fraction of its own drawn size. Pass [VideoTransform.Identity] to reset. Published as
     * [PlayerSnapshot.videoTransform].
     *
     * It also turns the picture in quarter steps and mirrors it either way (#428), on top of what
     * the file asks for, and every renderer, the subtitles, picture in picture and [captureFrame]
     * follow the turn.
     *
     * @throws IllegalArgumentException outside the documented ranges: aspect 0.1..10 (or null),
     *         zoom 0.25..4, pan -1..1 on each axis, all finite, and a turn of 0, 90, 180 or 270.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setVideoTransform(value: VideoTransform) {
        core.post(CoreCommand.SetVideoTransform(value, CompletableDeferred()))
    }

    /**
     * Cuts the black bars that are part of a film's picture, so that the film fills the screen as well as it can (#1649).
     * Off by default. Published as [PlayerSnapshot.cutsBlackBars], and what it cuts as [PlayerSnapshot.cutEdges].
     *
     * The player looks at a small copy of the picture five times a second. It cuts after about a second in which every picture
     * had the same bars, and takes longer for bars that look like something else: at all four sides, or of different width at
     * two opposite sides. A dark scene is not cut, because most of the picture between the bars must be lit. Light in a part
     * that was cut brings the part back with the next picture, for example when the shape of the film changes. When it was only
     * a few words, such as a subtitle that is part of the picture, the bars stay for at least half a minute.
     *
     * Subtitles stay readable: a picture subtitle that its disc put into a bar moves into the picture. Screenshots and
     * [pictureColors] leave the bars out too. Nothing is cut from a 360 degree or a stereo 3D film, and a paused film
     * keeps its bars until it plays.
     */
    @Throws(IllegalStateException::class)
    public fun setCutsBlackBars(on: Boolean) {
        core.post(CoreCommand.SetCutsBlackBars(on, CompletableDeferred()))
    }

    /**
     * Cuts edges that the app names from every picture, or none with null (#1649). The counts are in stored pixels, on top of
     * what the file itself asks to cut, and before the picture is turned or mirrored. It stands before
     * [setCutsBlackBars], and a paused player shows it at once.
     *
     * It stays for the items after this one. A picture that is too small for it, a 360 degree and a stereo 3D one show
     * whole: [PlayerSnapshot.pictureCrop] has what was asked for, and [PlayerSnapshot.cutEdges] what is cut now.
     *
     * @throws IllegalArgumentException when a count is negative.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setPictureCrop(crop: PictureCrop?) {
        require(crop == null || (crop.top >= 0 && crop.bottom >= 0 && crop.left >= 0 && crop.right >= 0)) {
            "the counts of a crop must not be negative, was $crop"
        }
        core.post(CoreCommand.SetPictureCrop(crop, CompletableDeferred()))
    }

    /**
     * Turns the view into a 360 degree video, or switches it to the flat picture (#460), for
     * example from a drag gesture or the device's rotation sensor. It applies to every item from
     * now on and changes nothing for a flat video. Published as [PlayerSnapshot.sphericalView].
     *
     * A video is 360 degree when its track has a [TrackInfo.projection]. A renderer that draws a
     * view into it draws the new view with the next display refresh, so turning it costs no
     * decoding and drops no frame, and a paused player shows it at once. While the view is
     * projected the scale mode and [VideoTransform] do not apply, and the field of view is the
     * view's zoom. A renderer that cannot draw a view shows the flat picture and warns
     * [PlaybackWarning.ProjectionUnavailable].
     *
     * @throws IllegalArgumentException when a value is not finite, the pitch is outside -90 to 90,
     *         or the field of view is outside 30 to 120.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setSphericalView(view: SphericalView) {
        core.post(CoreCommand.SetSphericalView(view, CompletableDeferred()))
    }

    /**
     * Chooses what the player shows of a stereo 3D video (#697), one whose video track has a
     * [TrackInfo.stereo3d]: one eye, the whole picture as stored, or a red and cyan anaglyph. It
     * applies to every item from now on and changes nothing for a video with one view. Published as
     * [PlayerSnapshot.stereo3dMode]. The default, [Stereo3dMode.PrimaryEye], shows the eye the file
     * names, or the left one.
     *
     * A one-eye mode cuts the picture to that eye's half before it is fitted, and before a 360
     * degree video is mapped onto the sphere, on every renderer. A change while a stereo video
     * plays takes the picture through its decoder again from the keyframe before the position, as
     * a change of video track does. [Stereo3dMode.Anaglyph] needs a renderer that draws one; on
     * any other the player shows the primary eye and warns [PlaybackWarning.Stereo3dModeUnavailable].
     */
    @Throws(IllegalStateException::class)
    public fun setStereo3dMode(mode: Stereo3dMode) {
        core.post(CoreCommand.SetStereo3dMode(mode, CompletableDeferred()))
    }

    /**
     * Shifts subtitle timing by [value]. Positive shows cues later. Applies to the cues already
     * on screen at the next pass, no reopen and no reselection.
     *
     * @throws IllegalArgumentException when [value] is not finite or is more than [DELAY_MAX] either way.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setSubtitleDelay(value: Duration) {
        checkDelay("subtitle delay", value)
        core.post(CoreCommand.SetSubtitleDelay(value, CompletableDeferred()))
    }

    /**
     * Shows the subtitle lines at their own times multiplied by [value], and then the delay later (#1762), for subtitles that
     * were made for a version of the film with another picture rate. [SubtitleRates] has the usual values, and
     * [SubtitleTiming.fromTwoLines] finds one from two lines. It applies at once, also to the lines on the screen, and
     * stays for the next item as the delay does.
     *
     * A file beside the film is read whole, so all of its lines show. Of a track inside the film, the player knows only the lines
     * near the place it reads, so far from the start some of them can be missing for a while after a jump, and with a
     * value below 1 they can stay away.
     *
     * @throws IllegalArgumentException when [value] is not within [SubtitleTiming.STRETCH_MIN]..[SubtitleTiming.STRETCH_MAX].
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setSubtitleStretch(value: Double) {
        SubtitleTiming.checkStretch(value)
        core.post(CoreCommand.SetSubtitleStretch(value, secondary = false, CompletableDeferred()))
    }

    /** [setSubtitleStretch] for the second subtitle track, that of [selectSecondarySubtitle] (#1762). */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setSecondarySubtitleStretch(value: Double) {
        SubtitleTiming.checkStretch(value)
        core.post(CoreCommand.SetSubtitleStretch(value, secondary = true, CompletableDeferred()))
    }

    /**
     * Scales subtitle text over the authored size. The active cues re-rasterise at the new size
     * immediately; 1.0 is the authored size.
     *
     * @throws IllegalArgumentException unless finite and greater than zero.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setSubtitleScale(value: Float) {
        checkSubtitleScale(value)
        core.post(CoreCommand.SetSubtitleScale(value, CompletableDeferred()))
    }

    private fun checkSubtitleScale(value: Float) =
        require(value.isFinite() && value > 0f) { "subtitle scale must be finite and positive, was $value" }

    /**
     * Overrides the authored subtitle style with the viewer's own, or clears the override.
     *
     * Fields set on the override replace the authored value on every span; null fields keep the
     * author's. Applies to the text showing now, not just to the next cue. Bitmap subtitles are
     * untouched, and so are the signs that an ASS script places itself when libass draws it.
     * [PlayerSnapshot.subtitleStyle] reports what is set.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setSubtitleStyle(override: io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride?) {
        core.post(CoreCommand.SetSubtitleStyle(override, CompletableDeferred()))
    }

    /**
     * Has [filter] change each line of text subtitles before it shows, on the first and the second
     * subtitle, in every item, until another filter or null takes its place (#1638). See
     * [SubtitleLineFilter] for when it is asked.
     *
     * [subtitleCues] has the lines that the filter answered. [subtitleLines] has
     * the lines as the file has them. Picture subtitles have no text and do not go through it.
     */
    @Throws(IllegalStateException::class)
    public fun setSubtitleLineFilter(filter: SubtitleLineFilter?) {
        core.post(CoreCommand.SetSubtitleLineFilter(filter, CompletableDeferred()))
    }

    /**
     * Puts the caption look of the system above the app's style and scale, or takes it away again
     * with null. While one is set, [setSubtitleStyle], [setSubtitleScale] and [restore] change only
     * what shows after it, and [memento] keeps the app's own (#1303).
     */
    @KitePlayerInternalApi
    @HiddenFromObjC
    @JvmSynthetic
    @Throws(IllegalStateException::class)
    public fun setSystemCaptionLook(look: io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook?) {
        core.post(CoreCommand.SetSystemCaptionLook(look, CompletableDeferred()))
    }

    /**
     * Moves the subtitles up the screen: [value] is where the implicit bottom stack anchors, as
     * a fraction of the viewport height, mpv's `sub-pos` over 100. 1.0, the default, is the
     * ordinary bottom edge; 0.9 lifts the stack a tenth of the screen, which is what a viewer
     * with a player bar over their subtitles wants. Explicitly positioned cues are the author's
     * word and do not move. The active cues re-rasterise immediately; published as
     * [PlayerSnapshot.subtitlePosition].
     *
     * @throws IllegalArgumentException unless finite and within 0.1 to 1.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setSubtitlePosition(value: Float) {
        checkSubtitlePosition(value)
        core.post(CoreCommand.SetSubtitlePosition(value, CompletableDeferred()))
    }

    private fun checkSubtitlePosition(value: Float) = require(value.isFinite() && value in 0.1f..1f) {
        "subtitle position must be within 0.1..1, was $value"
    }

    /**
     * Keeps subtitles inside the safe area of the output: [value] holds an inset from each edge,
     * each a fraction of the output. The built-in text drawing lays cues out inside what is left,
     * as if it were the whole output, and a typeset ASS track keeps its author's placement. The
     * active cues re-rasterise immediately. docs/subtitle-placement.md has the whole rule.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setSubtitleSafeArea(value: io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea) {
        core.post(CoreCommand.SetSubtitleSafeArea(value, CompletableDeferred()))
    }

    /**
     * Keeps subtitles above the player's own controls while they show: [bottom] is how far up the
     * output they cover, a fraction of its height, and 0 when they are hidden (#648). The engine
     * raises the bottom of [setSubtitleSafeArea]'s area to it, so the application's own safe area
     * stays as the application set it, and nothing of this reaches the snapshot or a memento. For
     * KitePlayer's default controls; an application that draws its own sets a safe area instead.
     */
    @HiddenFromObjC
    @JvmSynthetic
    @KitePlayerInternalApi
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setControlsInset(bottom: Float) {
        require(bottom.isFinite() && bottom in 0f..1f) { "the controls inset must be within 0..1, was $bottom" }
        core.post(CoreCommand.SetControlsInset(minOf(bottom, MAX_CONTROLS_INSET), CompletableDeferred()))
    }

    /**
     * Draws only the forced pictures of a Blu-ray or DVD subtitle track, or every picture again
     * (#513), as mpv's `sub-forced-events-only`. [SubtitleConfig.forcedPicturesOnly] says what
     * that means and is where the player starts. Applies to the subtitles showing now, with no
     * reselection; published as [PlayerSnapshot.forcedPicturesOnly].
     */
    @Throws(IllegalStateException::class)
    public fun setForcedPicturesOnly(value: Boolean) {
        core.post(CoreCommand.SetForcedPicturesOnly(value, CompletableDeferred()))
    }

    /**
     * Delays the sound against the picture by [value], mpv's `audio-delay` sign. A positive value
     * presents every video frame that much earlier. It is for sound that reaches the ear early.
     *
     * Sound that reaches the ear late, such as Bluetooth latency the device does not report, needs
     * a negative value: -200 ms holds the picture back by 200 ms. The audio samples are never
     * touched, so the change is instant and free, and the picture walks over smoothly within a
     * frame or two rather than jumping.
     *
     * @throws IllegalArgumentException when [value] is not finite or is more than [DELAY_MAX] either way.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setAudioDelay(value: Duration) {
        checkDelay("audio delay", value)
        core.post(CoreCommand.SetAudioDelay(value, CompletableDeferred()))
    }

    /**
     * Keeps a sound delay for each output (#1753). A wireless speaker that needs 200 ms then leaves the delay of the
     * phone's own speaker alone, and a change of the output brings the right delay with it.
     *
     * [delays] holds the delays from an earlier run, by [AudioRoute.id], and is empty the first time. From then on
     * [setAudioDelay] sets the delay of the output that plays, and [PlayerSnapshot.audioDelays] has all of them for
     * the app to store. An output with no delay of its own gets the one under the empty id, or none. The empty id also
     * stands for the output of a platform that does not name it. A delay that is set when this is turned on stays with
     * the output that plays.
     *
     * Null, which is the start, goes back to one delay for every output: the one that is set now.
     *
     * @throws IllegalArgumentException when a delay is not finite or is more than [DELAY_MAX] either way.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setAudioDelays(delays: Map<String, Duration>?) {
        delays?.values?.forEach { checkDelay("audio delay", it) }
        core.post(CoreCommand.SetAudioDelays(delays?.toMap(), CompletableDeferred()))
    }

    /**
     * Loads a subtitle FILE during playback, appends it to [PlayerSnapshot.tracks] as an
     * external track, selects it, and returns its id once it is really showing.
     *
     * It reads the formats an open-time [SubtitleSource] does, through the same path: see there.
     *
     * The file takes the place of the subtitle that is on, without a pause in the picture or the
     * sound. A selection that does not apply takes the appended track back out of
     * [PlayerSnapshot.tracks] rather than leaving a row nothing can show.
     *
     * With [select] false the track is only added, for a menu to offer, and what shows stays.
     *
     * The file then belongs to its item, as the ones in `MediaItem.externalSubtitles` do. It is there
     * again when the queue comes back to the item and in a [memento]. A file added while an interstitial
     * plays in the place of the item shows when the item returns.
     *
     * @throws IllegalStateException when nothing is open, or when the selection was replaced or
     *         torn down before it applied.
     * @throws IllegalArgumentException when the file cannot be read, cannot be parsed, or
     *         parses to no cues; the message says which.
     */
    @Throws(Exception::class)
    public suspend fun addExternalSubtitle(source: SubtitleSource, select: Boolean = true): TrackId =
        core.addExternalSubtitle(source, select)

    /**
     * The hash and the size by which subtitle sites know a film (#1633): of the open item, or of [media].
     *
     * It reads the first and the last 64 KiB through the item's own reader, beside the playback, and it works for
     * a file, an address, a network share and a reader of the app. Of an item with [MediaItem.parts] it reads the first file.
     *
     * Null for what has no such bytes: a live stream, an HLS or DASH stream, a source that cannot be sought or states no
     * size, a file smaller than 128 KiB, and one whose start or end is empty, such as an unfinished download.
     *
     * @throws PlaybackException when the bytes cannot be reached.
     * @throws IllegalStateException when [media] is null and nothing is open.
     */
    @Throws(Exception::class)
    public suspend fun fingerprint(media: MediaItem? = null): MediaFingerprint? = core.fingerprint(media)

    /**
     * Asks [provider] for subtitle files that fit the open item (#1633). Give the chosen one to
     * [addExternalSubtitle], as `addExternalSubtitle(choice.source)`.
     *
     * The provider gets the [fingerprint], the title, the season, the episode and the languages. Without
     * [languages] those are [SubtitleConfig.preferredLanguages]. Without [season] and [episode] the player takes them
     * from a file name such as `Show.S02E05.mkv`.
     *
     * @throws IllegalStateException when nothing is open. A failure of [provider] is thrown on as it is.
     */
    @Throws(Exception::class)
    public suspend fun findSubtitles(
        provider: SubtitleProvider,
        languages: List<String> = emptyList(),
        season: Int? = null,
        episode: Int? = null,
    ): List<SubtitleChoice> = core.findSubtitles(provider, languages, season, episode)

    /**
     * Adds a subtitle track to the open item whose lines the app gives while the film plays, such as those
     * of a speech recogniser, a translator or live captions (#1637). It has no lines yet:
     * [SubtitleLineTrack.add] gives it one.
     *
     * The track is in [PlayerSnapshot.tracks] under [title] and [language], and behaves like any other: the
     * delay, the style, the size and the second subtitle line apply to it. With [select] false it is only
     * added, for a menu to offer, and what shows stays. A track added while an interstitial plays in the place
     * of the item is listed, and shows, when the item returns.
     *
     * @throws IllegalStateException when nothing is open, or when the selection was replaced or torn down
     *         before it applied.
     */
    @Throws(Exception::class)
    public suspend fun addSubtitleTrack(title: String, language: String? = null, select: Boolean = true): SubtitleLineTrack =
        core.addSubtitleTrack(title, language, select)

    @Deprecated("Kept for binary compatibility.", level = DeprecationLevel.HIDDEN)
    @Throws(Exception::class)
    public suspend fun addExternalSubtitle(source: SubtitleSource): TrackId = core.addExternalSubtitle(source)

    /**
     * Opens an audio file or stream during playback to play beside the media, such as a dub, adds its
     * tracks to [PlayerSnapshot.tracks], selects the first, and returns its id once it plays (#1297). While an
     * interstitial plays in the place of the item, it returns the id at once, and the file plays when the item returns.
     * With a [PlayerConfig.itemResolver] that lists audio files of its own, the track can have another id then, which
     * [Tracks.selectedAudio] gives.
     *
     * It plays as an input of [MediaItem.externalAudio] does: see [AudioSource]. The picture goes on
     * meanwhile. The item then holds [source] in its [MediaItem.externalAudio], so a later open of
     * the item, a repeat and a [memento] have the file too.
     *
     * @throws IllegalArgumentException when [source] cannot be opened or holds no audio track. The
     *         player is as it was.
     * @throws IllegalStateException when nothing is open, when a recording runs, or when the media or
     *         the selection changed before the file played.
     * @throws UnsupportedOperationException for an item that plays an ordered edition, or a live
     *         stream whose codec changes along it.
     */
    @Throws(Exception::class)
    public suspend fun addExternalAudio(source: AudioSource): TrackId = core.addExternalAudio(source)

    /**
     * Reads an external subtitle track's file again, in [encoding], and puts the new reading in
     * place of the old one (#515).
     *
     * For a viewer looking at garbled letters. [PlaybackWarning.SubtitleCharsetGuessed] says when a
     * file's encoding was guessed, and an application can offer [SubtitleSource.ENCODINGS] as a
     * "Text encoding" menu and call this with the one chosen. The file is read in it as it is, with
     * no guess, and a file that is not in it still loads, read as told, so the viewer sees what the
     * choice does. Null decides from the bytes again, as the first read did, which also suits a
     * file corrected on disk since it was loaded, because the file itself is read again.
     *
     * The track keeps its id, its place in [PlayerSnapshot.tracks], and its selection as the
     * subtitle or the secondary subtitle, and playback does not move. A read that fails leaves the
     * track as it was. Works for any external track: one declared in [MediaItem.externalSubtitles]
     * or one added with [addExternalSubtitle]. The choice holds for this load of the track: the
     * item's own [SubtitleSource] is unchanged, so opening the item again reads the file as that
     * source says, and an application that wants the choice to last sets [SubtitleSource.encoding].
     *
     * @throws IllegalStateException when nothing is open, when the media changes before the file
     *         is read, or when a later reload of the same track replaced this one.
     * @throws IllegalArgumentException when [track] is not an external subtitle track of the open
     *         media, when [encoding] is not one of [SubtitleSource.ENCODINGS] or a label for one, or
     *         when the file cannot be read, cannot be parsed, parses to no cues, or is to be read in
     *         an East Asian encoding the backend has no table for; the message says which.
     */
    @Throws(Exception::class)
    public suspend fun reloadExternalSubtitle(track: TrackId, encoding: String? = null) {
        require(encoding == null || SubtitleEncodings.canonical(encoding) != null) {
            "$encoding is not an encoding a subtitle file can be read in; the names are ${SubtitleSource.ENCODINGS.joinToString()}"
        }
        core.reloadExternalSubtitle(track, encoding)
    }

    /**
     * Opens [items] as the queue, starting at [startIndex], and returns paused on its first frame
     * exactly like [open].
     *
     * Each item's sound follows the one before it on the same audio device, with no gap, and
     * [LoopMode.All] wraps the end back to the start. [PlayerEvent.Ended] and then
     * [PlayerEvent.Opened] still fire per item, and the snapshot carries the queue and the moving
     * [PlayerSnapshot.queueIndex]. [QueueConfig] turns the gapless handoff off and names the cases
     * where an item opens from scratch instead. A plain [open] replaces the queue with the one
     * item it names.
     *
     * Legal from Idle, Ended and Failed, like [open]: replacing what is playing needs an explicit
     * [stop] first. [next] and [previous] move within an open queue, and [addToQueue] and the
     * other queue edits change it, without a stop.
     *
     * @throws IllegalArgumentException for an empty list or a start index outside it.
     * @throws IllegalStateException when the player is not Idle, Ended or Failed.
     * @throws PlaybackException when the starting item cannot be opened, exactly like [open].
     */
    @Throws(Exception::class)
    public suspend fun openQueue(items: List<MediaItem>, startIndex: Int = 0) {
        core.noteTransport()
        core.openQueue(items, startIndex)
    }

    /**
     * The items of the playlist file at [uri], for [openQueue] once the application has filtered or
     * ordered them (#490). See [Playlists] for what is read.
     *
     * The bytes come through the same doors as an external subtitle's: an http or https address
     * through the network resolver, with [headers], and a path from disk. Their encoding is decided
     * from the bytes as a subtitle file's is, so a list another player wrote in a legacy code page
     * keeps its titles. A list it names is read in its place, one level deep, and the items it names
     * from the playlist's own server carry [headers] too.
     *
     * A list on disk is often older than the files beside it. An entry whose file is not there as written is looked for
     * with its percent escapes decoded, by the last parts of its path at the list, and for a cue sheet under the ending
     * of another sound file (#1879). One that is not found stays as the list has it. [Playlists] alone does none of this.
     *
     * @throws PlaybackException with [PlaybackError.SourceUnavailable] when the list cannot be
     *         read, and with [PlaybackError.NotMedia] when it is no playlist, names nothing, or names
     *         itself, the reason in its detail (#654).
     */
    @Throws(Exception::class)
    public suspend fun readPlaylist(uri: String, headers: Map<String, String> = emptyMap()): List<MediaItem> =
        core.readPlaylist(uri, headers)

    /**
     * [readPlaylist], with what the list says about each item, such as its length, its picture and the
     * group of an IPTV channel (#1258). See [Playlists.entries]. It throws what [readPlaylist] throws.
     */
    @Throws(Exception::class)
    public suspend fun readPlaylistEntries(uri: String, headers: Map<String, String> = emptyMap()): List<PlaylistEntry> =
        core.readPlaylistContents(uri, headers).entries

    /**
     * [readPlaylistEntries], with what the list says about itself: its title, its author, its picture and the TV
     * guides it names (#1881). For a list that names other lists, these are of the one at [uri]. It throws what
     * [readPlaylist] throws.
     */
    @Throws(Exception::class)
    public suspend fun readPlaylistContents(uri: String, headers: Map<String, String> = emptyMap()): PlaylistContents =
        core.readPlaylistContents(uri, headers)

    /**
     * Opens the playlist file at [uri] as the queue, starting at [startIndex]: [readPlaylist] and
     * then [openQueue], with what each throws. The picture that the list names for an item shows until the
     * item's own is read.
     */
    @Throws(Exception::class)
    public suspend fun openPlaylist(uri: String, startIndex: Int = 0, headers: Map<String, String> = emptyMap()) {
        openQueue(readPlaylistEntries(uri, headers).map { it.item }, startIndex)
    }

    /**
     * Opens the next queue item, keeping the play or pause intent.
     *
     * @throws IllegalStateException with no queue, or at the last item unless [LoopMode.All]
     *         makes the ends meet.
     */
    @Throws(Exception::class)
    public suspend fun next() {
        core.noteTransport()
        core.queueNext()
    }

    /**
     * Opens the previous queue item, keeping the play or pause intent.
     *
     * @throws IllegalStateException with no queue, or at the first item unless [LoopMode.All]
     *         makes the ends meet.
     */
    @Throws(Exception::class)
    public suspend fun previous() {
        core.noteTransport()
        core.queuePrevious()
    }

    /**
     * What a previous button does in a music player, on the lock screen and in the ready made controls:
     * more than three seconds into the item it starts the item again, and nearer its start it opens the
     * item before. So the first press starts a song again and a second one right after goes back (#1760).
     *
     * With no item before, the item starts again at any position. An item that cannot seek only goes back,
     * and with nothing before it this does nothing. In a list of live channels every press goes to the
     * channel before, because a live stream has no start. [previous] always opens the item before.
     */
    @OptIn(KitePlayerInternalApi::class)
    @Throws(Exception::class)
    public suspend fun previousOrRestart() {
        val snapshot = state.value
        when (previousPress(position(), snapshot.seekable, snapshot.hasPrevious, isLive = progress.value.liveWindow != null)) {
            PreviousPress.Restart -> seek(Duration.ZERO)
            PreviousPress.GoBack -> previous()
            PreviousPress.Nothing -> Unit
        }
    }

    /**
     * Inserts [items] at [index], or at the end when [index] is null.
     *
     * The item that is playing keeps playing and is not reopened. [PlayerSnapshot.queueIndex]
     * follows it, so it moves by [items] size when the insert lands in front of it.
     *
     * A plain [open] counts as a queue of one here: the first edit writes that queue down rather
     * than refusing, so adding a second item never has to reopen the first.
     *
     * @throws IllegalArgumentException for an empty list, or an index outside 0..queue size. That
     *         upper bound is inclusive, because one past the end is where an append goes.
     * @throws IllegalStateException when nothing is open at all.
     */
    @Throws(Exception::class)
    public suspend fun addToQueue(items: List<MediaItem>, index: Int? = null) {
        core.addToQueue(items, index)
    }

    /** Inserts one item. See the list overload for everything else. */
    @Throws(Exception::class)
    public suspend fun addToQueue(item: MediaItem, index: Int? = null) {
        core.addToQueue(listOf(item), index)
    }

    /**
     * Removes the item at [index].
     *
     * Removing anything other than the playing item touches nothing but the list and the cursor.
     * Removing the PLAYING item opens whatever followed it, keeping the play or pause intent;
     * [LoopMode.All] wraps back to the front when it was the last one. With nothing to play after
     * it the player stops, and the rest of the queue stays where it is with the cursor resting on
     * its last item.
     *
     * @throws IllegalArgumentException for an index outside the queue.
     * @throws IllegalStateException when nothing is open at all.
     * @throws PlaybackException when the item that took its place could not be opened.
     */
    @Throws(Exception::class)
    public suspend fun removeFromQueue(index: Int) {
        core.removeFromQueue(index)
    }

    /**
     * Moves the item at [from] so that it sits at [to] in the new order.
     *
     * The playing item stays the playing item wherever it lands, and nothing is reopened, so this
     * is what a drag in a playlist should call.
     *
     * @throws IllegalArgumentException for an index outside the queue.
     * @throws IllegalStateException when nothing is open at all.
     */
    @Throws(Exception::class)
    public suspend fun moveInQueue(from: Int, to: Int) {
        core.moveInQueue(from, to)
    }

    /**
     * Plays the queue in [order], an order of your own (#1724): the positions in [PlayerSnapshot.queue], each one once.
     *
     * Shuffle goes on with it, and [setShuffle] with false brings the order of the list back. The item that plays goes
     * on, wherever it stands: what is ahead of it in [order] counts as played. The items of the queue do not move, a
     * [PlayerMemento] keeps the order, and an edit of the queue keeps it as it keeps a drawn one. A new queue, and a
     * new lap with [QueueConfig.reshuffleEachLap], take one from [QueueConfig.shuffleRule].
     *
     * @throws IllegalArgumentException when [order] does not name each position of the queue once.
     * @throws IllegalStateException when no queue is open.
     */
    @Throws(Exception::class)
    public suspend fun setQueueOrder(order: List<Int>) {
        core.setQueueOrder(order)
    }

    /**
     * Removes every item except the one playing, which is left at index 0 and is not reopened.
     *
     * @throws IllegalStateException when nothing is open at all.
     */
    @Throws(Exception::class)
    public suspend fun clearQueue() {
        core.clearQueue()
    }

    /**
     * Steps a PAUSED player by exactly one decoded frame and returns with it on screen.
     *
     * One DECODED frame, and not one nominal frame period, in both directions. That is what makes
     * it exact on variable frame rate, on B-frames, on repeated timestamps and on a container whose
     * declared frame rate is simply wrong.
     *
     * - [StepDirection.Forward] releases the next frame from the queue the decoder has already
     *   filled. It needs no seek, so it works on a source that cannot seek, and it repeats no
     *   decoding, so holding the key down is cheap.
     * - [StepDirection.Backward] lands on the last frame before the one on screen. The decoder has
     *   thrown that frame away, so the engine seeks to the keyframe before it and decodes forward.
     *   In a file with keyframes far apart, one step can decode every frame between two keyframes.
     *   The frame it stepped back from stays queued, so a forward step afterwards returns to it
     *   without a seek. Behind a seek that has not run yet, it steps back from that seek's target.
     *
     * Await each step before you send the next. Two backward steps sent together merge like two
     * seeks do, so they move one frame. Until playback resumes, [position] reports the frame on
     * screen. [play] resumes from that frame: when the sound is more than 100 ms behind it, play
     * first seeks to it.
     *
     * @throws IllegalStateException when nothing is open, while playing (a playing player is
     *         already stepping sixty times a second), when no frame arrived going forward, which at
     *         the end of the media means there is no next frame, at the first frame going backward,
     *         and when a backward step does not land, for example because stop or close came first.
     * @throws UnsupportedOperationException with no selected video track, and going backward on a
     *         source that cannot seek.
     */
    @Throws(Exception::class)
    public suspend fun stepFrame(direction: StepDirection = StepDirection.Forward) {
        core.stepFrame(direction)
    }

    /**
     * Which picture is on the screen: its time, its number and its timecode (#1788). The three name the same picture
     * each time the file is opened, so an app can keep a note by any of them.
     *
     * An MP4, MOV or AVI file with a fixed rate says enough for the number to come from the time at once. Any other file on
     * this device is read through once, the first time that this is asked, which takes a while for a long film. From a
     * server such a film has no numbers, only times.
     *
     * ```
     * val here = player.framePosition()
     * note(here.number, here.timecode)
     * player.seekToFrame(1520)
     * ```
     *
     * @throws IllegalStateException when nothing is open or the item has no picture.
     */
    @Throws(Exception::class)
    public suspend fun framePosition(): FramePosition = core.framePosition()

    /**
     * Goes to the picture with [number], as [framePosition] counts them, from 0, and returns when it is on the screen.
     *
     * @throws IllegalArgumentException when the item has no picture with that number.
     * @throws UnsupportedOperationException when its pictures cannot be counted, the source cannot seek, or the file
     *   states an end before that picture.
     * @throws IllegalStateException when nothing is open, and as [seek] does.
     */
    @Throws(Exception::class)
    public suspend fun seekToFrame(number: Long): Unit = seek(core.timeOfFrame(number))

    /**
     * Goes to the picture with [timecode], such as `01:00:12:08`, and returns when it is on the screen. A `;` or a `:` before
     * the last number are the same here, because the file says whether it skips numbers.
     *
     * @throws IllegalArgumentException when the item has no picture with that timecode.
     * @throws UnsupportedOperationException when the file states no timecode, or the source cannot seek.
     * @throws IllegalStateException when nothing is open, and as [seek] does.
     */
    @Throws(Exception::class)
    public suspend fun seekToTimecode(timecode: String): Unit = seek(core.timeOfTimecode(timecode))

    /**
     * Returns the newest presented frame as an owned, software-readable copy: the
     * documented use of [io.github.yuroyami.kiteplayer.spi.SoftwareReadableFrame].
     *
     * Playing, the copy is taken from the very next frame the schedule presents; paused, the
     * picture on screen is decoded and presented again and copied at the same boundary, with the
     * position where it was. That reads the media again, which would cut a recording, so a paused
     * capture is refused with an [IllegalStateException] while one runs. The copy is taken before the
     * renderer ever owns the frame, so it is always coherent.
     *
     * Three kinds of media answer in another way:
     * - A picture that stays on the screen for more than half a second, such as a slide of a lecture, is
     *   kept and answers at once. So is the last picture of a film whose sound goes on.
     * - A picture file and the cover of a song keep their one picture, which answers at any time: while
     *   the item plays, while it is paused and after its end.
     * - A source that cannot seek, such as a live stream or a camera, cannot read the picture on screen
     *   again. A paused player there moves on by one picture, as [stepFrame] does, and answers with
     *   that picture. The screen and the position move with it. A recording goes on.
     *
     * With [withSubtitles], the result also carries [CapturedFrame.overlay]: whatever text was on
     * screen, laid out for the FRAME's own size rather than for the display's. A screenshot of a
     * subtitled film without its subtitles is half a screenshot, and one carrying text laid out
     * for a screen of a different shape is worse than either. A styled ASS track is drawn by the
     * typesetter, as on the screen. Null there means nothing was showing
     * or this build has nothing to draw it with; the pixels are unaffected either way, so a caller
     * composites when it wants them burned in.
     *
     * @throws IllegalStateException when nothing is open, when a film has ended (seek first), and
     *         when stop, close, a new open or a track change ends the media before a frame arrives.
     * @throws UnsupportedOperationException with no selected video track, when a paused source
     *         that cannot seek has no further picture waiting, or when the presented frame is hardware-opaque with no readable
     *         planes (the direct MediaCodec tier; the software and download paths both capture).
     */
    @Throws(Exception::class)
    public suspend fun captureFrame(withSubtitles: Boolean = false): CapturedFrame =
        core.captureFrame(withSubtitles)

    /**
     * Takes the picture as the screen shows it, [width] by [height] pixels large (#1658): the view into a 360 degree video, or a
     * flat picture with its scale mode, its zoom, its pan, its turn and its bars, with the picture controls either way. Give the
     * size of the video's view on the screen, or a larger one of the same shape for a finer still.
     *
     * The result is that of [captureFrame], with the same rules and failures, and [CapturedFrame.view] says how to draw it.
     * `encodeImage` and `toRgba` of `kiteplayer-ffmpeg` do, with HDR brought down to standard range:
     *
     * ```kotlin
     * val still = player.captureView(1920, 1080).use { it.encodeImage(SnapshotFormat.Png) }
     * ```
     *
     * The renderer is not asked, so the still is the same on each of them, and a renderer that shows a 360 degree video flat
     * gives a still of the view too. What a renderer adds of its own, such as dithering, upscaling, the flash guard and the
     * red and cyan picture of a stereo 3D film, is not in it. [withSubtitles] lays the subtitles out for this size.
     *
     * @throws IllegalArgumentException when a side is not positive, or the view is too large for one array.
     */
    @Throws(Exception::class)
    public suspend fun captureView(width: Int, height: Int, withSubtitles: Boolean = false): CapturedFrame =
        core.captureView(width, height, withSubtitles)

    /**
     * The seek bar picture for [position] of the item that plays, or null when the item carries
     * no pictures or none stands for that position (#433). The pictures come from the item's
     * [MediaItem.thumbnails] file, or else from the stream itself, a DASH thumbnail set or an HLS
     * image playlist, or else from the film: for a file on this device, or as
     * [MediaItem.thumbnailsFromVideo] says, the picture is the keyframe at or before [position], and
     * [StreamThumbnail.start] says where that is (#1274). [Tracks.thumbnails] lists each kind. An image downloads only when it is asked
     * for, and a few recent ones are kept, so asking at every step of a scrub costs one download
     * for each image. The read runs on a thread of the player, one at a time, so any thread may
     * ask. A caller that cancels leaves a running download to finish, for the next step to use. When
     * several asks for a picture of the film wait, only the newest gets one and the others null. The picture's times count from the item's start, as [position] does.
     *
     * @throws IllegalStateException when the player is closed, declared for Swift as every other
     *         suspending call is (#652).
     */
    @Throws(Exception::class)
    public suspend fun thumbnailAt(position: Duration): StreamThumbnail? = core.thumbnailAt(position)

    /**
     * The picture of the chapter that plays at [position], or null when it has none or cannot be read (#1730). For a list of
     * chapters, ask with each [Chapter.start]. [chapterPicture] follows the playback by itself.
     *
     * Each call reads an address again, so keep what it gives. Right after an open it waits until the player has read the item's
     * [MediaItem.chaptersUri] and the tag of an MP3 file.
     *
     * @throws IllegalStateException when the player is closed.
     */
    @Throws(Exception::class)
    public suspend fun chapterPictureAt(position: Duration): CoverArt? = core.chapterPictureAt(position)

    /**
     * Reads the content behind an entry of [PlayerSnapshot.sessionData] that has an address (#1590). It comes as the
     * segments of the stream do: through the reader of the item, with its login and headers for the item's own server only.
     * A playlist on disk names only the files of its own folder. Nothing is kept, so a second call reads it again.
     *
     * @throws IllegalArgumentException when [data] has no [HlsSessionData.uri].
     * @throws IllegalStateException with no item open, or when the player is closed.
     * @throws PlaybackException with [PlaybackError.SourceUnavailable] when it cannot be read or is over 16 MB.
     */
    @Throws(Exception::class)
    public suspend fun loadSessionData(data: HlsSessionData): ByteArray = core.loadSessionData(data)

    /**
     * Starts copying what plays into a Matroska file at [path], with no re-encode.
     *
     * The file holds the selected video track and every audio and subtitle track, because the
     * player reads all of them, and the title and the other tags of the media. An MP4 text track is
     * written as SubRip. The chapters of the recorded part are in it when it ends. A subtitle format that Matroska cannot hold, such as
     * teletext, is left out with [PlaybackWarning.RecordingTrackLeftOut].
     *
     * The file holds what the viewer watches: it starts at the last video keyframe at or before the
     * picture on the screen, so its first picture decodes, and ends at the picture on the screen as
     * it stops. The player reads that part again from its source, which for a stream from a server
     * is a second download of the read-ahead, up to [BufferPolicy.totalDuration]. What was read and
     * not watched yet waits in memory, up to [BufferPolicy.totalBytes] beside the read-ahead.
     *
     * A source that cannot seek, such as a live stream, is recorded as the player reads it, from the
     * next keyframe on. That is ahead of the picture on the screen by the read-ahead, which stays
     * short on a live stream.
     *
     * [stopRecording], [stop] and [close] end the recording without a warning, unless the file holds
     * nothing, and then there is no file. Every other end warns [PlaybackWarning.RecordingStopped]: a
     * seek, the way back of an A-B loop or of a repeat, a move to another queue item, a video track
     * switch, or a write that failed. A jump always ends a recording, because a file with a jump in it
     * is not a recording.
     *
     * A file already at [path] is replaced when the first packet is written, not before. When
     * [path] is the file playing, through any link or spelling of it, the recording ends at that
     * first packet with [PlaybackWarning.RecordingStopped] and the file is left whole.
     *
     * @throws IllegalStateException when nothing is open, or when a recording already runs.
     * @throws UnsupportedOperationException when the backend cannot record. The FFmpeg backend
     *         records on every platform except the web, where a page has no file to write.
     * @throws IllegalArgumentException when the file at [path] cannot be created.
     */
    @Throws(Exception::class)
    public suspend fun startRecording(path: String) {
        core.startRecording(path)
    }

    /**
     * Starts the same recording into [sink], for a place that has no path (#1328): on Android a
     * document the user picked or a `MediaStore` entry, else an encrypted store or an upload. A sink
     * that cannot seek gets a file with no index, no length and no chapters.
     *
     * The player closes [sink] when the recording ends, however it ends. When this throws, the
     * recording never began and the caller still owns [sink]. Nothing checks that [sink] is another
     * place than the media that plays.
     *
     * @throws IllegalStateException when nothing is open, or when a recording already runs.
     * @throws UnsupportedOperationException when the backend cannot record to a sink. The FFmpeg
     *         backend can on every platform except the web.
     */
    @Throws(Exception::class)
    public suspend fun startRecording(sink: RecordingSink) {
        core.startRecording(sink)
    }

    /**
     * Stops the recording and finishes its file. Does nothing when no recording runs. Returns when the
     * file is whole, which takes up to 5 seconds when the source is slow to give the watched part again.
     */
    @Throws(Exception::class)
    public suspend fun stopRecording() {
        core.stopRecording()
    }

    /**
     * Records [media] into a Matroska file at [path] with a reader of its own, with no re-encode (#1537). It records
     * what the stream sends and not what the viewer watches, so a seek, a pause and another item leave it alone, and it
     * needs no playback at all. For the programme that plays, pass [PlayerSnapshot.media]. [startRecording] is for the
     * part that the viewer watches.
     *
     * The item opens as [open] opens it, with the settings of this player, and is read a second time: over a network
     * that is a second download, which [StreamRecordingState.bytesRead] counts. With [NetworkConfig.segmentStore] set, an
     * HLS or DASH segment that the player already read comes from there. A camera or a server that lets
     * each viewer in once may refuse it.
     *
     * The file holds the picture and every sound and text of its programme. [options] says when to begin and to end, and
     * when to go on in another file: those after `film.mkv` are `film-2.mkv`, `film-3.mkv` and so on, and no picture is
     * lost between two. A stream that is lost is opened again. A file can be played while it is written,
     * and after a crash up to its last seconds. A clip of [media] does not cut the recording, and a film is
     * read as fast as its source gives it.
     *
     * The recording ends with the player. [closeAndAwait] returns once its file is whole.
     *
     * @throws IllegalStateException when the player is closed.
     */
    @Throws(IllegalStateException::class)
    public fun recordStream(media: MediaItem, path: String, options: RecordingOptions = RecordingOptions()): StreamRecording {
        return core.recordStream(media, RecordingPlace(path, null), options)
    }

    /** The same recording into the places that [sinks] opens, one for each file. See [startRecording] for what a sink is. */
    @Throws(IllegalStateException::class)
    public fun recordStream(media: MediaItem, sinks: RecordingSinkFactory, options: RecordingOptions = RecordingOptions()): StreamRecording {
        return core.recordStream(media, RecordingPlace(null, sinks), options)
    }

    /**
     * Seeks to the start of a subtitle line and returns it once the line's first frame is on screen,
     * with [seek]'s contract (#491). [offset] 0 is the line showing, or the last line before now
     * when none shows, so a learner who missed a line hears it again; -1 and +1 are the previous
     * and the next line. Lines are the selected subtitle track's cues as far as the player has read
     * them, every cue of an external file and those an embedded track has delivered, at the times
     * they show with the subtitle delay. Repeated calls move one line each, a paused player
     * included, because each counts from where the last one went.
     *
     * @return where the line starts, in the item's time.
     * @throws IllegalStateException when no subtitle track is selected, or there is no such line,
     *         for example past the last one read so far, besides [seek]'s own refusals.
     */
    @Throws(Exception::class)
    public suspend fun seekToSubtitleLine(offset: Int = 0): Duration {
        val start = core.subtitleLineStart(offset)
        seek(start)
        return start
    }

    /**
     * Shifts the subtitle delay so the line [offset] lines away starts now (#491), for subtitles
     * that are out of sync by a line or so: +1 brings the next line forward to now, -1 holds the
     * previous one back to now, and 0 starts the line showing now. The result is the new delay,
     * published as [PlayerSnapshot.subtitleDelay] like a [setSubtitleDelay].
     *
     * @throws IllegalStateException when no subtitle track is selected, when there is no such line,
     *         or when the delay it needs is more than [DELAY_MAX] either way.
     */
    @Throws(IllegalStateException::class)
    public suspend fun stepSubtitleDelay(offset: Int): Duration = core.stepSubtitleDelay(offset)

    /** [stepSubtitleDelay] with the line that starts nearest to now, for a press when a voice starts (#1626). */
    @KitePlayerInternalApi
    @HiddenFromObjC
    @JvmSynthetic
    @Throws(IllegalStateException::class)
    public suspend fun alignSubtitle() {
        val _ = core.stepSubtitleDelay(null)
    }

    /**
     * The lines of the subtitle track [track] of the open item, for a transcript or a search (#1636).
     *
     * An external file gives all its lines at once. A track inside the media gives the lines that the
     * player has read so far, which it does while the track is selected and a little ahead of the
     * picture, and a new list as it reads more: [SubtitleLines.isComplete] says which it is, and
     * [readSubtitleLines] reads the rest without playing it. A live stream always goes on growing, and
     * keeps the newest lines. A slow collector gets the newest list and misses the ones between.
     *
     * The flow gives the first list at once, which can be empty, and ends when the item does. A
     * [reloadExternalSubtitle] gives a new list. Collecting it fails with an [IllegalStateException]
     * when nothing is open, with an [IllegalArgumentException] when [track] is not a subtitle track of
     * the item, and with an [UnsupportedOperationException] for a track of pictures, which has no text.
     */
    public fun subtitleLines(track: TrackId): kotlinx.coroutines.flow.Flow<SubtitleLines> = core.subtitleLines(track)

    /**
     * Reads every line of the subtitle track [track] of the open item, and plays nothing (#1636).
     *
     * A track inside the media is read to its end through an open of its own, as [scanAudio] reads a
     * sound, with the same rule for the item's reader. In a file that is the whole file, so over a slow
     * network it takes a while and costs the download; a caller that no longer wants it cancels.
     * [subtitleLines] fills as the read goes on, and holds the whole list after it. The lines of an
     * external file, and of a track that was read before, are there at once.
     *
     * @throws IllegalStateException when nothing is open, or when the item ends first.
     * @throws IllegalArgumentException when [track] is not a subtitle track of the item.
     * @throws UnsupportedOperationException for a track of pictures, and for one that cannot be read
     *         ahead: of a live stream, of the captions inside a picture, and of an edition that plays
     *         parts of other files. [subtitleLines] gives the lines of those as they play.
     */
    @Throws(Exception::class)
    public suspend fun readSubtitleLines(track: TrackId): SubtitleLines = core.readSubtitleLines(track)

    /**
     * The subtitle track [track] of the open item as a file, to translate it, to search in it or to take it to another
     * device (#1635). The app writes [SubtitleFile.bytes] where it wants them.
     *
     * Null for [format] keeps the one of the track: ASS for ASS and SSA with every style and the fonts of the film, WebVTT
     * for WebVTT, the pictures of a Blu-ray as they are, and SubRip for the rest. An ASS track in another format keeps its text,
     * its bold, italic and coloured parts and its corner, and loses the rest.
     *
     * The times are those of the item. [timing] moves them: `state.value.subtitleTiming` writes the present delay and
     * stretch into the file. A track inside the media is read to its end through an open of its own and
     * plays nothing, with the same costs as [readSubtitleLines].
     *
     * @throws IllegalStateException when nothing is open, or when the item ends first.
     * @throws IllegalArgumentException when [track] is not a subtitle track of the item.
     * @throws UnsupportedOperationException for a track that [readSubtitleLines] cannot read ahead, for pictures that are not
     *         from a Blu-ray or are a file of their own, and for a [format] that turns pictures into text or text into pictures.
     */
    @Throws(Exception::class)
    public suspend fun exportSubtitles(
        track: TrackId,
        format: SubtitleFileFormat? = null,
        timing: SubtitleTiming = SubtitleTiming(),
    ): SubtitleFile = core.exportSubtitles(track, format, timing)

    /**
     * [exportSubtitles] of [media], which need not be open. [track] is one of the tracks inside the media that [inspect] lists.
     * A Matroska file whose editions play its parts in another order gives the times of the file here.
     */
    @Throws(Exception::class)
    public suspend fun exportSubtitles(
        media: MediaItem,
        track: TrackId,
        format: SubtitleFileFormat? = null,
        timing: SubtitleTiming = SubtitleTiming(),
    ): SubtitleFile = core.exportSubtitles(media, track, format, timing)

    /**
     * The chapter whose span holds [position], or null before the first chapter or in media with
     * no chapter table. Pure over the published snapshot; pair it with [position] for the
     * chapter now playing.
     */
    public fun chapterAt(position: Duration): Chapter? =
        state.value.chapters.chapterHolding(position.inWholeMicroseconds)

    /**
     * Seeks to the start of chapter [index] and returns when its first frame is on screen, with
     * [seek]'s exact contract.
     *
     * @throws IllegalArgumentException when [index] is outside the chapter table, including for
     *         media with no chapters.
     */
    @Throws(Exception::class)
    public suspend fun seekToChapter(index: Int) {
        val chapters = state.value.chapters
        require(index in chapters.indices) {
            "chapter $index does not exist: this media has ${chapters.size} chapter(s)"
        }
        seek(chapters[index].start)
    }

    /**
     * Seeks to the start of the chapter after the one holding the current position, with [seek]'s
     * contract. Does nothing at the last chapter, and in media with no chapter table.
     */
    @Throws(Exception::class)
    public suspend fun nextChapter() {
        val here = position()
        val next = state.value.chapters.filter { it.start > here }.minByOrNull { it.start } ?: return
        seek(next.start)
    }

    /**
     * Seeks to the start of the current chapter, or of the previous one when less than three
     * seconds into the current one: the rule every music player has, so a second press means
     * "the one before". At the first chapter both readings restart it. In a gap between chapters
     * the last chapter to have started counts as the current one. Does nothing in media with no
     * chapter table.
     */
    @Throws(Exception::class)
    public suspend fun previousChapter() {
        val here = position()
        val chapters = state.value.chapters
        val current = chapters.filter { it.start <= here }.maxByOrNull { it.start } ?: return
        val target = if (here - current.start < CHAPTER_RESTART_WINDOW) {
            chapters.filter { it.start < current.start }.maxByOrNull { it.start } ?: current
        } else {
            current
        }
        seek(target.start)
    }

    /**
     * Positions to announce with [PlayerEvent.MarkerReached] as playback crosses them. Sorted by
     * the engine and replaced wholesale, so an empty list clears them. They belong to the player
     * rather than to the item: a new item starts with every marker armed. Playback pauses at a marker
     * whose [Marker.stops] is on, and [PlayerSnapshot.stoppedAtMarker] names it until playback goes on.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun setMarkers(markers: List<Marker>) {
        core.post(CoreCommand.SetMarkers(markers, CompletableDeferred()))
    }

    /**
     * Where playback is, as one value: the queue, the item, the position and every setting the
     * player holds, including balance, the equaliser, and every picture and subtitle setting.
     * Store it however you like and hand it back to [restore]. A player that opened
     * a single item reports a queue of one; a player with nothing open reports an empty queue and
     * an index of -1, which [restore] refuses.
     */
    @OptIn(KitePlayerInternalApi::class)
    public fun memento(): PlayerMemento {
        val appCaptionLook = core.appCaptionLook.value
        val snapshot = state.value
        val tracks = snapshot.tracks
        // What a lookup found has addresses that end, and the restored item is looked up again (#1573).
        val items = snapshot.queue.ifEmpty { listOfNotNull(snapshot.media) }
        // A quality that the player chose by itself holds for this network and this device alone.
        val automatic = snapshot.queue.isEmpty() && core.variantIsAutomatic.value
        val queue = items.map { it.ownWords() }.map { if (automatic) it.withoutVariant() else it }
        val furthest = items.map { core.furthestOf(it) }
        val index = if (snapshot.queue.isEmpty()) queue.lastIndex else snapshot.queueIndex
        fun saved(id: TrackId?, among: List<TrackInfo>) = id?.let { tracks.find(it) }?.let { TrackMemento.of(it, among) }
        return PlayerMemento(
            queue = queue,
            queueIndex = index,
            position = position(),
            speed = snapshot.speed,
            preservePitch = snapshot.preservePitch,
            volume = snapshot.volume,
            muted = snapshot.muted,
            loop = if (snapshot.loop == LoopMode.One && snapshot.loopRounds != null && snapshot.abLoopA == null) LoopMode.Off else snapshot.loop,
            shuffle = snapshot.shuffle,
            pauseAtItemEnd = snapshot.pauseAtItemEnd,
            furthestPositions = if (furthest.all { it == Duration.ZERO }) emptyList() else furthest,
            stoppedAtMillis = core.stoppedAtMillis(),
            subtitleDelay = snapshot.subtitleDelay,
            subtitleStretch = snapshot.subtitleStretch,
            secondarySubtitleStretch = snapshot.secondarySubtitleStretch,
            audioDelay = snapshot.audioDelay,
            audioDelays = snapshot.audioDelays,
            cutsBlackBars = snapshot.cutsBlackBars,
            audioLanguage = tracks.selectedAudio?.let { tracks.find(it) }?.language,
            subtitleLanguage = tracks.selectedSubtitle?.let { tracks.find(it) }?.language,
            subtitlesOff = tracks.selectedSubtitle == null && tracks.subtitles.isNotEmpty(),
            secondarySubtitleLanguage = tracks.selectedSecondarySubtitle?.let { tracks.find(it) }?.language,
            balance = snapshot.balance,
            stereoMode = snapshot.stereoMode,
            nightMode = snapshot.nightMode,
            dialogueLevelDb = snapshot.dialogueLevelDb,
            pitchSemitones = snapshot.pitchSemitones,
            skipSilence = snapshot.skipSilence,
            equalizer = snapshot.equalizer,
            // The app's own, never the system's, which the next run follows afresh (#1303).
            subtitleScale = appCaptionLook.scale,
            subtitlePosition = snapshot.subtitlePosition,
            forcedPicturesOnly = snapshot.forcedPicturesOnly,
            subtitleStyle = appCaptionLook.style,
            videoScale = snapshot.videoScale,
            videoTransform = snapshot.videoTransform,
            sphericalView = snapshot.sphericalView,
            videoAdjustments = snapshot.videoAdjustments,
            renderQuality = snapshot.renderQuality,
            hdrPolicy = snapshot.hdrPolicy,
            videoEnabled = snapshot.videoEnabled,
            queueOrder = if (snapshot.shuffle && snapshot.queue.isNotEmpty()) snapshot.queueOrder else emptyList(),
            flashGuard = snapshot.flashGuard,
            // A loop with rounds would come back as one without an end (#1763).
            abLoopA = snapshot.abLoopA.takeIf { snapshot.loopRounds == null },
            abLoopB = snapshot.abLoopB.takeIf { snapshot.loopRounds == null },
            stereo3dMode = snapshot.stereo3dMode,
            audioTrack = saved(tracks.selectedAudio, tracks.audio),
            subtitleTrack = saved(tracks.selectedSubtitle, tracks.subtitles),
            secondarySubtitleTrack = saved(tracks.selectedSecondarySubtitle, tracks.subtitles),
            maxBitrate = maxBitrate,
            maxVideoHeight = maxVideoHeight,
            audioOutputDevice = snapshot.audioSettings.outputDeviceId,
            videoTrack = tracks.selectedVideo?.let { chosen ->
                val pictures = tracks.video
                val place = pictures.indexOfFirst { it.id == chosen }
                if (pictures.size > 1 && place >= 0) TrackMemento(place, pictures[place].title) else null
            },
            cameraAngle = tracks.selectedAngle?.takeIf { tracks.streamAngles.isNotEmpty() }?.let { chosen ->
                TrackMemento(chosen, tracks.streamAngles.firstOrNull { it.index == chosen }?.name)
            },
            keptTracks = snapshot.keptTracks,
        )
    }

    /**
     * Takes the player back to a [memento]: applies every setting, opens its queue at its index,
     * goes to its position, then picks the picture track or the camera the viewer chose, and the audio and subtitle
     * tracks by language, where the new container has them. Ends paused, like every open. A track the
     * memento names and the container lacks leaves the container's own choice in place.
     *
     * Every setting is checked before anything changes, so a memento this player refuses leaves
     * the player as it was. The volume is clamped to this player's [AudioConfig.volumeCeiling]
     * instead, because a memento from a player that allowed a boost is still a place to go back
     * to. The settings reach the player before the queue opens, so a source that cannot seek still
     * gets the saved speed; a session that was playing is stopped first for that reason. On such a
     * source the saved position is skipped and [PlaybackWarning.StartPositionIgnored] says so.
     * When the saved output device is gone, the default one plays, with one
     * [PlaybackWarning.AudioDeviceChanged].
     *
     * A [stop], an [open], an [openQueue], a [next] or a [previous] that comes while a restore runs ends it,
     * and nothing more of the memento reaches the player.
     *
     * @throws IllegalStateException when such a later call ended the restore.
     * @throws IllegalArgumentException when the memento's queue is empty, its index is outside it,
     *         or one of its settings is outside the range its setter accepts.
     * @throws PlaybackException when the item at the memento's index cannot be opened.
     */
    @Throws(Exception::class)
    public suspend fun restore(memento: PlayerMemento) {
        require(memento.queue.isNotEmpty()) { "a memento with no queue has nowhere to go back to" }
        require(memento.queueIndex in memento.queue.indices) {
            "queue index ${memento.queueIndex} is outside a queue of ${memento.queue.size}"
        }
        // All checks first, so a refusal changes nothing (#213).
        checkSpeed(memento.speed)
        require(memento.volume.isFinite() && memento.volume >= 0f) {
            "volume must be finite and not negative, was ${memento.volume}"
        }
        checkBalance(memento.balance)
        // Clamped to the player's range below, but a clamp keeps a NaN, and the setter then threw
        // after the playing item had already been stopped (#213).
        require(memento.dialogueLevelDb.isFinite()) { "the dialogue level must be finite, was ${memento.dialogueLevelDb}" }
        require(memento.pitchSemitones.isFinite()) { "the pitch must be finite, was ${memento.pitchSemitones}" }
        checkDelay("subtitle delay", memento.subtitleDelay)
        checkDelay("audio delay", memento.audioDelay)
        memento.audioDelays?.values?.forEach { checkDelay("audio delay", it) }
        SubtitleTiming.checkStretch(memento.subtitleStretch)
        SubtitleTiming.checkStretch(memento.secondarySubtitleStretch)
        checkSubtitleScale(memento.subtitleScale)
        checkSubtitlePosition(memento.subtitlePosition)
        require(memento.queueOrder.isEmpty() || memento.queueOrder.sorted() == memento.queue.indices.toList()) {
            "queueOrder ${memento.queueOrder} is not an order of a queue of ${memento.queue.size}"
        }
        require(memento.furthestPositions.isEmpty() || memento.furthestPositions.size == memento.queue.size && memento.furthestPositions.all { it.isFinite() && it >= Duration.ZERO }) {
            "furthestPositions must hold a place for each of the ${memento.queue.size} items, was ${memento.furthestPositions}"
        }
        val loopA = memento.abLoopA
        val loopB = memento.abLoopB
        checkAbLoop(loopA, loopB)
        checkVariantLimits(memento.maxBitrate, memento.maxVideoHeight)

        // The queue opens only from a stopped player. Stopped, the player keeps each setting for
        // the open that follows.
        val turn = core.beginRestore()
        if (state.value.status != PlaybackStatus.Idle) {
            core.noteTransport()
            core.stop(turn)
        }
        val settings = listOf<suspend () -> Unit>(
            { setSpeed(memento.speed) },
            { setPreservePitch(memento.preservePitch) },
            {
                try {
                    setAudioOutputDevice(memento.audioOutputDevice)
                } catch (gone: PlaybackException) {
                    // Another device plays it: the headphones of last night are no reason not to go back (#1182).
                    core.warnDeviceNotRestored(gone.error)
                    setAudioOutputDevice(null)
                }
            },
            { setVolume(memento.volume.coerceAtMost(core.volumeCeiling)) },
            { setMuted(memento.muted) },
            { setSubtitleDelay(memento.subtitleDelay) },
            { setSubtitleStretch(memento.subtitleStretch) },
            { setSecondarySubtitleStretch(memento.secondarySubtitleStretch) },
            // The delay of the memento belongs to the output of that time, which may not be the one of now.
            { setAudioDelays(memento.audioDelays) },
            { if (memento.audioDelays == null) setAudioDelay(memento.audioDelay) },
            { setBalance(memento.balance) },
            { setStereoMode(memento.stereoMode) },
            { setNightMode(memento.nightMode) },
            { setDialogueLevel(memento.dialogueLevelDb.coerceIn(-DIALOGUE_LEVEL_MAX_DB, DIALOGUE_LEVEL_MAX_DB)) },
            { setPitch(memento.pitchSemitones.coerceIn(-PITCH_MAX_SEMITONES, PITCH_MAX_SEMITONES)) },
            { setSkipSilence(memento.skipSilence) },
            { setPauseAtItemEnd(memento.pauseAtItemEnd) },
            { setEqualizer(memento.equalizer) },
            { setSubtitleScale(memento.subtitleScale) },
            { setSubtitlePosition(memento.subtitlePosition) },
            { setForcedPicturesOnly(memento.forcedPicturesOnly) },
            { setSubtitleStyle(memento.subtitleStyle) },
            { setVideoScale(memento.videoScale) },
            { setVideoTransform(memento.videoTransform) },
            { setCutsBlackBars(memento.cutsBlackBars) },
            { setSphericalView(memento.sphericalView) },
            { setVideoAdjustments(memento.videoAdjustments) },
            { setRenderQuality(memento.renderQuality) },
            { setHdrPolicy(memento.hdrPolicy) },
            { setFlashGuard(memento.flashGuard) },
            { setStereo3dMode(memento.stereo3dMode) },
            { setVariantLimits(memento.maxBitrate, memento.maxVideoHeight) },
            { setVideoEnabled(memento.videoEnabled) },
            // Armed while stopped, as a speed is, so it holds for the open that follows.
            { setAbLoop(loopA, loopB) },
        )
        for (set in settings) {
            core.checkRestore(turn)
            set()
        }
        // Zero is a place too when the item would start elsewhere (#1160).
        val resumeAt = memento.position.takeIf { it > Duration.ZERO || memento.queue[memento.queueIndex].startPosition != null }
        core.openQueue(memento.queue, memento.queueIndex, startAt = resumeAt, restore = turn)
        core.checkRestore(turn)
        if (memento.furthestPositions.isNotEmpty()) {
            core.post(CoreCommand.SetFurthest(memento.furthestPositions.withIndex().associate { (at, place) -> at to place }, CompletableDeferred()))
        }
        setLoop(memento.loop)
        // The saved order continues, so the items already heard stay behind (#214).
        if (memento.shuffle && memento.queueOrder.isNotEmpty()) {
            core.checkRestore(turn)
            core.restoreQueueOrder(memento.queueOrder)
        } else {
            core.checkRestore(turn)
            setShuffle(memento.shuffle)
        }
        // The item opened there (#1133), except at a place no open starts at, such as its very end.
        core.checkRestore(turn)
        if (resumeAt != null && state.value.seekable && (position() - resumeAt).absoluteValue > 1.seconds) seek(resumeAt)
        core.checkRestore(turn)
        memento.stoppedAtMillis?.let { core.restoreStoppedAt(it) }

        // First, because another picture opens the file again.
        memento.videoTrack?.let { saved ->
            val pictures = state.value.tracks.video
            val wanted = saved.bestOf(pictures)?.takeIf { pictures.indexOf(it) == saved.place || saved.title != null && it.title == saved.title }
            if (wanted == null || wanted.id == state.value.tracks.selectedVideo || !state.value.seekable) return@let
            core.checkRestore(turn)
            selectTrack(TrackKind.Video, wanted.id)
        }
        memento.cameraAngle?.let { saved ->
            val angles = state.value.tracks.streamAngles
            val wanted = (saved.title?.let { name -> angles.firstOrNull { it.name == name } } ?: angles.firstOrNull { it.index == saved.place && it.name == saved.title }) ?: return@let
            if (wanted.index == state.value.tracks.selectedAngle) return@let
            core.checkRestore(turn)
            selectAngle(wanted.index)
        }
        memento.audioLanguage?.let { language ->
            val opened = state.value.tracks
            val wanted = trackToRestore(memento.audioTrack, language, opened.audio, opened.selectedAudio) ?: return@let
            core.checkRestore(turn)
            selectTrack(TrackKind.Audio, wanted)
        }
        // Read after the audio, because a subtitle the player chose follows the audio (#506).
        val tracks = state.value.tracks
        if (memento.subtitlesOff) {
            core.checkRestore(turn)
            if (tracks.selectedSubtitle != null) selectTrack(TrackKind.Subtitle, null)
        } else {
            memento.subtitleLanguage?.let { language ->
                val wanted = trackToRestore(memento.subtitleTrack, language, tracks.subtitles, tracks.selectedSubtitle) ?: return@let
                // One track cannot fill both slots, so the second gives way and is chosen again below (#1160).
                core.checkRestore(turn)
                if (tracks.selectedSecondarySubtitle == wanted) selectSecondarySubtitle(null)
                core.checkRestore(turn)
                selectTrack(TrackKind.Subtitle, wanted)
            }
        }
        memento.secondarySubtitleLanguage?.let { language ->
            // Read again: picking the primary track above may have reopened the container.
            val now = state.value.tracks
            val others = now.subtitles.filter { it.id != now.selectedSubtitle }
            // Its place counts the track the first slot now holds, when that is one of its language.
            val saved = memento.secondarySubtitleTrack?.let { track ->
                val before = now.subtitles.filter { it.language == language }.take(track.place).any { it.id == now.selectedSubtitle }
                if (before) TrackMemento(track.place - 1, track.title, track.channels) else track
            }
            val wanted = trackToRestore(saved, language, others, now.selectedSecondarySubtitle) ?: return@let
            core.checkRestore(turn)
            selectSecondarySubtitle(wanted)
        }
        // Last, because the choices above are of the restore and not of the viewer.
        core.checkRestore(turn)
        setKeptTracks(memento.keptTracks)
    }

    /**
     * The track of [language] among [tracks] that a restore selects, or null when it leaves
     * [selected] (#1160). With no [saved] description, as in a memento an older version wrote, a
     * track that already plays in that language stays: the memento names only a language, and the
     * player's own choice among its tracks is the better guess at which of them it was.
     */
    private fun trackToRestore(saved: TrackMemento?, language: String, tracks: List<TrackInfo>, selected: TrackId?): TrackId? {
        val candidates = tracks.filter { it.language == language }
        val wanted = when {
            saved != null -> saved.bestOf(candidates)
            candidates.any { it.id == selected } -> null
            else -> candidates.firstOrNull()
        }
        return wanted?.id?.takeIf { it != selected }
    }

    /**
     * Reads what [open] would publish about [media], and plays nothing.
     *
     * For a library screen that wants the length, the tracks and the chapters of a great many
     * files. It touches nothing this player already has open: the session it makes to read the
     * container is closed before this returns, so calling it while something is playing is safe.
     *
     * It reads the container, so it costs what reaching and parsing a header costs. That is far
     * less than an open, and it is not free. It reaches the media as [open] does, through the same
     * reader resolution, and the reading runs off the caller's thread. An item with a
     * [MediaItem.clip] reports the clip's length and chapters, as [open] does.
     *
     * @throws PlaybackException when the media cannot be reached or is not media.
     */
    @Throws(Exception::class)
    public suspend fun inspect(media: MediaItem): MediaInspection = core.inspect(media, cover = false)

    /**
     * [inspect] with the cover picture of the file in [MediaInspection.coverArt] when [cover] is true
     * (#1330): the bytes that [coverArt] holds while the item plays. Off elsewhere, because the
     * covers of a thousand files take memory.
     */
    @Throws(Exception::class)
    public suspend fun inspect(media: MediaItem, cover: Boolean): MediaInspection = core.inspect(media, cover)

    /**
     * [inspect] that also finds the length of a file that does not state it when [exactDuration] is true (#1826),
     * such as a recording of a web page or an AAC song without a container. It decodes nothing. It can read the
     * whole file, a file on a server too, so a library asks once and keeps the answer.
     */
    @Throws(Exception::class)
    public suspend fun inspect(media: MediaItem, cover: Boolean, exactDuration: Boolean): MediaInspection = core.inspect(media, cover, exactDuration)

    /**
     * [scanAudio] through this player's backend, with the reader rules of playback: the item's own
     * reader factory, then a configured resolver, then automatic network providers. The playback byte
     * cache is not shared. Null [track] picks what an open would, including preferred languages.
     *
     * A reader factory must allow a second, concurrent open for the scan to be independent of a
     * session that is playing the same item. Run this from a context that may block.
     *
     * A [range] scans one stretch of the track instead of all of it, which lets several scans of
     * the same item share the work. Each one opens its own session, so an item whose reader refuses
     * a second concurrent open cannot be scanned this way.
     */
    @Throws(Exception::class)
    public suspend fun scanAudio(
        media: MediaItem,
        track: TrackId? = null,
        range: AudioScanRange? = null,
        sink: AudioScanSink,
    ): AudioScanResult = core.scanAudio(media, track, range, sink = sink)

    /**
     * Reads all of [media] and says how loud it is, for [MediaItem.loudness] (#1679). It plays nothing, and what plays
     * goes on. Null when the item is silent.
     *
     * It decodes the whole sound, which takes seconds for a long album and downloads all of a file on a server. A caller
     * that no longer wants it cancels. Null [track] picks what an open would. It reads the item as [scanAudio] does.
     *
     * @throws IllegalArgumentException when the item has no audio track, or [track] is not one
     */
    @Throws(Exception::class)
    public suspend fun measureLoudness(media: MediaItem, track: TrackId? = null): MeasuredLoudness? =
        core.measureLoudness(media, track)

    /**
     * Selects a track, or deselects the kind entirely with a null [track], and says what happened.
     *
     * An audio or subtitle track switches in place, from the packets the player already keeps for
     * every track of those kinds, on any source. So do no video while a sound plays, a VIDEO track
     * that appeared after the open, and one turned off before, because the player keeps the packets
     * of those too. Any other VIDEO track reopens the container and seeks back to where playback was,
     * so that path needs a seekable source. An EXTERNAL subtitle track (a negative [TrackId] from
     * [MediaItem.externalSubtitles]) is a cue table and switches in place.
     *
     * A subtitle the open chose by itself follows the audio. After an audio change it is chosen
     * again by the same rules against the new audio, so a viewer who switches an anime from Japanese
     * to the English dub gets the English signs track made for the dub instead of every line they now
     * hear, and the full track again on switching back. A subtitle selected here, or a file added or
     * flagged to show, is the caller's and stays through every audio change.
     *
     * Selections of DIFFERENT kinds made close together apply together, and a video change takes the
     * audio or subtitle change waiting beside it into its one reopen. Two requests
     * for the SAME kind cannot both be honoured, and the earlier one returns
     * [TrackChange.Superseded]. Read the
     * result when it matters; ignore it when your application only ever selects from one place.
     *
     * @return [TrackChange.Applied] when this request is the live selection,
     *         [TrackChange.Superseded] when a later request for the same kind replaced it, and
     *         [TrackChange.Discarded] when a stop, a close or a new open ended it first.
     * @throws PlaybackException when the reopen itself failed: the media or the device broke.
     * @throws IllegalStateException when nothing is open.
     * @throws IllegalArgumentException when [track] is not a track of [kind] in the current media, or is
     *         the second subtitle track already; end that with [selectSecondarySubtitle] first.
     * @throws UnsupportedOperationException for a video track switch that reopens, on a source that
     *         cannot seek, for turning off the picture or the sound when it is the only one that
     *         plays, and for a container subtitle track when the backend decodes no subtitle format.
     */
    @Throws(Exception::class)
    public suspend fun selectTrack(kind: TrackKind, track: TrackId?): TrackChange =
        core.selectTrack(kind, track)

    /**
     * Shows a second subtitle track where [SubtitleConfig.secondaryPlacement] puts it, at the top of
     * the picture by default, or clears it with null. [SubtitleConfig.secondaryLanguages] can choose
     * one at each open instead.
     *
     * The secondary track's text leaves where its author put it for that place, so the two tracks
     * never sit on each other; the primary stays where its author put it. External tracks
     * (negative ids) are allowed on either slot. Selecting the track that already fills the other
     * slot throws [IllegalArgumentException]. [Tracks.selectedSecondarySubtitle] reports the
     * selection.
     */
    @Throws(Exception::class)
    public suspend fun selectSecondarySubtitle(track: TrackId?): TrackChange =
        core.selectSecondarySubtitle(track)

    /**
     * Shows the camera [index] of [Tracks.angles], and goes on at the same position with the same sound (#1592).
     *
     * In a stream the player takes the quality of that camera that is nearest to the one that plays, and goes on
     * changing the quality within that camera by itself. Where the cameras share their segment boundaries and their codec,
     * the picture changes in place and the sound plays on. Else the stream opens again at the position, as for a
     * variant change. In a file it selects the video track of that camera, as [selectTrack] does. Naming the camera
     * that shows does nothing.
     *
     * An HLS stream whose sound is inside the picture of its first camera can have no sound with another one.
     *
     * @throws IllegalStateException when nothing is open, or when a stop, a close, a new open or a later call ended the
     *         change first.
     * @throws IllegalArgumentException when the media has no camera [index].
     * @throws UnsupportedOperationException when the source cannot change to it while it plays, and cannot seek either.
     * @throws PlaybackException when the picture of that camera cannot be read. The camera before then goes on.
     */
    @Throws(Exception::class)
    public suspend fun selectAngle(index: Int) {
        core.selectAngle(index)
    }

    /**
     * Plays the variant at [index] of [Tracks.variants], or chooses one again by the item's
     * [DemuxPolicy] when [index] is null. The choice is kept on the item, so a later rebuild keeps
     * it too.
     *
     * A source that can move to the variant while it plays does so (#464): playback goes on, and
     * the picture changes to the new variant once the media already read has played. An HLS stream
     * whose variants share their segment boundaries is one, with MPEG-TS segments, or with fMP4
     * segments of H.264, HEVC, AV1 or VP9. Otherwise the media
     * opens again on that variant at the current position, through the same rebuild as a video
     * track change, and keeps playing or stays paused.
     *
     * A selected variant stays. With null, the player changes the variant by itself as the network
     * allows: down when the link cannot carry it, and up when [MediaIo.networkBitsPerSecond] shows
     * room to spare for a higher one. A change that opens the stream again holds the picture for a
     * moment.
     *
     * @throws IllegalStateException when nothing is open, or when a stop, a close, a new open or a
     *         later call ended the change first.
     * @throws IllegalArgumentException when the media has no variant at [index].
     * @throws UnsupportedOperationException when the source cannot move to the variant while it
     *         plays, and cannot seek back to the position after a new open either.
     * @throws PlaybackException when the reopen itself failed.
     */
    @Throws(Exception::class)
    public suspend fun selectVariant(index: Int?) {
        core.selectVariant(index)
    }

    /**
     * Plays the channel numbered [number] of [Tracks.programs], or chooses one again, the first
     * with a picture, when [number] is null (#505). The media opens again on that channel, through
     * the same rebuild as a video track change, and the picture, the sound and the subtitles are
     * all chosen again from its tracks by the usual rules, unless a track change waiting beside it
     * asks for one. The player keeps playing or stays paused. The choice is kept on the item as
     * [DemuxPolicy.program], so a later rebuild keeps it too.
     *
     * Media that can seek opens again at the current position. A live sender, such as an IPTV
     * multicast, opens again and joins the new channel where the sender is now, as a television
     * does when it changes channel.
     *
     * @throws IllegalStateException when nothing is open, or when a stop, a close, a new open or a
     *         later call ended the change first.
     * @throws IllegalArgumentException when the media has no programme [number].
     * @throws UnsupportedOperationException when the source can neither seek nor be joined live,
     *         as a pipe cannot, which can only be read once. Open the item again with
     *         [DemuxPolicy.program] instead.
     * @throws PlaybackException when the reopen itself failed.
     */
    @Throws(Exception::class)
    public suspend fun selectProgram(number: Int?) {
        core.selectProgram(number)
    }

    /**
     * Changes the player's configuration, a film that plays included (#1246). The block starts from the
     * settings in force, those that a setter such as [setRenderQuality] changed among them:
     *
     * ```
     * player.reconfigure { audio { upmix = UpmixMode.Surround } }
     * ```
     *
     * The position, the queue, the tracks, the markers, the volume and the renderer stay. A setting that
     * the open item was built with, such as [PlayerConfig.hardwareDecode], opens the item again at its
     * position, as a change of the video track does, and the call returns once it has. The table in
     * [docs/player-api.md](https://github.com/yuroyami/KitePlayer/blob/main/docs/player-api.md#changing-the-configuration)
     * says which setting changes at once, which opens the item again and which waits for the next open.
     *
     * The block runs on the player's own thread, so it must only set fields.
     *
     * @throws UnsupportedOperationException for [PlayerConfig.backends], which need a new player, and for
     *         a setting that would open the item again when its source can neither seek nor be joined live.
     *         Nothing has changed then.
     * @throws IllegalArgumentException when a value is out of its range. Nothing has changed then.
     * @throws PlaybackException when the item did not open again.
     */
    @Throws(Exception::class)
    public suspend fun reconfigure(change: PlayerConfigBuilder.() -> Unit) {
        core.reconfigure(change)
    }

    /**
     * Plays edition [index] of [PlayerSnapshot.editions], such as the extended cut of a film
     * (#501). The media opens again on that edition, and the choice is kept on the item as
     * [DemuxPolicy.edition], so a later rebuild keeps it too. The player keeps playing or stays
     * paused.
     *
     * The new edition starts at the moment of the main file that plays now, when it plays that
     * moment too, so a switch from a theatrical to an extended cut keeps the scene. Otherwise, as
     * while a part of another file plays, it starts from its beginning.
     *
     * @throws IllegalStateException when nothing is open, or when a stop, a close, a new open or a
     *         later call ended the change first.
     * @throws IllegalArgumentException when the media has no edition at [index].
     * @throws UnsupportedOperationException when the source cannot seek, as a pipe cannot, which can
     *         only be read once. Open the item again with [DemuxPolicy.edition] instead.
     * @throws PlaybackException when the reopen itself failed.
     */
    @Throws(Exception::class)
    public suspend fun selectEdition(index: Int) {
        core.selectEdition(index)
    }

    /**
     * Attaches a renderer, or replaces the one attached. Legal at any time, including while playing.
     *
     * Video decoding never depends on a renderer existing. With none attached the schedule still paces
     * and releases frames, counting them as `PlaybackStats.headlessFrames`, so detaching costs the picture
     * and nothing else.
     *
     * A renderer attached while media is open keeps the active video decoder, except in the four cases
     * that rule 6 of `VideoRenderer` lists, such as a renderer with a decoder of its own. The player
     * then builds the video path again at the current position and keeps the play state. On a source
     * that cannot seek it does not, and when the active decoder belonged to the renderer before,
     * playback goes on with no picture and a `PlaybackWarning.CommandRefused`.
     * Re-attaching the same renderer object never rebuilds. A replacement while not playing
     * repaints one frame so the new renderer is not blank.
     *
     * The call returns as soon as the request is queued. The engine parks its scheduler before it swaps
     * renderers, so no submission for the old one is outstanding once the swap has happened, but this call
     * does not wait for that moment. A caller that must know its renderer is idle closes the player, or
     * relies on the renderer's own close being safe against a submission in flight, which the one in
     * `kiteplayer-output` is.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun attachRenderer(renderer: VideoRenderer) {
        core.post(CoreCommand.AttachRenderer(renderer, CompletableDeferred()))
    }

    /**
     * [attachRenderer], returning once the engine has attached [renderer] or refused it.
     *
     * The engine refuses a renderer that cannot show the frames of the running video decoder, when
     * that decoder declares them (`VideoDecoder.output` and `VideoRenderer.accepts`). The renderer
     * attached before then stays, and `PlaybackWarning.CommandRefused` says so as well.
     *
     * @throws PlaybackException with [PlaybackError.RendererIncompatible] for that refusal.
     */
    @Throws(Exception::class)
    public suspend fun attachRendererAndAwait(renderer: VideoRenderer) {
        core.attachRenderer(renderer)
    }

    /** Detaches the current renderer. Playback continues without a picture. See [attachRenderer]. */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun detachRenderer() {
        core.post(CoreCommand.DetachRenderer(null, CompletableDeferred()))
    }

    /**
     * Detaches [expected] only while it is still the attached renderer; a stale call is a no-op.
     * This is the safe form for presentation code whose teardown can race a newer attach.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun detachRenderer(expected: VideoRenderer) {
        core.post(CoreCommand.DetachRenderer(expected, CompletableDeferred()))
    }

    /**
     * Hands every block of decoded audio to [tap] on its way to the speaker. Legal at any time,
     * including before anything is open and while playing, and the tap stays attached across opens
     * until [detachAudioTap]. Attaching the same tap twice changes nothing.
     *
     * The call returns as soon as the request is queued. [AudioTap] says when and where it is called.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun attachAudioTap(tap: AudioTap) {
        core.post(CoreCommand.AttachAudioTap(tap, CompletableDeferred()))
    }

    /** Stops handing audio to [tap]. A tap that is not attached is ignored. */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun detachAudioTap(tap: AudioTap) {
        core.post(CoreCommand.DetachAudioTap(tap, CompletableDeferred()))
    }

    /**
     * Puts [effect] into the sound, at [place]. Legal at any time, and it stays across opens until [detachAudioEffect].
     * Several effects at one place run in the order they were attached. Attaching one again changes nothing, and with
     * another [place] moves it there. An [AudioTap] hears the sound before every effect.
     *
     * The call returns as soon as the request is queued. The sound that is already buffered plays without the effect.
     * [AudioEffect] says when and where it is called.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun attachAudioEffect(effect: AudioEffect, place: AudioEffectPlace = AudioEffectPlace.BeforePlayer) {
        core.post(CoreCommand.AttachAudioEffect(AttachedEffect(effect, place), CompletableDeferred()))
    }

    /**
     * Takes [effect] out of the sound. The player may still call it when this returns, until it has given back what it
     * holds. An effect that is not attached is ignored.
     */
    @Throws(IllegalStateException::class, IllegalArgumentException::class)
    public fun detachAudioEffect(effect: AudioEffect) {
        core.post(CoreCommand.DetachAudioEffect(effect, CompletableDeferred()))
    }

    /**
     * Requests terminal close. Idempotent, and returns at once without proving teardown completed.
     *
     * The request immediately rejects later commands and starts the same close observed by
     * [closeAndAwait]. Every outstanding call is completed, the workers are stopped, the decoders and the
     * device are closed on their owning threads, and those threads are released, but none of that is a
     * postcondition of this non-suspending return. Use [closeAndAwait] when completion or failure matters.
     *
     * Always call it. A player that the application drops without a close plays on until the garbage collector takes
     * it, which can be never. It then closes itself and writes one line to [KiteLog]. So keep a reference to a player
     * for as long as it plays. A collector of [state] or [events] alone does not hold it. [KiteLog.tracePlayers] adds
     * the place that made the player to the line, and [openPlayers] counts them.
     */
    override fun close() {
        core.close()
    }

    /**
     * Closes the player and returns only after the session actor and teardown have completed.
     *
     * Concurrent calls and [close] share one terminal result. Caller cancellation remains a
     * `CancellationException` and stops only that caller's wait; it never cancels the independently owned
     * teardown. The worker-ownership join is deliberately non-cancellable and can outlive the close
     * deadline when native code wedges, in which case a caller may ultimately have to terminate the
     * process.
     *
     * @throws PlaybackException with [PlaybackError.RuntimeCompromised] for every compromised outcome
     *         the core can report instead of a completed close.
     */
    @Throws(Exception::class)
    public suspend fun closeAndAwait() {
        core.closeAndAwait()
    }

    /**
     * Suspends until this player is asked to close, through [close] or [closeAndAwait] from
     * anywhere, and returns at once when that already happened.
     *
     * It never closes the player, and it does not wait for the teardown; [closeAndAwait] does. A
     * helper that must go away with the player waits here, as the media session does.
     */
    public suspend fun awaitClose() {
        core.awaitCloseRequest()
    }

    /**
     * [PlayerConfig.startQuality] with the network speeds that the players of this app measured by now (#1694). Store its three figures, and
     * give them back in the next run, so its first stream starts in the right quality. Safe from any thread.
     */
    public fun measuredStartQuality(): StartQuality = core.measuredStartQuality()

    /**
     * Everything a bug report needs, in one string: the resolved configuration, the
     * backends by name, tracks and selections, the three published snapshots, the KD artifacts
     * attached to the session, and the bounded warning history. Safe from any thread at any
     * moment, including after a failure, which is when it is usually wanted.
     *
     * Every URI is cut to its file name and option values are left out, because a dump gets logged
     * and a signed URL or an Authorization header in it is a credential.
     */
    public fun diagnosticsDump(): String = core.diagnosticsDump(redactPaths = true)

    /**
     * The last warnings this player emitted, oldest first, capped.
     *
     * [events] replays nothing to a late collector, and a bug report is exactly a late
     * collector: this history is how a warning that happened before anyone listened still
     * reaches the person debugging. The cap keeps a long session's memory bounded; the newest
     * warnings always survive.
     */
    public fun warningHistory(): List<TimedWarning> = core.warningHistory()

    /**
     * The dump plus the versions of the player, of its media backend and of the system, with every
     * path trimmed to its basename: what a user pastes into a bug report without leaking their
     * filesystem.
     */
    public fun supportBundle(): String = buildString {
        appendLine("KitePlayer support bundle")
        appendLine("platform    ${io.github.yuroyami.kiteplayer.internal.playerPlatformName}")
        appendLine("version     $VERSION")
        appendLine("backend     ${core.backendVersion() ?: "version unknown"}")
        appendLine("system      ${io.github.yuroyami.kiteplayer.internal.playerSystemDescription()}")
        appendLine("kotlin      ${KotlinVersion.CURRENT}")
        append(core.diagnosticsDump(redactPaths = true))
    }



    private fun validPosition(to: Duration, name: String): Duration {
        require(to.isFinite() && to >= Duration.ZERO) {
            "$name needs a finite position at or after zero, was $to"
        }
        return to
    }

    public companion object {

        /** The version of this library, such as `0.4.0`, as it is published. */
        public const val VERSION: String = io.github.yuroyami.kiteplayer.internal.LIBRARY_VERSION

        /** The slowest [setSpeed] accepts. One value with [SPEED_MAX], stated once for UIs to read. */
        public const val SPEED_MIN: Double = 0.25

        /** The fastest [setSpeed] accepts. */
        public const val SPEED_MAX: Double = 4.0

        /** How long [setSleepTimer] fades for when the caller does not say. */
        public val DEFAULT_SLEEP_FADE: Duration = kotlin.time.Duration.parse("10s")

        /** The largest shift, either way, that [setAudioDelay] and [setSubtitleDelay] accept. */
        public val DELAY_MAX: Duration = kotlin.time.Duration.parse("1h")

        /** The most, in semitones either way, that [setPitch] accepts: an octave. */
        public const val PITCH_MAX_SEMITONES: Double = 12.0

        /** The most, in decibels either way, that [setDialogueLevel] accepts. */
        public const val DIALOGUE_LEVEL_MAX_DB: Float = 12f

        /** The most events [timedEvents] holds. A live stream that announces more keeps its newest. */
        public const val MAX_TIMED_EVENTS: Int = 1_000

        /**
         * How many players the process has open: made, and not asked to close yet (#1816). A test of an application checks
         * with it that a screen closes its player.
         *
         * A player that the application dropped counts until the garbage collector takes it. It then closes itself and
         * writes a line to [KiteLog], as [KitePlayer.close] says.
         */
        @JvmStatic
        public val openPlayers: Int get() = DroppedPlayers.open

        /**
         * Builds a player from [config], on the backends it names and nothing else.
         *
         * For the default stack, call `KitePlayer()` from the `kiteplayer` module instead: it fills
         * in FFmpeg and the platform's audio output. This is the door for a stack of your own.
         *
         * The backends in [PlayerConfig.backends] are resolved here, and nothing is discovered: Kotlin's
         * native targets have no classpath service lookup, so a missing backend is a typed configuration
         * error rather than a reflective search that would fail differently on every platform. On macOS the
         * explicit pair is `KiteFFmpegMediaBackend()` from `kiteplayer-ffmpeg` and `AppleOutputBackend` from
         * `kiteplayer-output`; the engine never names either, which is what keeps it free of any platform.
         *
         * The player owns no thread. From here until terminal close completes it runs nine serial lanes,
         * one for the session actor and one for each worker, over the shared `Dispatchers.Default` and
         * `Dispatchers.IO` pools, and each lane does one thing at a time, which is the confinement every
         * contract inside the engine is written against. The one thread that is pinned is the audio
         * device's own callback, which the platform output owns. [close] requests that work;
         * [closeAndAwait] proves its completion.
         *
         * @throws PlaybackException with [PlaybackError.ConfigurationInvalid] when no media backend or no
         *         output backend was supplied.
         */
        @Throws(PlaybackException::class)
        @JvmStatic
        @JvmOverloads
        public fun create(config: PlayerConfig = PlayerConfig()): KitePlayer {
            val backend = config.backends.backend ?: throw PlaybackException(
                PlaybackError.ConfigurationInvalid(
                    "no media backend was supplied in PlayerConfig.backends.backend. For the default stack call " +
                        "KitePlayer() from the kiteplayer module; for your own, pass KiteFFmpegMediaBackend() " +
                        "from kiteplayer-ffmpeg",
                ),
            )
            val output = config.backends.output ?: throw PlaybackException(
                PlaybackError.ConfigurationInvalid(
                    "no output backend was supplied in PlayerConfig.backends.output, so there is no clock " +
                        "and no audio device. For the default stack call KitePlayer() from the kiteplayer " +
                        "module; on macOS, pass AppleOutputBackend from kiteplayer-output",
                ),
            )
            return create(
                PlaybackCore(
                    config = config,
                    backend = backend,
                    output = output,
                    dispatchers = platformPlaybackDispatchers(),
                ),
            )
        }

        private fun create(core: PlaybackCore): KitePlayer = KitePlayer(core).also { it.dropWatch = DroppedPlayers.watch(it, core) }
    }
}

/** How far into a chapter "previous" still means the one before rather than a restart. */
private val CHAPTER_RESTART_WINDOW: Duration = 3.seconds

/** The most of the output the controls inset raises subtitles by, the largest inset a [io.github.yuroyami.kiteplayer.subtitle.SubtitleSafeArea] takes. */
private const val MAX_CONTROLS_INSET: Float = 0.45f
