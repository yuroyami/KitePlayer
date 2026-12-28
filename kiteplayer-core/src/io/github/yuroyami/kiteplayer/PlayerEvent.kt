package io.github.yuroyami.kiteplayer

import kotlin.time.Duration

/**
 * Something that happened, as opposed to something that is.
 *
 * The engine's session core emits these and [KitePlayer.events] carries them. The division of labour
 * between this and [PlayerSnapshot] is strict, and it is the fix for the single most common mistake
 * made against player APIs.
 *
 * - **State** goes in the snapshot. A snapshot conflates: a consumer that misses an intermediate
 *   value still ends up correct, because the latest value is the truth.
 * - **Occurrences** go here, and only when missing one is harmless or when the occurrence itself is
 *   the information. Nothing a consumer must count is delivered as an event. Counters live in
 *   [PlaybackStats] instead, because a consumer can diff two snapshots and cannot recover a lost
 *   event.
 *
 * libmpv publishes everything as events, coalesces them, and documents that one change event does
 * not mean one change. Clients then write incremental logic that is subtly wrong and only fails on
 * slow machines. This split makes that impossible to express.
 */
public sealed interface PlayerEvent {

    /**
     * Loading finished, and the player is paused at the start position. Carries the media that opened.
     *
     * The first frame is normally ready. On a slow source it may not be, and then
     * [PlaybackWarning.StartupIncomplete] says that playback begins with a wait for data (#1290).
     */
    public data class Opened(val media: MediaItem, val tracks: Tracks) : PlayerEvent

    /**
     * A seek finished and the target frame is ready. [generation] identifies which seek, so a
     * consumer that issued several can tell which one completed.
     */
    public data class SeekCompleted(val generation: Generation, val landedAt: Duration) : PlayerEvent {
        /** [landedAt] in milliseconds. For Java, which cannot read a [Duration] (#394). */
        public val landedAtMillis: Long get() = landedAt.inWholeMilliseconds
    }

    /**
     * The video's size or pixel aspect changed, at the start or mid-stream. [size] is the picture
     * as it is shown, after any crop its container states. See [PictureCrop].
     */
    public data class VideoSizeChanged(val size: VideoSize) : PlayerEvent

    /**
     * The audio output format changed: at the start, with another audio track, or because the sound moved
     * to an output with other speakers and the player opened a new one for it.
     */
    public data class AudioFormatChanged(val sampleRate: Int, val channels: Int) : PlayerEvent

    /**
     * The first frame of this media item left the schedule. [latency] is measured from the open.
     *
     * What "left the schedule" means is the strongest signal this build has: a renderer accepted the
     * frame, or, with nothing attached, the schedule presented and released it. It is not a report that
     * a pixel reached a display. A renderer that accepts a frame may still supersede it with a newer one
     * or fail to draw it, and it counts those outcomes itself. Per-submission terminal feedback, which
     * is what would make this event mean scanout, needs a per-submission renderer protocol that
     * does not exist yet.
     */
    public data class FirstFrameRendered(val latency: Duration) : PlayerEvent

    /**
     * A frame was presented. Emitted per frame only when [PlayerConfig.frameEvents] is on.
     *
     * [latency] is the presentation instant minus the schedule's target for that frame. When the
     * schedule no longer remembers the target, as for a report that comes eight or more frames
     * late, [latencyKnown] is false and [latency] is zero, which then means nothing rather than a
     * perfect frame (#804). [exact] carries the renderer's own claim: true means the platform
     * reported the pixels reaching glass, false means the renderer's clock right after its blit,
     * which is the closest that path can observe.
     */
    public data class FramePresented(
        val pts: Pts,
        val atNanos: Long,
        val latency: Duration,
        val exact: Boolean,
        val latencyKnown: Boolean = true,
    ) : PlayerEvent

    /**
     * The sound moved from a private output to a loud one, and playback went on: headphones were
     * unplugged or went out of range, and the system's speakers took over.
     *
     * Emitted where the audio output reports it, which today is a native Mac app. The player does
     * not pause by itself: the media session does, by its `pauseWhenBecomingNoisy` policy. iOS and
     * Android tell the media session directly and emit nothing here.
     *
     * The output's notice can arrive late. One that is not newer than the last play, pause, stop or
     * open a caller made is not emitted, so it cannot undo what the listener did after the change.
     *
     * @param transportMark the player's `transportMark` when the notice was passed on. A receiver
     *        that pauses compares it with the mark of now, and does nothing when a caller gave a
     *        transport command in between.
     */
    public data class AudioOutputBecameNoisy(val transportMark: Long) : PlayerEvent

    /** Playback reached the end. Emitted once, before the status becomes Ended. */
    public data object Ended : PlayerEvent

    /** Something degraded and playback continued. */
    public data class Warning(val warning: PlaybackWarning) : PlayerEvent

    /** Playback stopped. The same error is on the snapshot. */
    public data class Failed(val error: PlaybackError) : PlayerEvent

    /**
     * A chapter boundary was crossed.
     *
     * Emitted whenever the published position moves from one chapter's span into another's,
     * whether playback carried it there or a seek did. Null means the position sits before the
     * first chapter of a chaptered file. Media with no chapter table emits nothing.
     */
    public data class ChapterChanged(val chapter: Chapter?) : PlayerEvent

    /**
     * Playback crossed [marker] while advancing.
     *
     * Fires when the published position moves from before the marker to at or past it while
     * playing. A seek that lands past a marker does not fire it; a seek back behind one, or a
     * loop, re-arms it for the next pass. Each marker fires at most once per pass.
     */
    public data class MarkerReached(val marker: Marker) : PlayerEvent

    /**
     * Playback reached [event], a timed event the stream announces (#702): an HLS date range, a
     * DASH event, a SCTE-35 splice or the start of a DASH Period.
     *
     * Fires by the rules of [MarkerReached]: when the published position moves from before the
     * event's [TimedEvent.position] to at or past it while playing, so once per pass, and again
     * after a seek back behind it. A seek that lands past an event does not fire it.
     * [KitePlayer.timedEvents] lists every event the player knows of for the item.
     */
    public data class TimedEventReached(val event: TimedEvent) : PlayerEvent

    /**
     * An HLS interstitial asset started in place of the main content (#1010). [playback] is what
     * [KitePlayer.interstitial] holds from now on, at position zero. Each asset of an
     * interstitial's list fires its own.
     */
    public data class InterstitialStarted(val playback: InterstitialPlayback) : PlayerEvent

    /**
     * The interstitial asset of [playback] played as far as [percent] of its length: 25, 50, 75 and 100, each once
     * and in order (#1594). Only what played counts, so a stall and a pause fire none, and a skip leaves out the
     * rest. 100 fires just before [InterstitialEnded] with [InterstitialEnd.Finished], and so do those that an asset
     * of an unknown length still owes. An asset that ends before the length it states, or that its playout limit
     * cuts, fires only those that it reached. The player looks at each [PlayerConfig.progressInterval], so one can
     * come that much late.
     */
    public data class InterstitialProgressed(val playback: InterstitialPlayback, val percent: Int) : PlayerEvent

    /**
     * The interstitial asset of [playback] stopped playing, for [reason] (#1010). [playback] is the
     * last value [KitePlayer.interstitial] held for it. Fires once for each
     * [InterstitialStarted], except after `close`.
     */
    public data class InterstitialEnded(val playback: InterstitialPlayback, val reason: InterstitialEnd) : PlayerEvent

    /**
     * The media gained [tracks] after it opened, and they are in the snapshot's tracks from now on
     * (#509).
     *
     * A live transport stream, a UDP multicast or a tuner recording can announce a stream only once it
     * plays: the sound starts a few seconds after the picture, a subtitle stream starts with the next
     * programme, or a channel moves its sound to a new stream at a programme boundary. Media whose
     * streams are all known at the open never sends this.
     */
    public data class TracksAdded(val tracks: List<TrackInfo>) : PlayerEvent

    /**
     * The player changed which track of [kind] plays, on its own rather than because a caller asked;
     * [track] is the one that plays now, or null for none.
     *
     * It does this for a sound or subtitles that appeared after the open when none played or the one
     * that played fell silent (#509), and for the subtitles that go with a new sound while the open's
     * own subtitle choice stands (#506). A track a caller chose is never changed this way, except a
     * sound the media stopped carrying.
     */
    public data class TrackChosenByPlayer(val kind: TrackKind, val track: TrackId?) : PlayerEvent

    /**
     * One showing of an item is over, and [summary] says how it went (#1539).
     *
     * It follows [Ended] and [Failed], and comes too when the app stops the player or opens another item. An
     * item that the player opened ahead and threw away sends one with [SummaryEnd.NeverShown]. The one of a
     * close reaches only a collector that outlives the player.
     */
    public data class ItemFinished(val summary: PlaybackSummary) : PlayerEvent

    /**
     * The player measured [media], the next song of the queue, while the one before it played (#1679). It does so for
     * a file on the device with no gain of its own, while [KitePlayer.setLoudnessTarget] is on. Keep [loudness] and give
     * it back as [MediaItem.loudness] next time, and the file is not read for it again.
     */
    public data class LoudnessMeasured(val media: MediaItem, val loudness: MeasuredLoudness) : PlayerEvent
}

