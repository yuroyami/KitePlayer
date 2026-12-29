package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.PictureCut
import io.github.yuroyami.kiteplayer.internal.PictureSamples
import io.github.yuroyami.kiteplayer.internal.Percentiles
import io.github.yuroyami.kiteplayer.internal.FrameDurationEstimator
import io.github.yuroyami.kiteplayer.internal.FrameOffer
import io.github.yuroyami.kiteplayer.internal.FrameQueue
import io.github.yuroyami.kiteplayer.internal.MediaClock
import io.github.yuroyami.kiteplayer.internal.SyncAction
import io.github.yuroyami.kiteplayer.internal.SyncLaw
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

/**
 * The engine's video half: a frame queue, the presentation schedule, and the drop and repeat decision.
 *
 * The full player composes this with [AudioPlayback]. Together they are the synchronisation the whole
 * library exists to get right, and the division of labour between them is the one every serious player
 * settles on: audio runs undisturbed and drives the clock, and video is adjusted to match it. The ear
 * notices a discontinuity in sound immediately; the eye rarely notices a duplicated frame.
 *
 * ### What one [tick] does
 *
 * Reads the queue, works out how long the frame on screen should stay there, and either presents the
 * next frame, waits, or drops it. The rule it applies is [SyncLaw], which is a pure function with its
 * own table-driven tests, so the hard part is decided somewhere it can be checked rather than inside a
 * loop that has to be watched.
 *
 * ### Threading
 *
 * [submit] is called from the video decoder coroutine. [tick] is called from the scheduler coroutine.
 * The queue between them is single producer, single consumer. Nothing else is shared.
 *
 * ### Ownership
 *
 * A frame has exactly one owner at every instant: the queue until it is advanced, then the renderer
 * from the moment [VideoRenderer.present] is called, including when it fails. With no renderer
 * attached this class closes the frame itself. Nothing here holds a frame it has handed over, so
 * nothing here can close one twice or read one a pool has already taken back.
 */
public class VideoPlayback(
    private val renderer: VideoRenderer?,
    private val clock: MonotonicClock = MonotonicClock.System,
    /** The container's declared frame rate, used to snap measured durations. */
    containerFrameRate: Double? = null,
    /** True for containers whose timestamps may jump, MPEG-TS above all. */
    timestampsMayJump: Boolean = false,
    /**
     * How many decoded frames are held ahead of the screen. Four by default.
     *
     * The frame on screen takes no slot of its own. Once it is presented the renderer owns it and the
     * schedule keeps only its timestamps, so the total the engine holds is this capacity plus one
     * metadata record.
     */
    queueCapacity: Int = 4,
    private val dropPolicy: FrameDropPolicy = FrameDropPolicy.LateOnly,
) : AutoCloseable {

    private val queue = FrameQueue(queueCapacity)
    private val videoClock = MediaClock(clock)
    private val maxFrameDurationUs =
        if (timestampsMayJump) SyncLaw.MAX_FRAME_DURATION_DISCONTINUOUS_US else SyncLaw.MAX_FRAME_DURATION_NORMAL_US
    private val durations = FrameDurationEstimator(containerFrameRate, maxFrameDurationUs)

    private var generation: Generation = Generation.Initial

    /** The rate the caller asked for. Written from any thread; the scheduler picks it up. */
    private val wantedSpeed = atomic(1.0)

    /**
     * The rate the schedule paces at now. The scheduler's own: [tick] and [presentNext] adopt
     * the master's audible rate, or [wantedSpeed] when video is its own master, at the top of each
     * step, so a change never tears a step in half.
     */
    private var appliedSpeed: Double = 1.0

    /**
     * The playback rate as a multiplier of real time. Frame durations and sync corrections are
     * computed in media time and divided by the rate into wall time, and the video clock
     * extrapolates at the same rate, so a video-only file paces correctly with no audio to
     * follow.
     *
     * Applies from the schedule's next step, with no flush. When audio is the master the schedule
     * paces at the rate the audio clock reports instead, which is the rate the listener hears: the
     * audio already buffered still plays the old rate for a moment after a change.
     */
    public var speed: Double
        get() = wantedSpeed.value
        set(value) {
            require(value.isFinite() && value > 0.0) { "speed must be finite and positive, was $value" }
            wantedSpeed.value = value
        }

    /**
     * Adopts [rate] for this step. The video clock re-anchors so the change is not retroactive,
     * and the schedule keeps the media time already spent on the frame on screen: that time was
     * paced at the old rate, so it is rescaled to the new one. Left as it was, a jump to 2x made
     * the frames already due look late by half their time, and three were dropped at once.
     */
    private fun pace(rate: Double?) {
        val wanted = rate?.takeIf { it.isFinite() && it > 0.0 } ?: wantedSpeed.value
        if (wanted == appliedSpeed) return
        if (started) {
            val now = clock.nanos()
            val spent = now - frameTimerNanos
            if (spent > 0) frameTimerNanos = now - (spent * appliedSpeed / wanted).toLong()
        }
        appliedSpeed = wanted
        videoClock.speed = wanted
    }

    /**
     * The display's refresh interval, seeded at renderer attach and moved by
     * [io.github.yuroyami.kiteplayer.spi.RendererEvent.VsyncChanged]. With the renderer's
     * [VideoRenderer.vsyncAnchorNanos], it puts each target on the refresh edge nearest the
     * frame's ideal time (#738).
     */
    internal var vsyncIntervalNanos: Long? = null

    /**
     * Where the frame due at [idealNanos] is aimed: the refresh edge nearest that time, or the
     * time itself when the interval or the anchor is unknown. Only the target moves. The schedule
     * keeps the ideal times, so the rounding never adds up and a pulldown pattern stays steady.
     */
    private fun aim(idealNanos: Long): Long {
        val interval = vsyncIntervalNanos?.takeIf { it > 0 } ?: return idealNanos
        val anchor = renderer?.vsyncAnchorNanos() ?: return idealNanos
        val edges = (idealNanos - anchor + interval / 2).floorDiv(interval)
        return anchor + edges * interval
    }

    /**
     * The last few (pts, target) pairs handed to the renderer, so a presented report arriving
     * later can be dated against the schedule's own intent. Eight pairs is more in-flight frames
     * than any renderer here holds.
     */
    private val recentTargets = LongArray(16) { Long.MIN_VALUE }
    private var recentTargetsAt = 0

    /**
     * The schedule lane writes [recentTargets] and the session lane reads it, so a pts and its
     * target change together under this, or a late report read the next frame's target (#804).
     * Each hold is a few array reads.
     */
    private val recentTargetsLock = SynchronizedObject()

    internal fun rememberTarget(ptsUs: Long, targetNanos: Long): Unit = synchronized(recentTargetsLock) {
        recentTargets[recentTargetsAt] = ptsUs
        recentTargets[recentTargetsAt + 1] = targetNanos
        recentTargetsAt = (recentTargetsAt + 2) % recentTargets.size
    }

    internal fun targetFor(ptsUs: Long): Long? = synchronized(recentTargetsLock) {
        var index = 0
        while (index < recentTargets.size) {
            if (recentTargets[index] == ptsUs) return@synchronized recentTargets[index + 1]
            index += 2
        }
        null
    }

    /**
     * The wall time at which the frame currently on screen was nominally shown.
     *
     * One scalar is the whole presentation schedule. Advancing it by each frame's corrected duration
     * is what paces playback, and resetting it when it falls too far behind is what stops a stall from
     * becoming a burst of frames the viewer sees as a fast-forward glitch.
     */
    private var frameTimerNanos: Long = 0
    private var started = false

    /**
     * True from each place the schedule starts or re-anchors until [tick] has moved it onto the
     * master clock (#995).
     */
    private var phasePending = true

    /** The duration the last step gave the frame on screen, for the slot of a frame with none after it. */
    private var lastNominalUs = 0L

    /**
     * The wall time the first frame of this generation is due, or [NO_START] for as soon as it
     * comes. Set before the schedule starts, by a silent item's next pass, so that its first frame
     * takes the slot after the last frame of the pass before it (#524).
     */
    private val startAtNanos = atomic(NO_START)

    /**
     * Where the first frame of this generation is entered, or [NO_START] for its own time: the target
     * of an exact seek that lies inside a picture which stays on screen (#1126).
     */
    private val landsInsideUs = atomic(NO_START)

    private var submitted = 0L
    private var headless = 0L
    private var droppedLate = 0L
    private var refused = 0L
    private var repeated = 0L
    private var lastDriftUs = 0L

    /** How late each accepted frame reached the renderer; sorted only when the stats tick asks. */
    private val lateness = Percentiles(240)

    /**
     * One wake for the decode worker each time a frame leaves the schedule.
     *
     * A hardware frame reaches the display through its decoder, which performs the release the next
     * time the decode worker calls it. A worker that noticed only at the end of its own poll released
     * each frame up to that poll late (#139). Conflated: one waiting wake covers any number of frames.
     */
    private val departures = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Fires when a frame leaves the schedule: handed to the renderer, dropped or discarded. */
    internal val departure: ReceiveChannel<Unit> get() = departures

    /**
     * Frames a renderer accepted.
     *
     * Accepted is not drawn. A renderer may take a frame and then supersede it with a newer one, or
     * fail to draw it at all, and it counts those outcomes itself. This number is what the schedule
     * handed over, which is the only thing the schedule can know.
     */
    public val submittedFrames: Long get() = submitted

    /**
     * Frames the schedule presented with no renderer attached.
     *
     * A detached renderer must not stop playback: the sound keeps going and the schedule keeps its
     * pacing, so a minimised window changes nothing but the picture. These frames were never drawn
     * anywhere and are counted apart from the ones that were submitted.
     */
    public val headlessFrames: Long get() = headless

    /**
     * Frames the SCHEDULE dropped because their time had passed.
     *
     * A renderer refusal is [refusedFrames] and is deliberately not counted here. The two are
     * different diagnoses with different fixes: a late drop means the pipeline could not keep up,
     * a refusal means the output could not draw, and folding them together made a dead surface
     * look like a slow decoder.
     */
    public val droppedFrames: Long get() = droppedLate

    /**
     * Frames a renderer was handed and refused, for example because its surface is gone.
     *
     * The schedule did its job for each of these: the frame was decoded, paced and offered on
     * time, and the output said no. Playback continues, which is why this is a counter and not a
     * failure.
     */
    public val refusedFrames: Long get() = refused

    /**
     * Every frame that left the schedule, whatever became of it: submitted, headless or refused.
     *
     * What the engine's one-frame push waits for. Waiting on submissions alone means a refusing
     * renderer never satisfies the wait and burns the whole budget instead.
     */
    public val releasedFrames: Long get() = submitted + headless + refused

    /** How late accepted frames reached the renderer, 95th percentile over the last 240, in nanoseconds. */
    internal fun presentLatenessP95Nanos(): Long = lateness.p(0.95)

    /**
     * Frames the schedule held on screen for a second period, because video was ahead of the master
     * clock.
     *
     * A scheduler decision, counted once for each frame it applies to, at the moment the frame after
     * it is presented. A renderer that shows the same frame twice because it had nothing newer for a
     * display refresh is a different measurement and not this one.
     */
    public val repeatedFrames: Long get() = repeated

    /**
     * Video clock minus master clock at the last presented frame. Positive means video is ahead.
     *
     * This is the number that says whether synchronisation is working. Over a long file it should stay
     * inside the designed tolerances and show no trend.
     */
    public val drift: Duration get() = lastDriftUs.microseconds

    /** How much decoded video is held ahead of the frame on screen. */
    public val buffered: Duration get() = queue.bufferedUs.microseconds

    public val queuedFrames: Int get() = queue.size

    /**
     * The video clock: the timestamp of the last presented frame, plus the media time since it
     * was presented while the schedule runs. Null before the first frame.
     */
    public fun position(): Pts? = videoClock.nowOrNull()

    /**
     * The timestamp of the frame on screen, exactly. [position] runs on after a frame is presented,
     * so a frame step reads this instead. Null before the first frame and after a flush.
     */
    internal fun shownPts(): Pts? = queue.shown?.pts

    /** How long the picture on screen stays, as far as the schedule or the file knows, or 0. */
    internal val pictureUs: Long get() = maxOf(lastNominalUs, queue.shown?.duration?.micros ?: 0L)

    /** The timestamp of the frame that goes out next, or null while none waits. For the scheduler only. */
    internal fun nextPts(): Pts? = queue.peek()?.takeIf { it.generation == generation }?.pts

    /** Moves the clock of the picture on screen to [pts]. Only while the scheduler is parked. */
    internal fun moveClock(pts: Pts) = videoClock.setAt(pts, generation, clock.nanos())

    /** Makes the next frame start the schedule, as the first one of a generation does. For the scheduler only. */
    internal fun restartSchedule() {
        started = false
    }

    /**
     * Hands a decoded frame over, suspending while the queue is full.
     *
     * Suspending here is the backpressure that stops the decoder running ahead of the display. It also
     * bounds how many hardware surfaces are held at once, which matters: a hardware decoder's pool can
     * be as small as four buffers in total, and holding them all stalls decoding completely.
     */
    public suspend fun submit(frame: VideoFrame): Boolean = queue.send(frame)

    /**
     * Hands a decoded frame over without suspending.
     *
     * For a caller that must stay able to answer something else while the queue is full, which is what the
     * engine's decoder worker is: it has to be able to park for a seek, and it cannot do that from inside a
     * wait. Retrying this is safe in a way that wrapping [submit] in a timeout is not, because a handover
     * that has already happened cannot be reported as not having happened. A timeout around [submit] can
     * discard the result of a completed handover, and the caller then offers the queue a frame it already
     * holds, which is closed twice.
     *
     * @return false when the queue is full: the caller still owns the frame and should try again. True when
     *         the frame is no longer the caller's, whether the queue took it or the queue is closed and the
     *         frame was released.
     */
    public fun trySubmit(frame: VideoFrame): Boolean = when (queue.offer(frame)) {
        FrameOffer.Accepted -> true
        FrameOffer.Full -> false
        FrameOffer.Closed -> {
            frame.close()
            true
        }
    }

    /**
     * One step of the presentation schedule.
     *
     * @param masterClock what the master clock reads now, or null when it has no valid reading, which
     *        is normal between a seek and the first audio of the new position. With no master, video
     *        paces itself from its own timestamps.
     * @return how long to wait before calling again. Zero means there is work to do immediately.
     */
    public suspend fun tick(masterClock: Pts?): Duration = tick(masterClock, null)

    /**
     * [tick], pacing at [masterRate], the rate the master clock runs at, or at [speed] when null.
     * [masterSettled] is false while the master runs ahead of a device report or is held, so the
     * schedule does not align to it (#995).
     */
    internal suspend fun tick(masterClock: Pts?, masterRate: Double?, masterSettled: Boolean = masterClock != null): Duration {
        pace(masterRate)
        val next = queue.peek() ?: return IDLE_WAIT

        // A frame from a superseded generation belongs to a position the viewer has left. Discarding
        // it here, at the last hop before the screen, is what makes seeking correct no matter what
        // slipped through the queues.
        if (next.generation != generation) {
            queue.discardStale(generation)
            departures.trySend(Unit)
            return Duration.ZERO
        }

        if (showsOnArrival) {
            // The newest picture is what the camera sees now, and an older one that waits is only delay.
            if (queue.peekNext()?.generation == generation) {
                queue.dropNext()
                droppedLate++
                departures.trySend(Unit)
                return Duration.ZERO
            }
            startAtNanos.value = NO_START
            started = true
            frameTimerNanos = clock.nanos()
            return present(frameTimerNanos, masterClock)
        }

        val now = clock.nanos()
        if (!started) {
            // The first frame of a generation establishes the schedule rather than being timed
            // against a frame from before the seek, unless it follows the last frame of another
            // schedule, whose slot it then waits out. A wake a little late keeps the slot, so the
            // join keeps the cadence; one later than that starts from now, as a first frame does,
            // rather than making the frames behind it look late.
            val due = startAtNanos.value
            if (due != NO_START && now < due) return (due - now).nanosAsDuration()
            startAtNanos.value = NO_START
            frameTimerNanos = if (due != NO_START && now - due <= START_SLACK_NANOS) due else now
            started = true
            phasePending = true
            return present(frameTimerNanos, masterClock)
        }

        // Measured from the last frame given a slot, shown or dropped, because the timer already
        // covers a dropped frame's slot (#198).
        val previous = queue.scheduled
        val measuredUs = if (previous != null && previous.generation == next.generation) {
            next.pts.micros - previous.pts.micros
        } else {
            null
        }
        val nominalUs = durations.estimate(measuredUs, previous?.duration?.micros ?: next.duration?.micros)
        lastNominalUs = nominalUs

        val videoNow = videoClock.nowOrNull()
        // A start leaves the schedule off the master by however far the two started apart, and
        // SyncLaw corrects no offset under its threshold, so up to 40 ms stayed for the whole
        // playback (#995). The first settled reading inside the threshold moves the schedule onto
        // the master, once per start. SyncLaw still corrects a larger offset first.
        if (phasePending && masterSettled && videoNow != null && masterClock != null) {
            val offsetUs = videoNow.micros - masterClock.micros
            if (abs(offsetUs) < SyncLaw.syncThresholdUs(nominalUs)) {
                phasePending = false
                // Behind is negative, so the next frame comes that much sooner, as in SyncLaw. In
                // whole milliseconds, because a wait ends on a whole millisecond and a finer shift
                // made every wake after it late by the fraction.
                if (abs(offsetUs) >= PHASE_TOLERANCE_US) {
                    frameTimerNanos += (offsetUs / appliedSpeed / 1_000.0).roundToLong() * 1_000_000L
                }
            }
        }
        val delayUs = SyncLaw.targetDelayUs(nominalUs, videoNow, masterClock, maxFrameDurationUs)

        // The one media-to-wall conversion in the schedule. SyncLaw thinks entirely in media
        // time; at 2x a 40ms frame occupies the screen for 20ms of wall time, so the wall wait
        // is the media delay divided by the rate.
        val delayNanos = (delayUs * 1_000L / appliedSpeed).toLong()
        val idealNanos = frameTimerNanos + delayNanos
        val aimedNanos = aim(idealNanos)
        // A renderer that waits for the target itself gets the frame its lead before it (#738).
        val handOverNanos = aimedNanos - (renderer?.presentLeadNanos ?: 0L).coerceAtLeast(0L)
        if (now < handOverNanos) return (handOverNanos - now).nanosAsDuration()

        frameTimerNanos += delayNanos
        // A schedule that has fallen far behind wall time is meaningless. Re-anchoring it is the
        // difference between recovering from a stall and presenting a burst of frames to catch up.
        if (delayUs > 0 && now - frameTimerNanos > SyncLaw.FRAME_TIMER_RESYNC_US * 1_000) {
            frameTimerNanos = now
            phasePending = true
        }
        val targetNanos = if (frameTimerNanos == idealNanos) aimedNanos else aim(frameTimerNanos)
        // The frame whose slot this is sets the video clock whether it is shown or dropped, as
        // ffplay's update_video_pts does before its drop decision. Otherwise the frame after a drop
        // is synced against the frame still on screen, one period behind the schedule (#198).
        // Dated at its slot, so a frame handed over early does not move the clock early.
        videoClock.setAt(next.pts, generation, maxOf(now, frameTimerNanos))

        // Late drop: only when a frame after this one has also come due, so dropping cannot leave the
        // screen empty.
        if (dropPolicy != FrameDropPolicy.Never) {
            val following = queue.peekNext()
            if (following != null) {
                // How long the candidate would itself stay on screen, measured from the frame after
                // it. The frame already shown has the same duration at a constant frame rate and a
                // different one as soon as timestamps vary, which is exactly when drops happen, so
                // using it decided the drop from the wrong frame's length.
                val candidateUs = (following.pts.micros - next.pts.micros)
                    .takeIf { following.generation == generation && it > 0 && it <= maxFrameDurationUs }
                    ?: nominalUs
                if (now > frameTimerNanos + (candidateUs * 1_000L / appliedSpeed).toLong()) {
                    // Before the drop, which closes the frame.
                    if (KiteTrace.enabled) KiteTrace.instant("video", "drop", now, mapOf("pts" to next.pts.micros.toString()))
                    queue.dropNext()
                    droppedLate++
                    departures.trySend(Unit)
                    return Duration.ZERO
                }
            }
        }

        // The repeat is counted here, once, because this is the instant the frame it applies to
        // leaves the screen after its second period. Classifying before the wait counted the same
        // repeat again on every scheduler wake-up.
        if (SyncLaw.classify(nominalUs, delayUs) == SyncAction.Repeated) repeated++

        return present(targetNanos, masterClock, slotNanos = frameTimerNanos)
    }

    /**
     * Hands the next frame over now: exactly one frame, never timed and never dropped.
     *
     * This is what an open, a seek and a frame step end with. [tick] drops a frame it finds late, and
     * a step that wakes late finds the next frame late, so a step through [tick] skipped a frame on a
     * busy machine (#156). The schedule restarts from this frame.
     */
    internal suspend fun presentNext(masterClock: Pts?): Duration {
        val next = queue.peek() ?: return IDLE_WAIT
        if (next.generation != generation) {
            queue.discardStale(generation)
            departures.trySend(Unit)
            return Duration.ZERO
        }
        startAtNanos.value = NO_START
        frameTimerNanos = clock.nanos()
        started = true
        phasePending = true
        // Nothing plays while this frame is shown, so the clock holds it: running, it counted the
        // time the renderer took to draw the frame, and a paused player then read 400 ms ahead of
        // its picture after a slow draw (#588). The schedule's resume starts the clock from here.
        videoClock.pause()
        return present(frameTimerNanos, masterClock)
    }

    /**
     * Makes the first frame of this generation wait for [nanos], the end of the slot of the last
     * frame another schedule showed, so that a silent item's next pass follows that frame by one
     * frame period, as its own frames follow each other (#524). Called before the schedule starts.
     */
    internal fun startAt(nanos: Long) {
        startAtNanos.value = nanos
    }

    /**
     * Makes the first frame of this generation, which starts before [ptsUs], begin there: the clock
     * reads [ptsUs] and the frame keeps only the rest of its slot (#1126). Called before the frame is
     * handed over.
     */
    internal fun landInside(ptsUs: Long) {
        landsInsideUs.value = ptsUs
    }

    /**
     * The frame on screen and the wall time its slot ends, which is when the frame after it is due,
     * or null before the first frame of this generation and while the frame on screen is not the
     * last one given a slot. A frame with nothing after it to measure against gets the duration it
     * carries, after a rate the timestamps have settled on, or the one the last step used. Read by
     * the scheduler, which publishes it for the actor (#524).
     */
    internal fun shownSlot(): ShownSlot? {
        if (!started) return null
        val shown = queue.shown ?: return null
        val scheduled = queue.scheduled ?: return null
        if (shown != scheduled || shown.generation != generation) return null
        val carried = shown.duration?.micros
        val durationUs = if (carried == null && lastNominalUs > 0) lastNominalUs else durations.estimate(null, carried)
        return ShownSlot(shown.pts.micros, frameTimerNanos + (durationUs * 1_000L / appliedSpeed).toLong())
    }

    /** One-shot: the next presented frame is plane-copied for captureFrame. */
    internal val captureRequest: kotlinx.atomicfu.AtomicRef<kotlinx.coroutines.CompletableDeferred<CapturedFrame>?> =
        kotlinx.atomicfu.atomic(null)

    /**
     * True for a cover and a picture file, whose picture is kept once shown, for a capture later (#1192, #1797).
     * Any other picture is kept only when it stays long (#1836).
     */
    internal var keepsShownStill: Boolean = false

    /**
     * True for a camera whose pictures are dated by their arrival: each one is shown at once, with no
     * schedule, and an older one that still waits is dropped (#1803).
     */
    internal var showsOnArrival: Boolean = false

    /** Whether no picture read so far waits for its decoder. */
    internal var noPictureWaits: (() -> Boolean)? = null

    /** The kept picture that was shown last, or null. */
    internal val shownStill: CapturedFrame? get() = still.value
    private val still: kotlinx.atomicfu.AtomicRef<CapturedFrame?> = kotlinx.atomicfu.atomic(null)

    /**
     * What else a capture keeps of the moment its frame is copied, sampled at that same instant
     * (#73): the engine reads the subtitles and the viewer's turn there, so a caller that resumes
     * late cannot pair this picture with a later moment's text or rotation.
     */
    internal var sampleCaptureMoment: (() -> Any?)? = null

    /** Takes the small copies an app follows the colours of the picture with (#1668), or null for none. */
    internal var samples: PictureSamples? = null

    /** Cuts black bars or the edges an app names from each picture (#1649), or null for none. */
    internal var cut: PictureCut? = null

    /** The item this picture belongs to, for [cut]. */
    internal var film: Any? = null

    /** False for a 360 degree or a stereo 3D picture, which [cut] leaves whole. */
    internal var isFlat: Boolean = true

    /**
     * Hands the next frame over, aimed at [targetNanos].
     *
     * [targetNanos] is the schedule's own instant for the frame, never the moment the scheduler woke
     * up to hand it over. The two differ by however late the wake-up was, and a renderer that can aim
     * at a time (a display link, a present-time extension) needs the intended one: given the current
     * instant it draws every frame as late as the scheduler happened to be.
     *
     * [slotNanos] is the frame's ideal time, which the video clock is dated at. It differs from
     * [targetNanos] by the snap to a refresh edge, and both may lie ahead of a hand-over that
     * comes the renderer's lead early.
     */
    private suspend fun present(targetNanos: Long, masterClock: Pts?, slotNanos: Long = targetNanos): Duration {
        handingOver.value = true
        return try {
            handOverNext(targetNanos, masterClock, slotNanos)
        } finally {
            handingOver.value = false
        }
    }

    /**
     * True from before a frame leaves the queue until a counter tells what became of it. An empty queue
     * says nothing about the last picture while this is true (#1798).
     */
    internal val isHandingOver: Boolean get() = handingOver.value
    private val handingOver = kotlinx.atomicfu.atomic(false)

    private suspend fun handOverNext(targetNanos: Long, masterClock: Pts?, slotNanos: Long): Duration {
        val frame = queue.advance() ?: return IDLE_WAIT
        val now = clock.nanos()
        val at = Pts(maxOf(frame.pts.micros, landsInsideUs.getAndSet(NO_START)))
        if (at != frame.pts) frameTimerNanos -= ((at.micros - frame.pts.micros) * 1_000L / appliedSpeed).toLong()
        videoClock.setAt(at, generation, maxOf(now, slotNanos))
        // First of all, so that a capture and the colours leave the cut edges out too.
        val barsLeftToRenderer = cut?.prepare(frame, film, isFlat)
        // The capture copies BEFORE ownership moves: from the renderer's first instruction the
        // frame may be recycled into a decoder pool, and a headless present closes it outright.
        // A picture no processor can read is not kept, and a capture of it then says so in time.
        still.value = if (keepsShownStill || staysLong(frame)) runCatching { CapturedFrame.of(frame) }.getOrNull() else null
        val leftToRenderer = samples?.offer(frame, stays = still.value != null, always = videoClock.paused)
        captureRequest.getAndSet(null)?.let { request ->
            runCatching { CapturedFrame.of(frame).also { it.moment = sampleCaptureMoment?.invoke() } }
                .onSuccess(request::complete)
                .onFailure(request::completeExceptionally)
        }
        // Against what the master will read when the frame is due, not at an early hand-over.
        val aheadUs = ((slotNanos - now).coerceAtLeast(0L) / 1_000L * appliedSpeed).toLong()
        masterClock?.let { lastDriftUs = at.micros - (it.micros + aheadUs) }

        val renderer = this.renderer
        if (renderer == null) {
            // No renderer attached: audio keeps playing and the schedule keeps pacing, so a minimised
            // window must not stop the sound. This function is the frame's only owner here, so it
            // closes it.
            frame.close()
            headless++
            departures.trySend(Unit)
            return Duration.ZERO
        }
        // The renderer owns the frame from here, including on failure, so it must not be touched
        // afterwards.
        rememberTarget(frame.pts.micros, targetNanos)
        // The timestamp is read before present, because the renderer owns the frame after it.
        val traced = if (KiteTrace.perFrame) frame.pts.micros.toString() else null
        val presentBegin = if (traced != null) clock.nanos() else 0L
        if (renderer.present(frame, targetNanos)) {
            submitted++
            // Read after present returns: a renderer that blocks while it draws is late by that much.
            lateness.add(clock.nanos() - targetNanos)
            if (leftToRenderer != null) samples?.shown(leftToRenderer, renderer)
            if (barsLeftToRenderer != null) cut?.shown(barsLeftToRenderer, renderer)
        } else {
            refused++
        }
        if (traced != null) KiteTrace.span("video", "present", presentBegin, clock.nanos(), mapOf("pts" to traced))
        // After present, never before: by now a hardware renderer has queued its release.
        departures.trySend(Unit)
        return Duration.ZERO
    }

    /**
     * Whether [frame] stays on the screen so long that a capture does not wait for the picture after it, as
     * a slide of a lecture does (#1836). A fast film keeps none, because each kept picture is a copy. A picture
     * with none behind it is kept: the next one can be far away, and the length of a slide in the file can be
     * wrong. A stream that arrives as it is shown never has one behind it, so there the length decides.
     */
    private fun staysLong(frame: VideoFrame): Boolean {
        val next = queue.peek()?.takeIf { it.generation == frame.generation }
        if (next == null && noPictureWaits?.invoke() == true) return true
        val mediaUs = next?.let { it.pts.micros - frame.pts.micros } ?: frame.duration?.micros ?: lastNominalUs
        return mediaUs / appliedSpeed > KEPT_PICTURE_US
    }

    /**
     * Freezes the schedule's own sense of time, because playback stopped advancing.
     *
     * The video clock is frozen at its current reading, so the frame on screen keeps reporting the
     * position it belongs to instead of one that moves on while nothing is being shown. The frame timer
     * is left alone here and shifted by [resumeSchedule], which is the only place that can know how long
     * the wait lasted.
     */
    internal fun pauseSchedule() {
        videoClock.pause()
    }

    /**
     * Resumes the schedule after a [pauseSchedule], charging the caller nothing for the interval.
     *
     * The frame timer moves forward by exactly the paused interval and the clock is re-anchored at the
     * reading it was frozen at. Without the shift, the wait counts as time already spent on the frame on
     * screen, so every frame behind it is late the instant playback resumes: the schedule drops one and
     * then holds the next for a second period to get back into phase, which is a visible stutter at the
     * start of every file and after every pause. Measured on a ten second clip: one frame dropped, one
     * repeated and a residual offset of one frame period without this, and none of the three with it.
     */
    internal fun resumeSchedule() {
        if (!videoClock.paused) return
        val frozenAtNanos = videoClock.lastUpdatedNanos
        videoClock.resume()
        if (started) frameTimerNanos += clock.nanos() - frozenAtNanos
        // The sound starts again on its own clock, so the two are in phase only by chance (#995).
        phasePending = true
    }

    /** Marks the end of a generation. Everything queued is dropped and the schedule restarts. */
    public fun flush(newGeneration: Generation) {
        queue.flush()
        videoClock.invalidate()
        durations.reset()
        generation = newGeneration
        started = false
        lastNominalUs = 0L
        startAtNanos.value = NO_START
        landsInsideUs.value = NO_START
        // The clock is invalid anyway, so the wanted rate can apply without re-anchoring anything.
        appliedSpeed = wantedSpeed.value
        videoClock.speed = appliedSpeed
    }

    override fun close() {
        queue.close()
    }

    // Rounded up: a wait cut down to zero made a frame due in under a microsecond look due now
    // while it was not, and the schedule asked again at once without ever sleeping (#91).
    private fun Long.nanosAsDuration(): Duration = ((this + 999) / 1_000).microseconds

    private companion object {
        /** How long to wait when there is nothing queued. Short enough to stay responsive. */
        val IDLE_WAIT: Duration = 2_000.microseconds

        const val NO_START: Long = Long.MIN_VALUE

        /** An offset from the master under this is rounding and wake jitter, so [tick] leaves it (#995). */
        const val PHASE_TOLERANCE_US: Long = 2_000

        /**
         * How late a wake may be and still keep the slot a join gave the first frame. Under a frame
         * period at 120 frames a second, so keeping it never makes the frame behind it late.
         */
        const val START_SLACK_NANOS: Long = 5_000_000

        /** How long a picture stays on the screen before a copy of it is kept for a capture (#1836). */
        const val KEPT_PICTURE_US: Long = 500_000
    }
}

/** The frame on screen, by its timestamp, and the wall time its slot ends (#524). */
internal class ShownSlot(val ptsUs: Long, val untilNanos: Long)
