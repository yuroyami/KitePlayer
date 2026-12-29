package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.selects.SelectClause1
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Where each of the engine's coroutines runs.
 *
 * One context per worker, and each of those contexts is expected to run one task at a time, with each
 * task seeing everything the one before it wrote: a single thread, or a serial lane such as
 * `limitedParallelism(1)` over a shared pool, which is what the threaded targets use. That is not a
 * style choice: a libavcodec decoding context must be touched by one thread at a time, the demuxer
 * cursor is single threaded for the same reason, and the audio ring is a single-producer
 * single-consumer structure whose producer is the feeder. Handing the engine a dispatcher that runs two
 * tasks of one worker at once is how a player gets corruption that only shows up on some machines.
 *
 * Common code does not choose the pools, because they and the number of threads differ by target.
 * So the set is passed in: a platform builds the real one, and a virtual-time
 * test passes [sharing] with the test dispatcher, which keeps every worker on one cooperative thread
 * and makes a whole session deterministic.
 */
internal interface PlaybackDispatchers : AutoCloseable {
    /** The session actor. Owns all playback state. */
    val session: CoroutineContext
    val demux: CoroutineContext

    /**
     * Where one open reads its source: a lane of its own for each, so that an application's reader that
     * blocks its thread for ever holds that lane and nothing else (#1887). The default answers with the
     * demux lane, which is right where every lane is one cooperative dispatcher.
     */
    fun opening(): CoroutineContext = demux
    val videoDecode: CoroutineContext
    val audioDecode: CoroutineContext
    val audioFeed: CoroutineContext
    val videoSchedule: CoroutineContext

    /** Subtitle rasterisation, off the actor. Serial like every lane. */
    val raster: CoroutineContext

    /**
     * Where a session's release runs at terminal close, so the actor can BOUND its wait for it.
     *
     * A lane of its own and not the session's, because the point is that a release which wedges
     * must not take the coroutine that is timing it with it. The default answers
     * with the session lane, which is right for the single-threaded runtimes and for tests, where
     * every lane is one cooperative dispatcher and there is no second thread to escape to.
     */
    val release: CoroutineContext get() = session

    /**
     * Where an external subtitle file is decoded and parsed, off the actor, whose lane a large file
     * otherwise held for up to a second (#594). The default answers with the session lane, which
     * is right for the single-threaded runtimes and for tests, as for [release].
     */
    val parse: CoroutineContext get() = session

    /**
     * Where the app's subtitle line filter is called, up to four calls at once (#1638). A filter may block,
     * so it holds up no file that is parsed. The default answers with the session lane, as for [release].
     */
    val lineFilter: CoroutineContext get() = session

    /**
     * Where the seek bar pictures are read, one at a time (#1365). A lane of its own: an image is
     * read from a file or the network, which may block, and neither the caller's thread, the actor
     * nor the demux worker may wait for it. The default answers with the session lane, as for
     * [release].
     */
    val pictures: CoroutineContext get() = session

    companion object {
        /**
         * Every worker on one context.
         *
         * Correct whenever that context is a single thread or a cooperative one, which is what a test
         * dispatcher is. It is the shape virtual-time tests use, and it is the only shape common code
         * can construct on every target.
         */
        fun sharing(context: CoroutineContext): PlaybackDispatchers = Shared(context)
    }

    private class Shared(private val context: CoroutineContext) : PlaybackDispatchers {
        override val session: CoroutineContext get() = context
        override val demux: CoroutineContext get() = context
        override val videoDecode: CoroutineContext get() = context
        override val audioDecode: CoroutineContext get() = context
        override val audioFeed: CoroutineContext get() = context
        override val videoSchedule: CoroutineContext get() = context
        override val raster: CoroutineContext get() = context
        override fun close() = Unit
    }
}

/**
 * One worker, and the handshake that makes seeking safe.
 *
 * Generations are defence in depth at every hop and they are not a substitute for this. A generation
 * tag says "this work is stale" at the moment something looks at it; it says nothing about whether a
 * worker is currently inside a decoder, a queue or a device callback. Clearing a queue that a worker is
 * reading, or flushing a decoder a worker is sending to, is a race whatever the tags say. So the actor
 * asks each worker to stop at a boundary of its own choosing, waits for the acknowledgement, and only
 * then touches what that worker owns.
 *
 * The acknowledgement is bounded on both sides. Every worker loop reaches a [checkpoint] within one
 * poll interval, because none of its waits is unbounded, and a worker that has already finished
 * acknowledges from its own exit path. So [quiesce] either gets its answer or reports that it did not,
 * and never hangs.
 */
internal class Worker(val name: String) {

    private val pauseRequested = atomic(false)
    private val keepValue = atomic(false)
    private val finished = atomic(false)
    private val parkedNow = atomic(false)
    private val releaseCount = atomic(0)
    private val epochValue = atomic(0L)

    /** Conflated, so an acknowledgement sent before the actor waits for it is kept rather than lost. */
    private val acked = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    private val released = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * Wakes an idle worker the moment the actor asks it to quiesce, so a nap is never waited out.
     * Conflated like the others: a worker re-reads its own flags on waking.
     */
    private val wake = Channel<Unit>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** The epoch this worker is running under. Changed by the actor only while the worker is parked. */
    val epoch: Generation get() = Generation(epochValue.value)

    /** True while the actor is asking for quiescence. A worker holding work gives it up rather than wait. */
    val quiesceRequested: Boolean get() = pauseRequested.value

    /**
     * True when this park lets the worker keep the work it gave up (#1009). The actor that asks for
     * it either releases into the same epoch with the same decoders, or closes what was kept, on the
     * worker's own dispatcher, before it changes anything. After a park without keep, the actor
     * closes what was kept in the same way, because a worker released and parked again at once never
     * ran to close it.
     */
    val keepRequested: Boolean get() = keepValue.value

    val isParked: Boolean get() = parkedNow.value

    val isFinished: Boolean get() = finished.value

    /**
     * How many times the actor has restarted this worker. Every release increments it, epoch or no epoch.
     *
     * A worker holds local state that summarises what it has already done: the demuxer remembers that it
     * reached the end of the container, a decoder remembers that it has sent its drain signal. All of that
     * is void after a restart, and comparing epochs is not enough to notice, because one seek can flush and
     * restart the pipeline several times under the SAME epoch: the overshoot ladder does exactly that when
     * the first attempt lands late. A worker that only watched the epoch kept its stale "I am done" and
     * never read another packet, which is a player that stops for good.
     */
    val releases: Int get() = releaseCount.value

    /**
     * Worker side. Parks here when the actor asked, and returns when it is released. [beforePark]
     * runs once before the actor hears that this worker parked, so whatever it lets go is gone before
     * the actor changes anything.
     */
    suspend fun checkpoint(beforePark: () -> Unit = {}) {
        if (!pauseRequested.value) return
        var prepared = false
        try {
            while (true) {
                // parkedNow drops BEFORE the flag's deciding re-read. The old
                // shape read the flag first and dropped the park in a finally, so a quiesce that
                // landed in that gap saw a parked worker whose decision to run was already made.
                // With this order, a quiesce that observes parkedNow true wrote pauseRequested
                // true beforehand, and this worker's next deciding read must see it.
                parkedNow.value = false
                if (!pauseRequested.value) return
                if (!prepared) {
                    prepared = true
                    beforePark()
                }
                parkedNow.value = true
                acked.trySend(Unit)
                // Bounded, so a release that raced the park is noticed even if its token was consumed.
                withTimeoutOrNull(PARK_POLL) { released.receive() }
            }
        } finally {
            parkedNow.value = false
        }
    }

    /** Worker side, from its exit path. A finished worker is quiescent by definition. */
    fun markFinished() {
        finished.value = true
        acked.trySend(Unit)
    }

    /**
     * Actor side. Asks the worker to stop and waits for it.
     *
     * @return false when the acknowledgement did not arrive inside [timeout], which means the worker is
     *         wedged in something the engine cannot interrupt. The caller reports that rather than
     *         carrying on as if the pipeline were quiescent.
     */
    suspend fun quiesce(timeout: Duration): Boolean {
        requestQuiesce()
        return awaitQuiesced(timeout)
    }

    /**
     * Actor side, the request half alone. Raising every worker's flag BEFORE waiting on any of
     * them is what makes a pipeline park in one nap instead of one nap per worker: an idle worker
     * only notices the flag at its next wake-up, and asking serially stacked those wake-ups end to
     * end. Measured on real media: about 65 ms of a 200 ms seek was exactly this stack.
     */
    fun requestQuiesce(keep: Boolean = false) {
        if (finished.value) return
        // A stale acknowledgement from the previous handshake must not satisfy this one.
        do {
            val drained = acked.tryReceive()
        } while (drained.isSuccess)
        // Before the request, so a worker that sees the request also sees whether it may keep.
        keepValue.value = keep
        pauseRequested.value = true
        wake.trySend(Unit)
        // The wake is the second half of the request. Setting the flag alone left an idle worker
        // asleep in its own poll until that poll expired, and a seek paid that nap before the
        // pipeline could park.
    }

    private val restingNow = atomic(false)

    /**
     * Actor side. While a worker rests, in a long pause with nothing to read or show, each of its
     * waits lasts at least [REST_POLL] (#1831). Ending the rest wakes the worker at once. The flag
     * goes down first, so the waits after that wake are the ordinary ones.
     */
    fun rest(on: Boolean) {
        if (restingNow.getAndSet(on) && !on) wake.trySend(Unit)
    }

    /** How long a wait of [duration] lasts now: longer while this worker rests. */
    fun paced(duration: Duration): Duration = if (restingNow.value) maxOf(duration, REST_POLL) else duration

    /**
     * Sleeps up to [duration], returning at once when the actor asks this worker to quiesce.
     *
     * Every idle wait in a worker loop goes through this rather than through a bare `delay`. The
     * difference is the whole cost of a seek on an idle pipeline: a worker that only notices the
     * request at its next wake-up made the actor wait out a full poll per worker.
     */
    suspend fun nap(duration: Duration) {
        if (pauseRequested.value) return
        // A select and not a timeout around a receive: that builds and throws an exception for each
        // nap that runs its whole length, which is most of them.
        select<Unit> {
            wake.onReceive { }
            onTimeout(paced(duration)) { }
        }
    }

    /**
     * [nap] with more ways to end: the quiesce request, the duration, or whichever of [signal] and
     * [other] comes first. For the loops whose idle wait is already woken by their own queue. A null
     * signal never comes. One select on the channels themselves, because these waits are most of what
     * an idle worker does, and a coroutine for each signal cost more than the work between them (#1837).
     */
    suspend fun napUntil(duration: Duration, signal: ReceiveChannel<Unit>?, other: ReceiveChannel<Unit>? = null) {
        if (pauseRequested.value) return
        select<Unit> {
            wake.onReceive { }
            signal?.onReceive { }
            other?.onReceive { }
            onTimeout(paced(duration)) { }
        }
    }

    /** The wake as a select clause, for loops that already select on their own work. */
    val onWake: SelectClause1<Unit> get() = wake.onReceive

    /** Actor side, the wait half. Call after [requestQuiesce]; same answer as [quiesce]. */
    suspend fun awaitQuiesced(timeout: Duration): Boolean {
        if (finished.value) return true
        if (parkedNow.value) return true
        return withTimeoutOrNull(timeout) { acked.receive() } != null || parkedNow.value || finished.value
    }

    /** Actor side. Puts the worker into [newEpoch], voids its local state, and lets it run again. */
    fun release(newEpoch: Generation) {
        // A wake token left over from the request this release answers must not cut short the
        // first nap of the new epoch.
        do {
            val stale = wake.tryReceive()
        } while (stale.isSuccess)
        epochValue.value = newEpoch.value
        releaseCount.incrementAndGet()
        pauseRequested.value = false
        keepValue.value = false
        released.trySend(Unit)
    }

    companion object {
        /** How often a resting worker, and the session loop with it, looks around. */
        val REST_POLL: Duration = 500.milliseconds

        /** How long a parked worker waits before re-reading the request flag. */
        private val PARK_POLL: Duration = 50.milliseconds
    }
}

/**
 * The renderer the scheduler always has, wrapping the one the application may or may not have attached.
 *
 * Attaching and detaching are legal at any time, including while playing, and the scheduler is handed
 * one object for the life of the session so nothing about its own state depends on that. With no
 * delegate the wrapper is the frame's only owner and closes it, which is exactly what the scheduler
 * does when it has no renderer at all, so a detached player keeps its pacing and its sound and loses
 * only the picture.
 *
 * [delegate] is written through [swap], by the session actor while the video scheduler is quiesced
 * and no overlay call is in flight. That is the fence detach promises: when the call returns, no
 * submission and no overlay for the old renderer is outstanding.
 */
internal class AttachableRenderer : VideoRenderer {

    private val submittedCount = atomic(0L)
    private val headlessCount = atomic(0L)

    var delegate: VideoRenderer? = null

    /** Called before each frame is handed to a [delegate], accepted or not, from the scheduler's lane. */
    var onHanded: (VideoFrame) -> Unit = {}

    /** Frames a real renderer accepted. Not frames drawn: a renderer counts that itself. */
    val submittedFrames: Long get() = submittedCount.value

    /** Frames presented with nothing attached to draw them. */
    val headlessFrames: Long get() = headlessCount.value

    override val lostFrames: Long? get() = delegate?.lostFrames

    private val lastSize = atomic<io.github.yuroyami.kiteplayer.VideoSize?>(null)

    /** The stored size of the last frame presented, attached or not, or null before the first (#464). */
    val presentedSize: io.github.yuroyami.kiteplayer.VideoSize? get() = lastSize.value

    /** Forgets [presentedSize], when another stream's frames come next. */
    fun forgetPresentedSize() {
        lastSize.value = null
    }

    override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> =
        delegate?.supportedHardwareSurfaces() ?: emptySet()

    override fun supports(format: PlayerPixelFormat): Boolean = delegate?.supports(format) ?: true

    override fun accepts(shape: io.github.yuroyami.kiteplayer.spi.FrameShape): Boolean = delegate?.accepts(shape) ?: true

    override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean {
        // Read first: presenting hands the frame over.
        lastSize.value = frame.size
        val target = delegate
        if (target == null) {
            frame.close()
            headlessCount.incrementAndGet()
            // True, because the schedule did its job: there is simply nothing attached to draw on.
            return true
        }
        onHanded(frame)
        // Counted only after the renderer says yes: submittedFrames documents "frames a real
        // renderer accepted", and counting before the answer contradicted that on every refusal.
        val accepted = target.present(frame, targetNanos)
        if (accepted) submittedCount.incrementAndGet()
        return accepted
    }

    override fun vsyncIntervalNanos(): Long? = delegate?.vsyncIntervalNanos()

    override fun vsyncAnchorNanos(): Long? = delegate?.vsyncAnchorNanos()

    override val presentLeadNanos: Long get() = delegate?.presentLeadNanos ?: 0L

    override val outputSize: io.github.yuroyami.kiteplayer.VideoSize?
        get() = delegate?.outputSize

    override suspend fun sampleShown(columns: Int, rows: Int): io.github.yuroyami.kiteplayer.spi.ShownSample? =
        delegate?.sampleShown(columns, rows)

    override fun setViewport(width: Int, height: Int, scale: Float) {
        delegate?.setViewport(width, height, scale)
    }

    override fun setScaleMode(mode: io.github.yuroyami.kiteplayer.VideoScale) {
        delegate?.setScaleMode(mode)
    }

    override fun setAdjustments(adjustments: io.github.yuroyami.kiteplayer.VideoAdjustments) {
        delegate?.setAdjustments(adjustments)
    }

    override val appliesAdjustments: Boolean get() = delegate?.appliesAdjustments ?: true
    override val appliesGamma: Boolean get() = delegate?.appliesGamma ?: true

    override val appliesRenderQuality: Boolean get() = delegate?.appliesRenderQuality ?: true

    override val blendsFrames: Boolean get() = delegate?.blendsFrames ?: false

    override fun setFlashGuard(mode: io.github.yuroyami.kiteplayer.FlashGuard) {
        delegate?.setFlashGuard(mode)
    }

    override val flashGuardChoosesDecoder: Boolean get() = delegate?.flashGuardChoosesDecoder ?: false

    override fun setTransform(transform: io.github.yuroyami.kiteplayer.VideoTransform) {
        delegate?.setTransform(transform)
    }

    override fun projects(kind: io.github.yuroyami.kiteplayer.ProjectionKind): Boolean = delegate?.projects(kind) ?: false

    override fun setProjection(
        projection: io.github.yuroyami.kiteplayer.VideoProjection?,
        view: io.github.yuroyami.kiteplayer.SphericalView,
    ) {
        delegate?.setProjection(projection, view)
    }

    override fun setRenderQuality(quality: io.github.yuroyami.kiteplayer.RenderQuality) {
        delegate?.setRenderQuality(quality)
    }

    override val drawsAnaglyph: Boolean get() = delegate?.drawsAnaglyph ?: false

    override fun setAnaglyph(layout: io.github.yuroyami.kiteplayer.Stereo3dLayout?) {
        delegate?.setAnaglyph(layout)
    }

    override fun setHdrPolicy(policy: io.github.yuroyami.kiteplayer.HdrPolicy) {
        delegate?.setHdrPolicy(policy)
    }

    override suspend fun setOverlay(overlay: SubtitleOverlay?) {
        overlayFence.withLock {
            shownOverlay = overlay
            val target = delegate ?: return
            target.setOverlay(overlay)
        }
        onOverlay?.invoke()
    }

    /*
     * The raster lane hands overlays over outside the scheduler's quiesce, so [swap] takes this
     * fence too (#1042): when a swap returns, no overlay call for the old renderer is in flight.
     */
    private val overlayFence = kotlinx.coroutines.sync.Mutex()
    private var shownOverlay: SubtitleOverlay? = null

    /**
     * Makes [renderer] the delegate once no overlay call is in flight, and hands it the overlay on
     * screen, so text shown before the swap stays on the new renderer. False, with nothing changed,
     * when an overlay call did not end within [deadline]. Called by the session actor only.
     */
    suspend fun swap(renderer: VideoRenderer?, deadline: kotlin.time.Duration): Boolean {
        // The timeout can still answer null after its block took the fence, so the block says whether
        // it did: a fence taken is used, and never left taken (#1247).
        var fenced = false
        try {
            val _ = kotlinx.coroutines.withTimeoutOrNull(deadline) {
                overlayFence.lock()
                fenced = true
            }
            if (!fenced) return false
            delegate = renderer
            val shown = shownOverlay
            if (renderer != null && shown != null) {
                try {
                    renderer.setOverlay(shown)
                } catch (cancellation: kotlinx.coroutines.CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    // The next overlay tries again. A renderer that refuses this one costs the text.
                }
            }
        } finally {
            if (fenced) overlayFence.unlock()
        }
        return true
    }

    /** Told after a renderer took an overlay, from whichever lane published it (#463). */
    var onOverlay: (() -> Unit)? = null

    override fun clearPicture() {
        delegate?.clearPicture()
    }

    override fun playbackEnded() {
        delegate?.playbackEnded()
    }

    override val events: Flow<RendererEvent> = emptyFlow()

    /** Closes nothing: the application owns what it attached, and the engine never took it over. */
    override fun close() = Unit
}

/**
 * Asks every worker of [workers] to park and waits for all of them against one shared [timeout],
 * answering the ones that did not park, in order (#712). Waiting for each in turn with a timeout
 * of its own made a release or a seek with three stuck lanes wait about three times the deadline
 * before it could cancel anything or say that it was refused. [keep] is passed to each
 * [Worker.requestQuiesce].
 */
internal suspend fun quiesceAll(workers: List<Worker>, timeout: Duration, keep: Boolean = false): List<Worker> {
    for (worker in workers) worker.requestQuiesce(keep)
    val waiting = workers.toMutableList()
    // One timeout around every wait, in the coroutine's own time, so a test's virtual clock sees
    // the same single deadline the engine does.
    kotlinx.coroutines.withTimeoutOrNull(timeout) {
        while (waiting.isNotEmpty()) {
            waiting.first().awaitQuiesced(Duration.INFINITE)
            waiting.removeAt(0)
        }
    }
    // A worker that parked or ended just as the deadline passed still counts as parked.
    return waiting.filterNot { worker -> worker.awaitQuiesced(Duration.ZERO) }
}
