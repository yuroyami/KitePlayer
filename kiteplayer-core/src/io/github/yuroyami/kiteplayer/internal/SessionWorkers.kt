@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.AudioPlayback
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.KiteTrace
import io.github.yuroyami.kiteplayer.MediaProgram
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.PlayerEvent
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.SyncMode
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.VideoPlayback
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.AUDIO_DECODE_WORKER
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.AUDIO_DEVICE
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.AUDIO_FEED_WORKER
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.AUDIO_PRUNE_ASSUMED_PACKET_DURATION_US
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.AUDIO_SWITCH_MIN_HISTORY_US
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.CUE_PRUNE_BEHIND_MICROS
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.DEMUX_WORKER
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.HANDOFF_MARGIN
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.HANDOFF_POLL
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.HANDOVER_RETRY
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.INTERLEAVE_REACH_US
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.SLIDE_GAP_US
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.SLIDE_REACH_US
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.KEPT_PICTURE_GAP_US
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.LANDING_GRACE
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.LATE_BEFORE_DECODE_US
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.LIVE_KEEPALIVE
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.NO_POSITION
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.READ_BACK_MARGIN_US
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.SCHEDULER_IDLE
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.SCHEDULER_ONE_FRAME
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.SCHEDULER_RUNNING
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.SOUND_DECODER
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.SPEED_WORTH_TELLING
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.SWITCH_CACHE_PRUNE_STEP_US
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.VIDEO_DECODE_WORKER
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.VIDEO_SCHEDULE_WORKER
import io.github.yuroyami.kiteplayer.internal.PlaybackCore.Companion.WORKER_POLL
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import io.github.yuroyami.kiteplayer.spi.AudioDecoder
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.PlayerPacket
import io.github.yuroyami.kiteplayer.spi.PlayerStreamInfo
import io.github.yuroyami.kiteplayer.spi.ReadState
import io.github.yuroyami.kiteplayer.spi.RecordingCapable
import io.github.yuroyami.kiteplayer.spi.VideoDecoder
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlin.coroutines.CoroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

/**
 * What the worker loops of a session need from the engine (#1281): the player's own values, which any
 * lane may read, and a way to tell the actor something. Nothing here lets a lane change the engine.
 */
internal interface WorkerHost {
    /** The settings, which a new configuration replaces as a whole. */
    val config: PlayerConfig

    /** How much media may be read ahead now, in microseconds, which a network that costs can lower (#1541). */
    val readAheadUs: Long

    /** How many bytes of packets may be held (#1696). */
    val packetBytes: Long

    /** Whether the memory of the device ran low a short time ago (#1696). */
    val memoryIsLow: Boolean

    /** [bytes] went back to the system (#1696). */
    fun gaveBack(bytes: Long)

    /** The position the player reports, in microseconds of the file. */
    val positionUs: Long

    /** The speed the player plays at. */
    val speed: Double

    /** How much later than its clock the sound is heard, as the caller set it. */
    val audioDelay: Duration

    /** The rate of the sound that is heard now, or zero with none. */
    val audibleRate: Double

    /** The newest transport command. */
    val transportStamp: TransportStamp

    /** Says [warning], from any lane. */
    fun warn(warning: PlaybackWarning)

    /** Sends [event] to the listeners, from any lane. */
    fun emitEvent(event: PlayerEvent)

    /** Runs [step] on the actor, at its next pass. */
    fun onActor(step: suspend () -> Unit)

    /** Starts the actor's next pass now rather than at its ordinary pace. */
    fun wakeActor()

    /** Tells the actor that a worker or an output ended with a failure. */
    fun finished(outcome: WorkerOutcome)

    /** Asks the actor for a new output, made from the one already asked for. */
    fun askForOutput(change: (OutputChange?) -> OutputChange?)

    /** Hands the sound just written to the audio taps. */
    fun deliverToTaps(epoch: Generation, pts: Pts, samples: FloatArray, frames: Int, format: AudioFormat)

    /** Lists the caption track that the picture turned out to carry. On the actor. */
    suspend fun adoptCaptions(session: OpenSession, stream: PlayerStreamInfo)

    /** Takes a sound the reads now give. On the actor. */
    suspend fun adoptJoinedAudio()

    /** Shows the lines that a look before the landing of a seek found (#1387). On the actor. */
    fun adoptLines(session: OpenSession, epoch: Generation, lines: List<FoundLines>)

    /** Takes the streams a source lists after a change. On the actor. */
    suspend fun adoptLayout(session: OpenSession, listed: List<PlayerStreamInfo>?, programs: List<MediaProgram>?, reading: List<Int>)

    /** The first file time that belongs to the item of [session]. */
    fun itemFloorUs(session: OpenSession): Long

    /** Where the picture at [ptsUs] finds the end of what [session] shows. */
    fun pictureEndUs(session: OpenSession, ptsUs: Long): Long

    /** Where the sound written up to [untilUs] is cut. */
    fun soundEndUs(session: OpenSession, untilUs: Long): Long

    /** How much a stream of [session] must hold to be ready, in microseconds and in packets. */
    fun readyUs(session: OpenSession): Long
    fun readyPackets(session: OpenSession): Int
}

/**
 * The worker loops of a session: the reads, the two decoders, the sound feed and the picture schedule.
 * Each runs on a lane of its own, reads the session it was started for, and tells the actor through
 * [host]. See [PlaybackCore] for who owns what.
 */
internal class SessionWorkers(
    private val host: WorkerHost,
    private val dispatchers: PlaybackDispatchers,
    private val clock: MonotonicClock,
    private val scope: CoroutineScope,
) {
    private val config: PlayerConfig get() = host.config

    /** Makes the workers of [session], lets them run in [epoch], and listens to its output. Actor only. */
    fun start(session: OpenSession, epoch: Generation) {
        if (session.videoQueue != null && session.videoDecoder != null && session.video != null) {
            session.videoDecodeWorker = Worker(VIDEO_DECODE_WORKER)
            session.videoScheduler = Worker(VIDEO_SCHEDULE_WORKER)
        }
        // Keep the lanes alive even when audio starts deselected. They idle on a null routing
        // snapshot and can be released onto a newly installed lane without creating a session.
        if (session.audioQueues.isNotEmpty()) {
            session.audioDecodeWorker = Worker(AUDIO_DECODE_WORKER)
            session.audioFeedWorker = Worker(AUDIO_FEED_WORKER)
        }
        session.demuxWorker = Worker(DEMUX_WORKER)
        session.workers.forEach { it.release(epoch) }

        session.demuxWorker?.let { worker ->
            session.jobs += launchWorker(session, worker, session.readingLane) { runDemux(session, worker) }
        }
        session.videoDecodeWorker?.let { worker ->
            session.jobs += launchWorker(session, worker, dispatchers.videoDecode) { runVideoDecode(session, worker) }
        }
        session.audioDecodeWorker?.let { worker ->
            session.jobs += launchWorker(session, worker, dispatchers.audioDecode) { runAudioDecode(session, worker) }
        }
        session.audioFeedWorker?.let { worker ->
            session.jobs += launchWorker(session, worker, dispatchers.audioFeed) { runAudioFeed(session, worker) }
        }
        session.videoScheduler?.let { worker ->
            session.jobs += launchWorker(session, worker, dispatchers.videoSchedule) { runVideoSchedule(session, worker) }
        }
        // The sink's device events finally reach a listener. host.warn() is fence-locked,
        // so collecting on the session lane is safe from wherever the sink emits.
        startAudioEventCollector(session)
    }

    fun startAudioEventCollector(session: OpenSession) {
        if (session.audioEventJob != null) return
        val audio = session.audio ?: return
        val job = scope.launch(dispatchers.session) {
            audio.events.collect { event ->
                when (event) {
                    is io.github.yuroyami.kiteplayer.spi.AudioSinkEvent.DeviceLost ->
                        host.warn(PlaybackWarning.AudioDeviceChanged("device lost: " + event.detail))
                    is io.github.yuroyami.kiteplayer.spi.AudioSinkEvent.DeviceChanged ->
                        host.warn(PlaybackWarning.AudioDeviceChanged(event.detail))
                    // Passed on and nothing else: pausing is the media session's policy.
                    is io.github.yuroyami.kiteplayer.spi.AudioSinkEvent.BecameNoisy -> {
                        // A notice from before the last transport command is stale: a tie goes to the command.
                        val stamp = host.transportStamp
                        if (event.atNanos > stamp.atNanos) host.emitEvent(PlayerEvent.AudioOutputBecameNoisy(stamp.mark))
                    }
                    // An underrun warns once per session.
                    is io.github.yuroyami.kiteplayer.spi.AudioSinkEvent.Underrun -> {
                        if (!session.warnedAboutDeviceUnderrun) {
                            session.warnedAboutDeviceUnderrun = true
                            host.warn(PlaybackWarning.AudioDeviceUnderrun(event.detail))
                        }
                    }
                    // The actor opens a new output at its next pass, which comes within its wake
                    // floor. This lane may not touch the session (#563).
                    is io.github.yuroyami.kiteplayer.spi.AudioSinkEvent.FormatChangeRequested ->
                        // A request that says the output is dead stays one, whatever comes after it (#1099).
                        host.askForOutput { waiting ->
                            val dead = waiting?.playback === audio && waiting.replace
                            val setting = waiting?.playback === audio && waiting.setting
                            OutputChange(audio, event.detail, replace = event.replace || dead, setting = setting)
                        }
                    // The actor stops the session, the same way it handles a dead worker. This lane
                    // may not touch the session itself.
                    is io.github.yuroyami.kiteplayer.spi.AudioSinkEvent.Failed -> {
                        val outcome = WorkerOutcome(session.token, AUDIO_DEVICE, PlaybackException(event.error))
                        session.firstWorkerOutcome.compareAndSet(null, outcome)
                        host.finished(outcome)
                    }
                }
            }
        }
        session.audioEventJob = job
        session.jobs += job
    }

    /**
     * Launches one worker so that every way it can end arrives on one channel.
     *
     * A crash becomes a message the actor handles rather than a coroutine that vanishes, which is the
     * difference between a typed failure and a player that hangs with no explanation.
     */
    fun launchWorker(
        session: OpenSession,
        worker: Worker,
        context: CoroutineContext,
        body: suspend () -> Unit,
    ): Job =
        scope.launch(context) {
            try {
                body()
            } catch (failure: Throwable) {
                // Only the lane's own cancellation is a clean stop. One that code the lane called
                // threw while the lane runs is its failure, and is reported as one (#589): taken
                // for a stop, it ended the lane with nothing said, and playback stood still.
                throwIfOwnCancellation(failure)
                // A stray CancellationException is posted as the failure it is, wrapped, because
                // the outcome handler and every path that rethrows a worker's failure on the actor
                // would otherwise take it for a cancellation and drop it: the lane ended with no
                // teardown and no error, and the player sat in Buffering (#709).
                val cause = if (failure is CancellationException) {
                    IllegalStateException("the ${worker.name} lane was cancelled by code it called: ${failure.message}", failure)
                } else {
                    failure
                }
                val outcome = WorkerOutcome(session.token, worker.name, cause)
                session.firstWorkerOutcome.compareAndSet(null, outcome)
                host.finished(outcome)
            } finally {
                worker.markFinished()
            }
        }

    /** Reads packets and hands them to the per-stream queues, stalling when the total is over budget. */
    suspend fun runDemux(session: OpenSession, worker: Worker) {
        val late = LateStreams(session.readStreams, session.source.streams)
        // Whether the sound of the place still has to be found after the reads moved (#1921).
        val soundLook = SoundLook()
        try {
            demuxLoop(session, worker, late, soundLook)
        } finally {
            soundLook.close()
            late.close()
        }
    }

    private suspend fun demuxLoop(session: OpenSession, worker: Worker, late: LateStreams, soundLook: SoundLook) {
        var epoch = worker.epoch
        var restarts = worker.releases
        var ended = false
        // The streams that have read past the item's clip end since the reads last moved (#456).
        val pastClipEnd = HashSet<Int>()
        // The decode time of the last packet each stream was given since the reads last moved, and,
        // after a seek back for a sound being fetched, the time up to which each stream's packets are
        // ones it already has (#455).
        val lastRead = HashMap<Int, Long>()
        val readAgainUpTo = HashMap<Int, Long>()
        // The streams that have given a packet, and the ones a full read-ahead found empty after
        // that, which are over until they give a packet again (#570).
        val everRead = HashSet<Int>()
        val overForNow = HashSet<Int>()
        // How far any stream had read when each gave its last packet. That is past its own time where a file
        // holds its streams apart (#1920).
        val readUpToWhenGiven = HashMap<Int, Long>()
        // The time of the first packet read since the reads last moved.
        var readsFromUs = NO_POSITION
        // How far apart the last picture packets are, which tells slides from a film (#1920), or null.
        var pictureGapUs: Long? = null
        // Where the reads were before they last went back, and how far they are since (#1842).
        var hadReadUpTo = Long.MIN_VALUE
        var readAgainAt = Long.MIN_VALUE
        // Where each stream had read when a seek cut a read short (#713).
        var cutAt: Map<Int, Long>? = null
        val lines = LineLook(session, host)
        val queueOf = { index: Int ->
            session.audioQueues[index] ?: session.subtitleQueues[index] ?: session.pictureQueues[index]
                ?: session.videoQueue?.takeIf { it.streamIndex == index }
        }
        while (true) {
            worker.checkpoint()
            pruneInactiveSwitchCaches(session)
            // Every restart voids what this loop remembers, and a restart is not the same thing as an
            // epoch change: one seek can flush and restart the pipeline several times under one epoch.
            if (worker.releases != restarts) {
                // A seek after a cut moved the reads. A cut whose seek was refused keeps where the
                // reads were, even when the cut came between two reads (#713).
                cutAt = if (session.source.readState == ReadState.NeedsSeek) cutAt ?: HashMap(lastRead) else null
                restarts = worker.releases
                epoch = worker.epoch
                ended = false
                pastClipEnd.clear()
                lastRead.clear()
                readAgainUpTo.clear()
                hadReadUpTo = Long.MIN_VALUE
                // The flush took back every end, and the reads may land where the stream has packets.
                overForNow.clear()
                session.soundGap.value = null
                readsFromUs = NO_POSITION
                pictureGapUs = null
                soundLook.restarted()
                // A seek moved the reads, so the rate starts over from where they land.
                session.readRate.restart()
                session.giveBackPast.value = NO_POSITION
                late.dropHeld()
                session.readsEndedAtUs.value = NO_CLIP_END
                lines.restarted()
            }
            // At the end of the media nothing more is read, so the reads may stay where the look left them.
            session.readsAway.value?.takeUnless { ended }?.let { at ->
                cutAt = null
                if (!bringReadsBack(session, at, soundLook.leadUs + (pictureGapUs ?: 0L))) return@let
                session.readsAway.value = null
                readAgainUpTo.clear()
                readAgainUpTo.putAll(at)
                lastRead.putAll(at)
            }
            if (session.readsAway.value != null && !ended) continue
            joinAddedAudio(session, late, lastRead)
            session.readChange.getAndSet(null)?.let { change ->
                overForNow -= change.add + change.remove
                everRead -= change.add + change.remove
                if (changeReading(session, late, change, epoch, queueOf, lastRead, readAgainUpTo, ended)) ended = false
                hadReadUpTo = readAgainUpTo.values.maxOrNull() ?: Long.MIN_VALUE
                readAgainAt = Long.MIN_VALUE
                // A change with no place to read from came before the wish.
                if (change.readFromUs != null && session.videoStream?.index in change.add) session.pictureReadAgain.value = false
            }
            if (!late.idle) late.deliver(queueOf, epoch, ended)
            val keepUntilUs = session.giveBackPast.getAndSet(NO_POSITION)
            if (keepUntilUs != NO_POSITION && giveBackMemory(session, keepUntilUs, late, lastRead, readAgainUpTo)) {
                ended = false
                pastClipEnd.clear()
                session.readsEndedAtUs.value = NO_CLIP_END
            }
            // Behind the picture and the sound of the seek, which have what they need by now (#1387).
            if (session.linesWanted.value && lines.isDue(idle = ended || overBudget(session))) {
                lines.look(worker, epoch, lastRead) { packet -> takeNews(session, late, packet) }
                continue
            }
            if (session.recordsWatched.value) (session.source as? RecordingCapable)?.recordUpTo(Pts(host.positionUs.coerceAtLeast(0L)))
            if (ended) {
                if (session.readChange.value == null) session.recordingReadUs.value = Long.MAX_VALUE
                worker.nap(WORKER_POLL)
                continue
            }
            // A paused player holds a live sender instead of reading it (#441).
            if (session.liveHold.wanted.value && holdLiveReads(session, worker)) continue
            // What the streams already have takes no room, but a stream that is read anew does (#1842).
            if ((readAgainAt >= hadReadUpTo || !readsPastBudget(session)) && overBudget(session)) {
                // Waiting for room is the normal answer. It is the wrong answer when the reason there is no
                // room is that one stream has read far ahead of another, because then the starved stream's
                // decoder is what everything is waiting for and more reading is the only way to reach it.
                when (relieveInterleaving(session, epoch, everRead, overForNow, lastRead, readUpToWhenGiven, readsFromUs, pictureGapUs)) {
                    Relief.None -> {
                        // Woken by whichever consumer takes something, rather than by a timer, so read-ahead
                        // resumes the moment there is room. Nothing is taken here, so the bounded wait can lose
                        // at most a wake-up.
                        // No queue at all is a parked video-only item; the poll is the only wake-up then.
                        val drained = session.selectedQueues().firstOrNull()
                        worker.napUntil(WORKER_POLL, drained?.drainSignal)
                        continue
                    }
                    Relief.Freed -> continue
                    // The next read goes ahead, past the budget.
                    Relief.ReadOn -> Unit
                }
            }
            if (session.source.readState == ReadState.NeedsSeek) {
                // A seek cut a read short and was then refused, so the reads go back to where they
                // were, and each stream drops what it already has, as after a change of sound (#713).
                // With nothing read since the reads last moved, they go back to the position heard.
                val at = cutAt ?: HashMap(lastRead)
                cutAt = null
                readAgainUpTo.clear()
                readAgainUpTo.putAll(at)
                session.source.seekToKeyframe(Pts(at.values.minOrNull() ?: host.positionUs.coerceAtLeast(0L)))
            }
            // Marked for the stall timeout: the actor measures how long this read waits.
            session.stallWatch.begin()
            val readStartedNanos = clock.nanos()
            val packet = try {
                session.source.readPacket()
            } catch (failure: Throwable) {
                throwIfOwnCancellation(failure)
                // A seek cut this read short (#713). The lane parks at its checkpoint.
                if (session.source.readState != ReadState.NeedsSeek) throw failure
                continue
            } finally {
                session.stallWatch.end()
            }
            // The timeline is measured on one stream, the video when there is one.
            val measured = session.videoStream?.index ?: session.audioStream?.index
            session.packetsRead.incrementAndGet()
            session.readRate.read(
                clock.nanos() - readStartedNanos,
                packet?.takeIf { it.streamIndex == measured }?.pts?.micros,
            )
            if (packet == null) {
                soundLook.takeAllEarly().forEach { early -> queueOf(early.streamIndex)?.offer(early, epoch) ?: early.close() }
                // Held packets go ahead of the end, which a queue keeps after what it holds.
                if (!late.idle) late.deliver(queueOf, epoch, ended = true)
                session.demuxQueues.forEach { it.signalEndOfStream(epoch) }
                ended = true
                continue
            }
            takeNews(session, late, packet)
            // Read before the packet is handed on, which gives it away.
            val readIndex = packet.streamIndex
            val readAtUs = (packet.dts ?: packet.pts)?.micros
            val looksForSound = session.source.seekable && !session.source.realTime && session.audioQueues.isNotEmpty()
            if (looksForSound && readIndex == session.videoStream?.index && soundLook.pictureRead(packet.pts?.micros, session.discardBeforeUs.value)) {
                packet.close()
                continue
            }
            if (looksForSound && readAtUs != null && readIndex in session.audioQueues) {
                val answer = soundLook.soundRead(readAtUs)
                if (answer is SoundLook.Answer.GoBack && lookForSound(session, answer)) {
                    packet.close()
                    soundLook.wentBack(answer)
                    // No sound was given yet, and lines that were given are read again.
                    lastRead.forEach { (index, at) -> if (index in session.subtitleQueues) readAgainUpTo[index] = at }
                    readsFromUs = NO_POSITION
                    continue
                }
                if (answer == SoundLook.Answer.Drop) {
                    soundLook.keepEarly(packet)
                    continue
                }
                soundLook.takeEarly(readIndex, readAtUs)?.let { early -> queueOf(early.streamIndex)?.offer(early, epoch) ?: early.close() }
            }
            // The cover's one packet is the picture as the file holds it: copied once, before the
            // lane decodes it or, with the picture parked, throws it away (#425).
            val cover = session.videoStream
            if (cover != null && cover.isCoverArt && readIndex == cover.index && session.coverArt.value == null) {
                session.coverArt.value = io.github.yuroyami.kiteplayer.CoverArt(packet.copyBytes(), coverMimeType(cover.codec))
            }
            // After a seek back for a sound being fetched, what a stream already has is read again
            // and dropped, so the picture and the sound heard go on as they were (#455).
            if (readAtUs != null) {
                readAgainAt = maxOf(readAgainAt, readAtUs)
                if (session.readChange.value == null) session.recordingReadUs.value = readAgainAt
            }
            readAgainUpTo[readIndex]?.let { upTo ->
                if (readAtUs == null || readAtUs <= upTo) {
                    packet.close()
                    continue
                }
                readAgainUpTo.remove(readIndex)
            }
            if (readAtUs != null) {
                if (readIndex == session.videoStream?.index) {
                    // The largest of the last ones, because a slide can be stored twice.
                    lastRead[readIndex]?.let { before -> pictureGapUs = maxOf(readAtUs - before, (pictureGapUs ?: 0L) / 2) }
                }
                lastRead[readIndex] = readAtUs
                readUpToWhenGiven[readIndex] = lastRead.values.max()
                if (readsFromUs == NO_POSITION) readsFromUs = readAtUs
            }
            lines.packetRead(readIndex, readAtUs, packet.sizeBytes)
            everRead += readIndex
            if (overForNow.remove(readIndex)) {
                // The stream was over only for now. Its lane starts again from this packet.
                val queue = if (readIndex == session.videoStream?.index) session.videoQueue else queueOf(readIndex)
                queue?.reopen(epoch)
                session.soundGap.update { gap -> if (gap?.index == readIndex) SoundGap(readIndex, returned = true) else gap }
            }
            when (packet.streamIndex) {
                session.videoStream?.index -> session.videoQueue?.let { queue ->
                    val startsBeforeUs = if (packet.isKeyframe) packet.pts?.micros else null
                    queue.offer(packet, epoch)
                    // The newest picture of a camera is the only one worth a decode, or a slow decoder shows it later and later (#1803).
                    if (startsBeforeUs != null && session.source.showsOnArrival) queue.dropBeforeKeyframe(startsBeforeUs)
                    if (startsBeforeUs != null && startsBeforeUs <= session.pictureRunUpEndsAtUs) queue.dropBeforeKeyframe(session.pictureRunUpEndsAtUs)
                } ?: packet.close()
                else -> {
                    // A stream asked for since the open keeps its order behind what it already holds.
                    if (late.waits(packet.streamIndex)) {
                        late.hold(packet)
                    } else {
                        val queue = queueOf(packet.streamIndex)
                        if (queue == null) packet.close() else queue.offer(packet, epoch)
                    }
                }
            }
            // The item's clip end ends the reads as the end of the input would (#456). The packets
            // past it are queued all the same, and the lanes drop what they decode past it.
            val clipEndUs = session.lanesEndUs.value
            if (clipEndUs != NO_CLIP_END && readPastClipEnd(session, readIndex, readAtUs, clipEndUs, pastClipEnd)) {
                if (!late.idle) late.deliver(queueOf, epoch, ended = true)
                session.demuxQueues.forEach { it.signalEndOfStream(epoch) }
                ended = true
                session.readsEndedAtUs.value = clipEndUs
            }
        }
    }

    /**
     * Gives back the packets past [keepUntilUs] and the bytes that the reader holds, because the memory runs low (#1696). The
     * reads go back to the first packet that went, and what each stream still has is read past, so nothing is missing later.
     * A source that cannot go back keeps its packets, and so does one whose reads are on another errand.
     *
     * @return true when the reads moved, so an end the lane saw no longer stands.
     */
    private suspend fun giveBackMemory(
        session: OpenSession, keepUntilUs: Long, late: LateStreams, lastRead: HashMap<Int, Long>, readAgainUpTo: HashMap<Int, Long>,
    ): Boolean {
        val busy = readAgainUpTo.isNotEmpty() || !late.idle || session.arrivingSound != null || session.recordsWatched.value ||
            session.readsAway.value != null || session.readChange.value != null
        // The bytes of the reader go first, because the reads move away from them.
        var given = session.cachingIo?.giveBack { host.memoryIsLow } ?: 0L
        var moved = false
        // The packets wait for the errand. A later warning or a seek replaces the wish.
        if (busy && keepUntilUs != Long.MAX_VALUE && host.memoryIsLow) session.giveBackPast.compareAndSet(NO_POSITION, keepUntilUs)
        if (keepUntilUs != Long.MAX_VALUE && !busy && session.source.seekable && !session.source.realTime && session.source.readState != ReadState.NeedsSeek) {
            val cuts = session.allPacketQueues.mapNotNull { queue -> queue.firstAfter(keepUntilUs)?.let { queue to it } }
            val from = cuts.minOfOrNull { it.second }
            if (from != null) {
                moved = try {
                    session.source.seekToKeyframe(Pts(from))
                    true
                } catch (failure: Throwable) {
                    throwIfOwnCancellation(failure)
                    // The reads stay where they were, and so do the packets.
                    false
                }
            }
            if (moved) {
                for ((queue, at) in cuts) {
                    // A lane can have taken packets meanwhile, so the cut says where it was made.
                    val cut = queue.cutFrom(at) ?: continue
                    given += cut.bytes
                    lastRead[queue.streamIndex] = cut.atUs - 1
                }
                readAgainUpTo.putAll(lastRead)
                session.readRate.restart()
            }
        }
        host.gaveBack(given)
        return moved
    }

    /** Takes what [packet] says about the container rather than about its own stream. */
    private fun takeNews(session: OpenSession, late: LateStreams, packet: PlayerPacket) {
        // A list the media announces does not know the item's external audio streams (#392).
        val listed = packet.newStreams?.let { session.source.streamsAnnouncedBy(packet, it) }
        val programs = packet.newPrograms
        if (listed != null || programs != null) announceLayout(session, late, listed, programs)
        // A song's new tags show when this packet is heard, which the actor watches for (#423).
        packet.newContainerTags?.let { tags ->
            val atUs = (packet.pts ?: packet.dts)?.micros ?: Long.MIN_VALUE
            session.tagChanges.update { it + (atUs to session.source.withListNames(tags)) }
        }
        // The stream's timed events, which the actor places on the item's timeline (#702).
        packet.newTimedEvents?.takeIf { it.isNotEmpty() }?.let { events ->
            session.timedEventsRead.update { it + events }
        }
    }

    /**
     * Seeks back to where the reads were before a [LineLook], to the packets after [at] of each
     * stream. The caller drops the ones before. Answers false when a user's seek cut this one short.
     * The picture of a film of slides can lie [pictureBehindUs] behind the sound read with it (#1921).
     */
    private suspend fun bringReadsBack(session: OpenSession, at: Map<Int, Long>, pictureBehindUs: Long): Boolean {
        val playing = at.filterKeys { it !in session.subtitleQueues }.values
        val newestUs = playing.maxOrNull() ?: host.positionUs
        // A stream that ended long ago has nothing more to give. The packets right after a keyframe
        // can come without a decode time, so the reads start a little before the last one.
        val pictureUs = session.videoStream?.let { at[it.index] }?.takeIf { it >= newestUs - INTERLEAVE_REACH_US - pictureBehindUs }
        val fromUs = (playing.filter { it >= newestUs - INTERLEAVE_REACH_US } + listOfNotNull(pictureUs)).minOrNull() ?: newestUs
        session.stallWatch.begin()
        try {
            session.source.seekToKeyframe(Pts((fromUs - READ_BACK_MARGIN_US).coerceAtLeast(0L)))
            return true
        } catch (failure: Throwable) {
            throwIfOwnCancellation(failure)
            if (session.source.readState != ReadState.NeedsSeek) throw failure
            return false
        } finally {
            session.stallWatch.end()
        }
    }

    /** Moves the reads back to where [place] says. False when they stay, or when a user's seek cut this one short. */
    private suspend fun lookForSound(session: OpenSession, place: SoundLook.Answer.GoBack): Boolean {
        session.stallWatch.begin()
        try {
            if (place.pictureUs == null) return session.source.seekToSound(Pts(place.soundUs))
            session.source.seekToKeyframe(Pts(place.pictureUs))
            return true
        } catch (failure: Throwable) {
            throwIfOwnCancellation(failure)
            if (session.source.readState != ReadState.NeedsSeek) throw failure
            return false
        } finally {
            session.stallWatch.end()
        }
    }

    /**
     * The demux lane's half of [PlaybackCore.addExternalAudio] (#1297): joins each waiting file to the source,
     * which goes on reading what it read. The actor then lists the file's tracks.
     */
    private fun joinAddedAudio(session: OpenSession, late: LateStreams, lastRead: Map<Int, Long>) {
        if (session.inputsToJoin.value.isEmpty()) return
        for (joining in session.inputsToJoin.getAndSet(emptyList())) {
            session.backendSession = withInputAdded(session.backendSession, joining.input, late.selection, lastRead.values.maxOrNull(), session.reportsTo)
            if (joining.originUs != null) (session.source as? ExternalAudioSource)?.placeOnItem(joining.originUs, joining.untilUs)
        }
        host.onActor { host.adoptJoinedAudio() }
    }

    /**
     * The demux lane's half of a change to what the source reads (#455): asks the source for the
     * new set, empties the queues of the streams it starts or stops reading, so a stream fetched
     * again holds nothing from before, and, for a source that can seek, seeks the reads back to
     * [ReadChange.readFromUs] with every other stream's packets up to where it had read marked as
     * ones it already has. A live source cannot seek, and a fetched sound starts where the reads are.
     *
     * @return true when the reads moved, so an end the lane saw no longer stands.
     */
    private suspend fun changeReading(
        session: OpenSession,
        late: LateStreams,
        change: ReadChange,
        epoch: Generation,
        queueOf: (Int) -> PacketQueue?,
        lastRead: HashMap<Int, Long>,
        readAgainUpTo: HashMap<Int, Long>,
        ended: Boolean,
    ): Boolean {
        // Read to its end and unable to go back, the source has nothing more of a new sound to give.
        if (ended && change.add.isNotEmpty() && !session.source.seekable) {
            session.readChangeFailure.value = "the source cannot seek and was read to its end, so the sound cannot be read for what is left"
            return false
        }
        val next = late.selection + change.add - change.remove
        try {
            session.source.selectStreams(next)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            session.readChangeFailure.value = "the source would not read the new set${causeDetail(failure)}"
            return false
        }
        late.reselect(next)
        (change.add + change.remove).forEach { index ->
            queueOf(index)?.flushTo(epoch)
            lastRead.remove(index)
            readAgainUpTo.remove(index)
        }
        // The flush took the end away, and at the end of the file nothing says it again.
        fun endAgain() {
            if (ended) (change.add + change.remove).forEach { queueOf(it)?.signalEndOfStream(epoch) }
        }
        val from = change.readFromUs
        if (from == null || !session.source.seekable) {
            endAgain()
            return false
        }
        readAgainUpTo.clear()
        lastRead.forEach { (index, at) -> if (index in next) readAgainUpTo[index] = at }
        try {
            session.source.seekToKeyframe(Pts(from))
            session.readsAway.value = null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            // The reads stay where they were: the fetched sound starts there, as on a live source.
            readAgainUpTo.clear()
            endAgain()
            if (change.add.isEmpty() && change.remove.isEmpty()) {
                host.warn(PlaybackWarning.CommandRefused("startRecording", "the reads could not go back to the picture shown${causeDetail(failure)}"))
            } else {
                host.warn(PlaybackWarning.CommandRefused("selectTrack", "the reads could not go back for the new stream${causeDetail(failure)}"))
            }
        }
        return true
    }

    /**
     * Whether reads that went back may go on over the budget: while a stream still needs them to play, and
     * else up to twice the budget, as with streams stored apart. Without an end, a change to a video track of
     * a high bitrate held several times the budget.
     */
    private fun readsPastBudget(session: OpenSession): Boolean {
        if (session.allPacketQueues.sumOf { it.bytesBuffered } < 2 * host.packetBytes) return true
        val readyUs = host.readyUs(session)
        val readyPackets = host.readyPackets(session)
        return session.selectedQueues().any { !session.isReady(it, readyUs, readyPackets, host.positionUs) }
    }

    /**
     * The demux lane's half of a [LiveHold] (#441): tells the source the player paused, repeats the
     * call every [LIVE_KEEPALIVE] as the keepalive, and naps between calls instead of reading. Answers
     * false when the source has no notion of a pause, and the lane then reads as it always did. A
     * call that fails means the session is gone; the lane stops calling and play opens it again.
     */
    private suspend fun holdLiveReads(session: OpenSession, worker: Worker): Boolean {
        val hold = session.liveHold
        if (hold.refused.value) return false
        if (hold.lost.value == null) {
            val now = clock.nanos()
            if (!hold.told.value || now - hold.lastCallNanos >= LIVE_KEEPALIVE.inWholeNanoseconds) {
                hold.lastCallNanos = now
                try {
                    if (!session.source.pauseReading()) {
                        hold.refused.value = true
                        return false
                    }
                    hold.told.value = true
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Throwable) {
                    hold.lost.value = failure
                }
            }
        }
        worker.nap(WORKER_POLL)
        return true
    }

    /**
     * Whether the reads have passed the item's clip end at [endUs] (#456): every stream that plays has
     * read a packet that decodes there or later, so everything shown or heard before it has been
     * read. Decode order is what counts, because a picture shown before the end can come after one
     * shown past it in the file, but never after one that decodes past it. Demux lane only.
     */
    private fun readPastClipEnd(session: OpenSession, index: Int, atUs: Long?, endUs: Long, passed: MutableSet<Int>): Boolean {
        if (atUs == null || atUs < endUs) return false
        passed += index
        val audio = session.audioStream?.index
        val picture = session.videoStream
            ?.takeIf { !it.isCoverArt && !it.isSparse && !session.videoParked.value }
            ?.index
        if (audio == null && picture == null) return true
        return (audio == null || audio in passed) && (picture == null || picture in passed)
    }

    /**
     * The demux lane's answer to a packet that says the source's streams or programmes changed
     * (#509). Every stream the lane does not read yet is asked for now, before the next read, because
     * the source skips a stream nobody asked for. The actor then makes their caches and updates the
     * tracks. A picture is read into a cache like a sound, so that one the player turns to shows at
     * the position rather than from wherever the reads had got to by then (#527).
     */
    private fun announceLayout(
        session: OpenSession,
        late: LateStreams,
        listed: List<PlayerStreamInfo>?,
        programs: List<MediaProgram>?,
    ) {
        val unread = session.unreadSounds.value
        // A stream that is not read stays so when the news tells only that a picture is HDR10+ (#1777).
        val fresh = listed.orEmpty()
            .filter { late.saysMoreThanItsRange(it) }
            .filter { it.index !in late.selection && it.index !in unread && !(it.kind == TrackKind.Video && it.isCoverArt) }
            .map { it.index }
        var reading = emptyList<Int>()
        if (fresh.isNotEmpty()) {
            try {
                session.source.selectStreams(late.selection + fresh)
                late.added(fresh)
                reading = fresh
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                fresh.forEach { index ->
                    host.warn(PlaybackWarning.TrackDeselected(TrackId(index), "the source would not read it${causeDetail(failure)}"))
                }
            }
        }
        host.onActor { host.adoptLayout(session, listed, programs, reading) }
    }

    /** Keeps alternate-track history near presentation time without making it backpressure video. */
    private fun pruneInactiveSwitchCaches(session: OpenSession) {
        // The published position is the playing item's, not this one's.
        if (session.preloading.value) return
        val positionUs = host.positionUs
        val previous = session.lastSwitchCachePrunePositionUs
        if (previous != Long.MIN_VALUE && positionUs - previous < SWITCH_CACHE_PRUNE_STEP_US) return
        session.lastSwitchCachePrunePositionUs = positionUs

        val audioCutoff = positionUs - audioSwitchHistoryUs()
        val activeAudio = session.audioQueue
        session.audioQueues.values.forEach { queue ->
            if (queue !== activeAudio) {
                queue.dropBefore(audioCutoff, assumedDurationUs = AUDIO_PRUNE_ASSUMED_PACKET_DURATION_US, untimedEndsByNext = true)
            }
        }
        val subtitleCutoff = positionUs - CUE_PRUNE_BEHIND_MICROS
        // Both lanes' queues, primary and secondary, read from what the actor published: a lane's
        // queue has one consumer, its lane, and the actor's own fields are not the demux lane's (#807).
        val readSubtitles = session.subtitleQueuesInUse
        session.subtitleQueues.values.forEach { queue ->
            if (readSubtitles.none { it === queue }) {
                queue.dropBefore(subtitleCutoff, assumedDurationUs = CUE_PRUNE_BEHIND_MICROS)
            }
        }
        // A picture keeps only from the keyframe a switch at the position would start on (#527).
        val activePicture = session.videoQueue
        session.pictureQueues.values.forEach { queue ->
            if (queue !== activePicture) queue.dropBeforeKeyframe(positionUs)
        }
        if (session.keepsParkedPicture) activePicture?.dropBeforeKeyframe(positionUs, elseNothing = true)
    }

    fun audioSwitchHistoryUs(): Long = minOf(
        config.buffer.totalDuration.inWholeMicroseconds / 2,
        maxOf(config.buffer.readyDuration.inWholeMicroseconds, AUDIO_SWITCH_MIN_HISTORY_US),
    )

    /**
     * The read-ahead bound, across every stream at once.
     *
     * A per-stream limit that stalls the producer deadlocks on a badly interleaved file, so the decision
     * belongs where every stream is visible.
     */
    fun overBudget(session: OpenSession): Boolean {
        val queues = session.selectedQueues()
        // Nothing plays, as in a silent video whose picture is off, so nothing needs a read: the lane
        // would otherwise throw the whole file away as fast as it comes (#1155).
        // A sound on its way to be heard does need it (#1839).
        if (queues.isEmpty()) {
            val arriving = session.arrivingSound?.let { session.audioQueues[it.index] } ?: return true
            return arriving.bufferedUs >= host.readAheadUs || arriving.bytesBuffered >= host.packetBytes
        }
        // Every alternate cache counts toward the BYTE cap: retained packets are real memory. Only
        // playback-carrying queues count toward duration, otherwise retained history looks like
        // forward read-ahead and can deadlock the demuxer.
        val bytes = session.allPacketQueues.sumOf { it.bytesBuffered }
        val longest = queues.maxOf { it.bufferedUs }
        return bytes >= host.packetBytes || longest >= host.readAheadUs
    }

    /**
     * Truncates a stream that has read far ahead of a starved one, and says so.
     *
     * This is the interleaving deadlock every player meets once. The read-ahead budget is reached by one
     * stream while another has nothing; that other stream's decoder starves, so its clock stops, so nothing
     * is consumed, so the budget is never freed. A gap in one stream beats a player that has stopped, so the
     * newest end of the hoarding queue is dropped to make room. Legal only at the tail of a run that has not
     * been decoded yet, which is exactly where this cuts.
     *
     * Called from the demux worker. Everything it touches is either immutable or guarded by the queue's own
     * lock, and the warning goes through a flow whose emission is thread safe.
     *
     * A stream that has given packets before is different (#570). A full read-ahead that finds it
     * empty means the stream ended before the others, or has a long hole, and a cut would throw
     * away media of a file that is interleaved well. Such a stream is over for now: its queue ends,
     * so its lane drains and the other streams play on with every packet kept. mpv marks a stream
     * as ended the same way when its packet queues are full. A later packet of the stream takes the
     * end back.
     *
     * A queue can also be empty only because its lane takes each packet as it comes, as a stream
     * does just after it came back. Its last packet is then near the newest one read. The reads go
     * on past the budget for such a stream, until [INTERLEAVE_REACH_US] of the others was read with
     * nothing of it, or twice the byte budget is held.
     */
    private fun relieveInterleaving(
        session: OpenSession,
        epoch: Generation,
        everRead: Set<Int>,
        overForNow: MutableSet<Int>,
        lastRead: Map<Int, Long>,
        readUpToWhenGiven: Map<Int, Long>,
        readsFromUs: Long,
        pictureGapUs: Long?,
    ): Relief {
        val queues = session.selectedQueues()
        // Relief exists for the deadlock, not for routine budget pressure. While every selected
        // queue is ready, waiting for a drain is the correct answer, and cutting anything would
        // eat the switch caches of every healthily paused session sitting at its duration cap.
        // A selected queue held UNDER readiness by the budget is the deadlock: playback cannot
        // start, so nothing will ever drain, so the budget can never free itself.
        val readyUs = host.readyUs(session)
        if (queues.all { session.isReady(it, readyUs, host.readyPackets(session), host.positionUs) }) {
            // The next slide is due soon, and its decoder may give it only once it has the slides after it (#1920).
            val pictures = session.videoQueue ?: return Relief.None
            val dueUs = session.videoOwed.firstUs
            val slideIsDue = pictures.count == 0 && !pictures.isEndOfStream && dueUs != Long.MAX_VALUE &&
                !session.pictureStands(maxOf(host.positionUs, session.originUs) + INTERLEAVE_REACH_US)
            return if (slideIsDue && session.allPacketQueues.sumOf { it.bytesBuffered } < host.packetBytes) Relief.ReadOn else Relief.None
        }
        queues.firstOrNull { it.count == 0 && !it.isEndOfStream && it.streamIndex in everRead }?.let { over ->
            // How much of the other streams was read since this one last gave a packet. A stream
            // with no packet since the reads moved counts from where they started.
            val newest = lastRead.values.maxOrNull()
            val last = lastRead[over.streamIndex]?.let { maxOf(it, readUpToWhenGiven[over.streamIndex] ?: it) } ?: readsFromUs.takeIf { it != NO_POSITION }
            val behindUs = if (newest != null && last != null) newest - last else Long.MAX_VALUE
            val held = session.allPacketQueues.sumOf { it.bytesBuffered }
            if (behindUs < INTERLEAVE_REACH_US && held < 2 * host.packetBytes) return Relief.ReadOn
            // A slide that is still to come can wait in the decoder for a packet stored a minute later (#1920).
            val slides = pictureGapUs == null || pictureGapUs >= SLIDE_GAP_US
            val toCome = slides && over === session.videoQueue &&
                (session.videoOwed.firstUs != Long.MAX_VALUE || (over.newestEndUs ?: Long.MIN_VALUE) > maxOf(host.positionUs, session.discardBeforeUs.value))
            if (toCome && behindUs < SLIDE_REACH_US && held < host.packetBytes) return Relief.ReadOn
            // Before the end, so the actor never sees an ended queue without the gap that explains it.
            if (session.audioLane?.queue === over) session.soundGap.value = SoundGap(over.streamIndex, returned = false)
            overForNow += over.streamIndex
            over.signalEndOfStream(epoch, forNow = true)
            return Relief.Freed
        }
        // Sound for minutes can stand before the first picture, as in a slide film that FFmpeg wrote. It is
        // small, so it is all kept and read past while there is memory for it (#1920). A stream whose first
        // packets came that late still needs the reads as much.
        val readyPackets = host.readyPackets(session)
        val starved = queues.firstOrNull { it.count == 0 && !it.isEndOfStream } ?: queues.firstOrNull { queue ->
            val at = lastRead[queue.streamIndex]
            !session.isReady(queue, readyUs, readyPackets, host.positionUs) && at != null && (readUpToWhenGiven[queue.streamIndex] ?: at) - at > readyUs
        }
        if (starved != null && session.allPacketQueues.sumOf { it.bytesBuffered } < host.packetBytes) return Relief.ReadOn
        // An inactive switch cache is sacrificed first. It counts against the same byte cap, and a
        // lane whose packets carry no timestamps cannot be pruned by position, so it can hold the
        // whole cap on its own. Cutting it cannot gap what is on screen; the only
        // cost is a later track switch refusing for insufficient coverage, and that refusal is
        // typed and told, so this needs no warning of its own.
        val inactiveHoarder = session.allPacketQueues
            .filter { queue -> queues.none { it === queue } }
            .maxByOrNull { it.bytesBuffered }
        // A picture cache goes whole: a cut in the middle of its run would leave every picture after
        // the cut built on ones that are gone, and the reads refill it from the next keyframe (#527).
        val keepBytes = when {
            inactiveHoarder == null -> 0L
            inactiveHoarder === session.videoQueue || session.pictureQueues.values.any { it === inactiveHoarder } -> 0L
            else -> inactiveHoarder.bytesBuffered / 2
        }
        if (inactiveHoarder != null && inactiveHoarder.count > 0 && inactiveHoarder.dropFromTail(keepBytes) > 0) {
            return Relief.Freed
        }
        // Cutting the media being played needs true starvation, not mere unreadiness.
        if (starved == null) return Relief.None
        val hoarding = queues.maxByOrNull { it.bytesBuffered } ?: return Relief.None
        if (hoarding === starved || hoarding.count == 0) return Relief.None

        // Half of what it holds, measured in its own bytes rather than against the byte cap, because the cap
        // that was reached may have been the duration one and a byte target would then drop nothing at all.
        val dropped = hoarding.dropFromTail(hoarding.bytesBuffered / 2)
        if (dropped == 0) return Relief.None
        // Once per session. The condition persists for as long as the file is badly interleaved, and a
        // warning per drop would bury everything else a caller is listening for.
        if (!session.warnedAboutInterleaving) {
            session.warnedAboutInterleaving = true
            host.warn(PlaybackWarning.PathologicalInterleaving(TrackId(starved.streamIndex), dropped))
        }
        return Relief.Freed
    }

    suspend fun runVideoDecode(session: OpenSession, worker: Worker) {
        var queue = session.videoQueue ?: return
        var decoder = session.videoDecoder ?: return
        val video = session.video ?: return
        var epoch = worker.epoch
        var restarts = worker.releases
        var ending = false
        // Set when a late packet was thrown away and cleared by the next keyframe; see skipToKeyframe.
        var skippingToKeyframe = false
        // The speed the decoder was last told, which is 1 for a new one (#1413).
        var toldSpeed = 1.0
        // What the decoder was last told to skip; see skipNonReferenceBeforeTarget. A flush leaves
        // the decoder's setting as it was, so this carries across one too.
        var skippingNonReference = false
        val held = HeldLanding()
        // The captions a hardware decoder's pictures may not carry, read from the packets (#611).
        var captions = PacketCaptions.forLane(session.videoStream, decoder)
        try {
            while (true) {
                // Every park ends in a restart, which drops the held frame, so it goes before the
                // park, while its decoder is alive: a picture that changes or goes off closes that
                // decoder while this lane is parked (#527, #529).
                worker.checkpoint { held.drop(session) }
                if (worker.releases != restarts) {
                    restarts = worker.releases
                    // A park that keeps the epoch may leave packets in the decoder, so the count goes on.
                    if (epoch != worker.epoch) {
                        session.videoOfferedUs = Long.MIN_VALUE
                        session.pictureJoinsAtUs.value = Long.MIN_VALUE
                        session.decoderEmptied()
                        session.pictureRests.value = false
                    }
                    epoch = worker.epoch
                    // The flush cleared the decoder, so its drain signal has to be sent again.
                    ending = false
                    // A flush re-anchors on a keyframe by construction, so an unfinished skip from
                    // the old epoch must not eat the first packets of the new one.
                    skippingToKeyframe = false
                    // A frame held for a backward landing belongs to the timeline the flush ended.
                    held.drop(session)
                    // A picture turned off ended this lane while it was parked, and one turned on
                    // again later gets a lane of its own (#529).
                    if (session.videoDecodeWorker !== worker) return
                    // A picture that gave way to another changed the queue and the decoder while this
                    // lane was parked (#527). A new decoder skips nothing until it is told to.
                    queue = session.videoQueue ?: return
                    val current = session.videoDecoder ?: return
                    if (current !== decoder) {
                        skippingNonReference = false
                        toldSpeed = 1.0
                        session.decoderEmptied()
                        captions = PacketCaptions.forLane(session.videoStream, current)
                    }
                    decoder = current
                    // What a park kept goes on only into the same epoch on the same decoder. The seek
                    // that flushes closes it itself, so this is a guard that should never fire (#1009).
                    if (!session.videoStash.heldFor(epoch, decoder)) session.videoStash.close(session)
                }
                // The kept frame goes out before anything the decoder still holds, and the packet the
                // decoder refused goes in before the next one from the queue (#1009).
                if (!placeStashedFrame(session, worker, video)) continue
                val refused = session.videoStash.takePacket()
                if (refused != null) {
                    sendVideoPacket(session, worker, video, decoder, refused, epoch, held, captions, readCaptions = false)
                    continue
                }
                if (drainFrames(session, worker, decoder, video, epoch, held, captions)) continue
                if (ending && (!queue.isEndOfStream || queue.count > 0)) {
                    // The picture was over only for now and gives packets again (#570). The drained
                    // decoder starts over, on the next keyframe.
                    try {
                        decoder.flush(epoch)
                    } catch (failure: Throwable) {
                        // A cancellation the decoder threw while its lane runs is its failure (#589).
                        throwIfOwnCancellation(failure)
                        throw VideoDecoderRuntimeFailure("flush", failure)
                    }
                    ending = false
                    session.decoderEmptied()
                    session.videoWaitingForKeyframe.value = true
                    // Its captions ended with it, and come back with it.
                    session.videoStream?.let { session.captionQueuesOf(it.index) }?.forEach { it.reopen(epoch) }
                }
                if (session.pictureRests.value && (!queue.isEndOfStream || queue.count > 0)) {
                    // The decoder was left as it was, so it goes on with the next packet, keyframe or not.
                    session.pictureRests.value = false
                    session.videoStream?.let { session.captionQueuesOf(it.index) }?.forEach { it.reopen(epoch) }
                }
                if (queue.isEndOfStream && queue.count == 0) {
                    if (!ending && queue.isOverForNow && session.videoInDecoder == 0) {
                        if (held.isHolding) {
                            handOverHeld(session, worker, video, epoch, held)
                            continue
                        }
                        if (!session.pictureRests.value) {
                            session.pictureRests.value = true
                            session.videoStream?.let { session.captionQueuesOf(it.index) }?.forEach { it.signalEndOfStream(epoch, forNow = true) }
                        }
                        worker.napUntil(WORKER_POLL, queue.dataSignal, video.departure)
                        continue
                    }
                    if (!ending) {
                        // The drain signal travels in band, as a null packet, exactly as libavcodec expects.
                        // The decoder contract lets send refuse while its output side is full, so the signal
                        // is only marked delivered when accepted; a refusal loops back through drainFrames
                        // and retries, otherwise the decoder never drains and end-of-file hangs forever.
                        if (videoDecoderSend(decoder, null)) {
                            ending = true
                            session.decoderWatch.worked()
                        } else {
                            session.decoderWatch.idle(video.queuedFrames > 0 || session.videoInFlight.value > 0)
                            worker.napUntil(handoverRetry(session), video.departure)
                        }
                        continue
                    }
                    // The stream ran out before any frame reached a backward target, so the frame held
                    // for it is the last one there is before it.
                    if (held.isHolding && decoder.isDrained) {
                        handOverHeld(session, worker, video, epoch, held)
                        continue
                    }
                    // Every picture is out, so its captions are too (#236).
                    if (decoder.isDrained) {
                        session.videoStream?.let { session.captionQueuesOf(it.index) }
                            ?.forEach { it.signalEndOfStream(epoch) }
                    } else {
                        session.decoderWatch.idle(video.queuedFrames > 0 || session.videoInFlight.value > 0)
                    }
                    // The last frames still leave the schedule, and each may owe its decoder a release.
                    worker.napUntil(WORKER_POLL, video.departure)
                    continue
                }
                if (session.keepsParkedPicture || session.pictureReadAgain.value) {
                    worker.napUntil(WORKER_POLL, video.departure)
                    continue
                }
                val packet = queue.poll()
                if (packet == null) {
                    // Nothing taken, so nothing can be lost: the wait is bounded and the poll above is what
                    // actually takes a packet.
                    if (!queue.hasNews) worker.napUntil(WORKER_POLL, queue.dataSignal, video.departure)
                    continue
                }
                if (session.videoParked.value) {
                    // Discarded before the decoder, and counted as nothing: this is a decision, not a
                    // shortfall. The container keeps being read, so audio and subtitles are untouched
                    // and nothing has to be reopened when the lane comes back.
                    packet.close()
                    continue
                }
                if (session.videoWaitingForKeyframe.value) {
                    // Just un-parked. The decoder has been starved and the next packet is mid
                    // group-of-pictures, which decodes to nothing usable; wait for a frame it can
                    // start from.
                    if (!packet.isKeyframe) {
                        packet.close()
                        continue
                    }
                    session.videoWaitingForKeyframe.value = false
                    val joinsAtUs = session.pictureJoinsAtUs.getAndSet(Long.MIN_VALUE)
                    // Past the pictures from before it was off, which may still wait to be shown.
                    if (joinsAtUs != Long.MIN_VALUE) session.latePictureTargetUs.value = maxOf(joinsAtUs, session.videoOfferedUs + 1)
                }
                if (skipToKeyframe(session, packet, skippingToKeyframe)) {
                    skippingToKeyframe = true
                    session.droppedVideoBeforeDecode.incrementAndGet()
                    packet.close()
                    continue
                }
                skippingToKeyframe = false
                val skipNonReference = skipNonReferenceBeforeTarget(
                    packetPtsUs = packet.pts?.micros,
                    packetDurationUs = packet.duration?.micros,
                    discardBeforeUs = session.picturesFromUs,
                    landsBeforeTarget = session.landsBeforeTarget.value,
                )
                if (skipNonReference != skippingNonReference) {
                    try {
                        videoDecoderSkip(decoder, skipNonReference)
                    } catch (failure: Throwable) {
                        packet.close()
                        throw failure
                    }
                    skippingNonReference = skipNonReference
                }
                // A trim that follows another clock moves the speed by a hair, which changes no plan.
                val speedNow = video.speed
                if (abs(speedNow - toldSpeed) > toldSpeed * SPEED_WORTH_TELLING) {
                    decoder.setSpeed(speedNow)
                    toldSpeed = speedNow
                }
                sendVideoPacket(session, worker, video, decoder, packet, epoch, held, captions, readCaptions = true)
            }
        } finally {
            // Closed on the worker that owns it, whether the session ends or the lane is torn down.
            held.drop(session)
            session.videoStash.close(session)
        }
    }

    /**
     * Sends [packet] to the decoder, handing over the frames that make room for it. The packet is
     * closed here, unless a park that allows a keep came first: then the session's stash keeps it,
     * because the decoder has not taken it yet (#1009). [readCaptions] is false for a packet that
     * comes back from the stash, whose captions were read on the first try.
     */
    private suspend fun sendVideoPacket(
        session: OpenSession,
        worker: Worker,
        video: VideoPlayback,
        decoder: VideoDecoder,
        packet: io.github.yuroyami.kiteplayer.spi.PlayerPacket,
        epoch: Generation,
        held: HeldLanding,
        captions: PacketCaptions?,
        readCaptions: Boolean,
    ) {
        var kept = false
        try {
            if (readCaptions) captions?.read(packet, epoch)
            while (!videoDecoderSend(decoder, packet).also { taken ->
                    if (taken) {
                        session.decoderWatch.worked()
                        session.decoderTook(packet.pts?.micros)
                    }
                }) {
                // False means the decoder did NOT take this packet. A synchronous codec usually
                // has output immediately, but Android's asynchronous internals can transiently
                // expose neither an input slot nor an output frame. Retry in bounded steps so
                // that ordinary readiness is not fatal and a seek can still park this worker.
                val frame = timedVideoReceive(session, decoder)
                if (frame != null) {
                    session.decodedVideoFrames.incrementAndGet()
                    session.videoInFlight.incrementAndGet()
                    if (handOver(session, worker, video, decoder, frame, epoch, held, captions)) continue
                } else if (!worker.quiesceRequested) {
                    session.decoderWatch.idle(video.queuedFrames > 0 || session.videoInFlight.value > 0)
                    worker.napUntil(handoverRetry(session), video.departure)
                    continue
                }
                if (worker.keepRequested) {
                    session.videoStash.keepPacket(packet, epoch, decoder)
                    kept = true
                }
                break
            }
        } finally {
            if (!kept) packet.close()
        }
    }

    /**
     * Hands the frame the stash kept across a park to the schedule, resuming [handOver] where it gave
     * up, so its captions, its landing record and its discard steps do not run again (#1009). False
     * when quiescence came first: the frame then stays in the stash, or the stash closes when the park
     * allows no keep. Until the offer succeeds the stash owns the frame, so a cancellation leaves it
     * to the lane's final close.
     */
    private suspend fun placeStashedFrame(session: OpenSession, worker: Worker, video: VideoPlayback): Boolean {
        val stash = session.videoStash
        val frame = stash.frame ?: return true
        if (submitToSchedule(worker, video, frame)) {
            stash.frameTaken(session)
            return true
        }
        if (!worker.keepRequested) stash.close(session)
        return false
    }

    /** The pre-decode drop rule, with this session's numbers. See [skipVideoPacketBeforeDecode]. */
    private fun skipToKeyframe(
        session: OpenSession,
        packet: io.github.yuroyami.kiteplayer.spi.PlayerPacket,
        skipping: Boolean,
    ): Boolean = !session.preloading.value && skipVideoPacketBeforeDecode(
        policy = config.frameDrop,
        isKeyframe = packet.isKeyframe,
        packetPtsUs = packet.pts?.micros,
        positionUs = host.positionUs,
        discardBeforeUs = session.picturesFromUs,
        alreadySkipping = skipping,
        lateThresholdUs = LATE_BEFORE_DECODE_US,
    )

    /** Pulls whatever the decoder has ready. True when something came out. */
    private suspend fun drainFrames(
        session: OpenSession,
        worker: Worker,
        decoder: VideoDecoder,
        video: VideoPlayback,
        epoch: Generation,
        held: HeldLanding,
        captions: PacketCaptions?,
    ): Boolean {
        val frame = timedVideoReceive(session, decoder) ?: return false
        session.decodedVideoFrames.incrementAndGet()
        session.videoInFlight.incrementAndGet()
        handOver(session, worker, video, decoder, frame, epoch, held, captions)
        return true
    }

    private suspend fun videoDecoderSend(
        decoder: VideoDecoder,
        packet: io.github.yuroyami.kiteplayer.spi.PlayerPacket?,
    ): Boolean = try {
        decoder.send(packet)
    } catch (failure: Throwable) {
        // A cancellation the decoder threw while its lane runs is its failure (#589).
        throwIfOwnCancellation(failure)
        throw VideoDecoderRuntimeFailure("send", failure)
    }

    private fun videoDecoderSkip(decoder: VideoDecoder, skip: Boolean) = try {
        decoder.skipNonReferenceFrames(skip)
    } catch (failure: Throwable) {
        // Not a suspending call, so a cancellation out of it is never the lane's own (#589).
        throw VideoDecoderRuntimeFailure("skip", failure)
    }

    /** [videoDecoderReceive], timed: a frame that came out is one sample of decode time. */
    private suspend fun timedVideoReceive(session: OpenSession, decoder: VideoDecoder): VideoFrame? {
        val startedNanos = clock.nanos()
        val frame = videoDecoderReceive(decoder)
        if (frame != null) {
            session.decoderGave(frame)
            session.decoderWatch.worked()
            noteUnfittedCrop(session, frame)
            val endedNanos = clock.nanos()
            session.decodeTimes.add(endedNanos - startedNanos)
            if (KiteTrace.perFrame) {
                KiteTrace.span("video", "decode", startedNanos, endedNanos, mapOf("pts" to frame.pts.micros.toString()))
            }
        }
        return frame
    }

    /**
     * Warns once per session when the video stream's crop leaves nothing of a decoded picture.
     * Every decoder drops such a crop rather than hand it on, and only here are the stream's crop
     * and the frame's size side by side, so this one place speaks for every decoder (#497).
     */
    private fun noteUnfittedCrop(session: OpenSession, frame: VideoFrame) {
        val stream = session.videoStream ?: return
        val crop = stream.crop?.takeUnless { it.isEmpty } ?: return
        val size = frame.size
        if (crop.fits(size.width, size.height) || !session.cropIgnoredWarned.compareAndSet(false, true)) return
        host.warn(
            PlaybackWarning.CropIgnored(
                stream.index,
                "top ${crop.top}, bottom ${crop.bottom}, left ${crop.left} and right ${crop.right} " +
                    "leave nothing of a ${size.width}x${size.height} picture",
            ),
        )
    }

    private suspend fun videoDecoderReceive(decoder: VideoDecoder): VideoFrame? = try {
        decoder.receive()
    } catch (failure: Throwable) {
        // A cancellation the decoder threw while its lane runs is its failure (#589).
        throwIfOwnCancellation(failure)
        throw VideoDecoderRuntimeFailure("receive", failure)
    }

    /**
     * Queues [bytes], the captions of the picture shown at [pts], as packets of the caption tracks
     * inside the picture: CC1 (#236), CC2 to CC4 (#892) and each CEA-708 service (#678). Video lane.
     */
    private fun takeCaptions(session: OpenSession, bytes: ByteArray, pts: Pts, epoch: Generation) {
        if (bytes.isEmpty()) return
        val video = session.videoStream ?: return
        // CC1 reads the whole of the bytes, as FFmpeg's caption decoder takes them, unless they hold
        // CEA-708 alone, which would make it a track that never shows anything (#678). The empty pairs
        // of a program without captions make no track either (#1348).
        if (carriesCea608(bytes)) session.captionChannels = session.captionChannels or (1 shl 1)
        if (session.captionChannels and (1 shl 1) != 0 && !onlyCea708(bytes)) offerCaptions(session, session.captionTrack(video, digital = false, 1), bytes, pts, epoch)
        // CC2, CC3 and CC4 each read the whole of the bytes too, from the first code of their channel.
        session.captionChannels = session.captionChannels or cea608Channels(bytes)
        for (channel in 2..4) {
            if (session.captionChannels and (1 shl channel) != 0) offerCaptions(session, session.captionTrack(video, digital = false, channel), bytes, pts, epoch)
        }
        // Each CEA-708 service is a track of its own, from the packets this picture completed.
        for ((service, data) in session.captionServices.read(bytes, epoch)) {
            offerCaptions(session, session.captionTrack(video, digital = true, service), data, pts, epoch)
            session.captionServiceTicks[service] = pts.micros
        }
    }

    /**
     * Gives each CEA-708 service the stream has carried an empty packet at [pts] when it has had
     * none for [CAPTION_SERVICE_TICK_US], so that a reader holding commands behind a Delay runs
     * them when the delay ends. The reader looks at the time only when a packet reaches it, and
     * the engine hands a service a packet only for its own bytes, so a delay with nothing after it
     * held its window back for as long as the service stayed quiet (#880). A tenth of a second is
     * the unit a Delay counts in. A seek back moves the time before the last tick, which ticks at
     * once. Video lane.
     */
    private fun tickCaptionServices(session: OpenSession, pts: Pts, epoch: Generation) {
        if (session.captionServiceTicks.isEmpty()) return
        val video = session.videoStream ?: return
        for (entry in session.captionServiceTicks.entries) {
            val last = entry.value
            if (pts.micros >= last && pts.micros - last < CAPTION_SERVICE_TICK_US) continue
            offerCaptions(session, session.captionTrack(video, digital = true, entry.key), EMPTY_CAPTION_BYTES, pts, epoch)
            entry.setValue(pts.micros)
        }
    }

    /**
     * Queues [bytes] as a packet of [stream], a caption track inside the picture. The first packet
     * makes the track's cache here, so no caption waits for the actor, and asks the actor to list
     * the track. Video lane.
     */
    private fun offerCaptions(session: OpenSession, stream: PlayerStreamInfo, bytes: ByteArray, pts: Pts, epoch: Generation) {
        val index = stream.index
        val queue = session.subtitleQueues[index] ?: run {
            val made = PacketQueue(index, config.buffer.softTarget.inWholeMicroseconds).also { it.flushTo(epoch) }
            if (session.addCaptionQueue(made)) {
                host.onActor { host.adoptCaptions(session, stream) }
                made
            } else {
                session.subtitleQueues.getValue(index)
            }
        }
        queue.offer(CaptionPacket(index, pts, bytes), epoch)
    }

    /**
     * Hands a frame to the schedule, giving it up when the actor asks for quiescence.
     *
     * The queue is deliberately small and the handover suspends while it is full, which is the
     * backpressure that stops the decoder from running ahead of the display and from holding a hardware
     * pool's every buffer. Waiting for ever is not an option though: a seek has to be able to park this
     * worker, so the wait is retried in bounded steps and abandoned when quiescence is asked for. A
     * frame abandoned that way belongs to an epoch that is about to be flushed anyway, and this function
     * is its only owner, so it closes it. A park that allows a keep is the exception: the frame the
     * schedule did not take goes to the session's stash instead, for [placeStashedFrame] (#1009).
     */
    private suspend fun handOver(
        session: OpenSession,
        worker: Worker,
        video: VideoPlayback,
        decoder: VideoDecoder,
        frame: VideoFrame,
        epoch: Generation,
        held: HeldLanding,
        /** The captions read from the packets, for a decoder whose pictures may carry none (#611). */
        captions: PacketCaptions? = null,
    ): Boolean {
        var ownsFrame = true
        try {
            if (frame.generation != epoch) return true
            // Every picture of the epoch gives its captions, those before a precise seek's target
            // too, because a caption is built over the pictures before the one that shows it (#236).
            val own = frame.closedCaptions
            own?.let { takeCaptions(session, it, frame.pts, epoch) }
            captions?.picture(frame.pts.micros, epoch, own) { ptsUs, bytes -> takeCaptions(session, bytes, Pts(ptsUs), epoch) }
            tickCaptionServices(session, frame.pts, epoch)
            // Recorded before the discard, because this is where the seek actually landed and that is what
            // the overshoot ladder has to judge. A precise seek that landed correctly still throws away up to
            // a whole group of pictures, so judging the landing by the first frame that survived the discard
            // would call every correct precise seek an overshoot.
            session.firstDecodedVideo.record(epoch, frame.pts)
            session.landingArrived.trySend(Unit)
            val latePictureTarget = session.latePictureTargetUs.value
            val targetUs = session.picturesFromUs
            if (frame.pts.micros < targetUs) {
                session.pictureArrived.value = true
                // A backward step lands on the last frame before its target, so the newest frame
                // below it is kept in place of the one before instead of being thrown away. An exact
                // seek keeps it too, for a target inside a picture that stays on screen (#1126).
                // Never one from before the item, so a step back at its first picture has nothing to show (#456).
                if (frame.pts.micros >= host.itemFloorUs(session)) {
                    held.replace(frame, session, landsAtUs = if (session.landsBeforeTarget.value) null else targetUs)
                    ownsFrame = false
                    // One that says it lasts past the target needs no picture after it to prove it.
                    val untilUs = frame.pts.micros + (frame.duration?.micros ?: 0L)
                    if (held.landsAtUs != null && untilUs > targetUs + KEPT_PICTURE_GAP_US) {
                        session.latePictureTargetUs.compareAndSet(latePictureTarget, Long.MIN_VALUE)
                        return handOverHeld(session, worker, video, epoch, held)
                    }
                }
                return true
            }
            // The picture before the target is the one to show only when the target lies well inside
            // it. At a film's rate the first one at or after the target is the closest there is.
            held.landsAtUs?.let { if (frame.pts.micros - it <= KEPT_PICTURE_GAP_US) held.drop(session) }
            session.latePictureTargetUs.compareAndSet(latePictureTarget, Long.MIN_VALUE)
            // A picture taken in place starts at the position, from the keyframe before it (#527).
            val switchDiscard = session.pictureSwitchDiscardBeforeUs.value
            if (switchDiscard != Long.MIN_VALUE) {
                if (frame.pts.micros < switchDiscard) return true
                session.pictureSwitchDiscardBeforeUs.compareAndSet(switchDiscard, Long.MIN_VALUE)
            }
            // The first frame at or after the target: a held frame is the landing and goes out first,
            // and this one waits behind it at the head of the queue, or for the end of the pass.
            if (!handOverHeld(session, worker, video, epoch, held)) return false
            // A picture at or after the A-B loop's end belongs to the pass after B, and waits here
            // while the end stands, so the pass that plays never shows it (#467).
            if (!awaitPassEnd(session, worker, frame)) return false
            // A picture at or past the item's clip end is never shown (#456), unless the next item
            // joins on these reads.
            if (frame.pts.micros >= host.pictureEndUs(session, frame.pts.micros)) return true
            if (offerToSchedule(session, worker, video, frame, epoch)) {
                ownsFrame = false
                session.pictureArrived.value = true
                return true
            }
            // Everything before this point ran once, and placeStashedFrame resumes from here.
            if (worker.keepRequested) {
                session.videoStash.keepFrame(frame, epoch, decoder, session)
                ownsFrame = false
            }
            return false
        } finally {
            if (ownsFrame) frame.close()
            session.videoInFlight.decrementAndGet()
        }
    }

    /**
     * Waits while [frame] is at or after this pass's end (#467). The end is read before the park
     * request, because the actor lifts it before it asks for one, so a lifted end lets the frame
     * through. False when quiescence came first; the caller then closes the frame.
     */
    private suspend fun awaitPassEnd(session: OpenSession, worker: Worker, frame: VideoFrame): Boolean {
        while (true) {
            val end = session.passEnd.value ?: return true
            if (frame.pts.micros < end.us) return true
            // A silent pass has no feeder to say it reached B, and the first picture at B says
            // that every picture before it is with the schedule (#524).
            if (session.audioLane == null) end.reached.value = true
            if (worker.quiesceRequested) return false
            worker.nap(HANDOFF_POLL)
        }
    }

    /** Hands the frame kept from before the target to the schedule. False when quiescence came first. */
    private suspend fun handOverHeld(
        session: OpenSession,
        worker: Worker,
        video: VideoPlayback,
        epoch: Generation,
        held: HeldLanding,
    ): Boolean {
        val landsAtUs = held.landsAtUs
        val landing = held.take() ?: return true
        var ownsLanding = true
        try {
            // Its slot began before the target, so the schedule and the position start inside it (#1126).
            if (landsAtUs != null) video.landInside(landsAtUs)
            if (!offerToSchedule(session, worker, video, landing, epoch, landsAtUs)) return false
            ownsLanding = false
            session.pictureArrived.value = true
            return true
        } finally {
            if (ownsLanding) landing.close()
            // Held frames stay counted in flight, so end of stream cannot be declared under one.
            session.videoInFlight.decrementAndGet()
        }
    }

    /**
     * Records [frame] as the landing when it is the epoch's first, then offers it to the schedule
     * until it is taken. False when quiescence was asked for first, and the caller still owns the
     * frame then.
     */
    private suspend fun offerToSchedule(
        session: OpenSession,
        worker: Worker,
        video: VideoPlayback,
        frame: VideoFrame,
        epoch: Generation,
        /** The time the seek lands at when it lies inside [frame], or null for the frame's own. */
        landsAtUs: Long? = null,
    ): Boolean {
        session.firstVideo.record(epoch, landsAtUs?.let(::Pts) ?: frame.pts)
        session.landingArrived.trySend(Unit)
        session.videoOfferedUs = frame.pts.micros
        return submitToSchedule(worker, video, frame)
    }

    /** The offer loop of [offerToSchedule], without the landing record. False when quiescence came first. */
    private suspend fun submitToSchedule(worker: Worker, video: VideoPlayback, frame: VideoFrame): Boolean {
        while (true) {
            // The offer itself is atomic. Until it succeeds the caller still owns the frame, so
            // cancellation during the bounded retry closes it in the caller's finally instead of
            // orphaning a hardware output slot.
            if (video.trySubmit(frame)) return true
            if (worker.quiesceRequested) return false
            // Woken by the frame that frees the slot, so the release that frame queued is served
            // on the next decoder call instead of at the end of a poll (#139). Every path that
            // takes a frame out signals that departure, so the bound is the ordinary poll: a
            // shorter one only woke the worker to find the queue still full (#245).
            worker.napUntil(WORKER_POLL, video.departure)
        }
    }

    /**
     * The bound on the decoder's retry when it takes no packet and gives no frame. An asynchronous
     * decoder signals nothing when it becomes ready, so a playing schedule polls it often. A paused
     * schedule takes no frame, so nothing frees the decoder's output, and the ordinary poll is
     * enough: a departure or a quiesce request still ends the wait at once (#245).
     */
    private fun handoverRetry(session: OpenSession): Duration =
        if (session.schedulerMode.value == SCHEDULER_IDLE) WORKER_POLL else HANDOVER_RETRY

    /**
     * The frame a backward landing holds: the newest one decoded below the target so far.
     *
     * Only the video decode worker touches it, and every frame it has not handed over is its own,
     * so this frame is closed or handed over on that worker and nowhere else. It stays counted in
     * the session's frames in flight while it is held. An exact seek keeps one too, for a target
     * that lies inside a picture which stays on screen (#1126).
     */
    private class HeldLanding {
        private var frame: VideoFrame? = null

        val isHolding: Boolean get() = frame != null

        /** The target of the exact seek the frame was kept for, or null for a backward step's (#1126). */
        var landsAtUs: Long? = null
            private set

        /** Keeps [next] in place of the frame held so far, which is closed. */
        fun replace(next: VideoFrame, session: OpenSession, landsAtUs: Long?) {
            drop(session)
            session.videoInFlight.incrementAndGet()
            frame = next
            this.landsAtUs = landsAtUs
        }

        /** Gives the held frame up to the caller, which hands it over or closes it and uncounts it. */
        fun take(): VideoFrame? = frame.also {
            frame = null
            landsAtUs = null
        }

        fun drop(session: OpenSession) {
            frame?.let {
                it.close()
                session.videoInFlight.decrementAndGet()
            }
            frame = null
            landsAtUs = null
        }
    }

    suspend fun runAudioDecode(session: OpenSession, worker: Worker) {
        var epoch = worker.epoch
        var restarts = -1
        var lane: AudioLane? = null
        var ending = false
        // The decoder threw, and takes nothing more until the actor has replaced it (#1139).
        var broken = false
        // What a park interrupted, kept for the release that follows it (#592). A park that does not
        // flush, the output reopen and the resume of a live sender that could not hold its pause,
        // used to close the buffer in hand and the packet the decoder had not taken yet, and the
        // sound skipped them. They go on only on the same epoch and the same lane.
        var heldBuffer: AudioBuffer? = null
        var heldPacket: io.github.yuroyami.kiteplayer.spi.PlayerPacket? = null
        var heldPacketEpoch: Generation? = null
        var heldFor: AudioLane? = null
        // The flushes of the decoder this lane has seen. What it kept is void after another one.
        var flushes = session.soundFlushes.value
        // A decoder with a worker of its own may refuse a packet and have nothing to give yet (#1275).
        val watch = DecoderWatch(config.buffer.decoderTimeout, clock)
        // What this decoder was last told of the stream's own compression (#1820).
        var toldDecoder: AudioDecoder? = null
        var toldStrength = 1f
        var toldNight = false
        suspend fun waitForDecoder() {
            check(!watch.hangs()) { "it took no packet and gave no sound for ${config.buffer.decoderTimeout}" }
            worker.nap(HANDOFF_POLL)
        }
        val keep: (AudioBuffer) -> Unit = { buffer ->
            heldBuffer?.close()
            heldBuffer = buffer
            heldFor = lane
        }
        try {
            while (true) {
                worker.checkpoint()
                if (worker.releases != restarts) {
                    restarts = worker.releases
                    epoch = worker.epoch
                    lane = session.audioLane
                    ending = false
                    broken = false
                    watch.worked()
                    val flushed = flushes != session.soundFlushes.value
                    flushes = session.soundFlushes.value
                    if (flushed || heldFor !== lane || heldBuffer?.let { it.generation != epoch } == true || (heldPacket != null && heldPacketEpoch != epoch)) {
                        heldBuffer?.close()
                        heldPacket?.close()
                        heldBuffer = null
                        heldPacket = null
                    }
                }
                val active = lane
                if (active == null) {
                    worker.nap(WORKER_POLL)
                    continue
                }
                val queue = active.queue
                val decoder = active.decoder
                // Its units cannot be read, and the packets wait for the decoder that takes its place (#1178).
                if ((decoder as? PassthroughDecoder)?.unreadable == true) {
                    worker.nap(WORKER_POLL)
                    continue
                }
                if (broken) {
                    worker.nap(WORKER_POLL)
                    continue
                }
                try {
                    heldBuffer?.let { pending ->
                        heldBuffer = null
                        if (!offerBuffer(session, worker, pending, epoch, keep)) continue
                    }
                    if (heldPacket == null && passBuffer(session, worker, decoder, epoch, keep)) {
                        watch.worked()
                        continue
                    }
                    // A drained decoder takes nothing more. A sound that was over only for now and gives
                    // packets again gets a new decoder from the actor, and this lane then starts over (#570).
                    if (ending) {
                        worker.nap(WORKER_POLL)
                        continue
                    }
                    // The packet the decoder refused goes in before the drain signal, or the end never comes.
                    if (heldPacket == null && queue.isEndOfStream && queue.count == 0) {
                        // Same rule as the video worker: the drain signal counts only when accepted.
                        if (decoder.send(null)) {
                            ending = true
                        } else if (passBuffer(session, worker, decoder, epoch, keep)) {
                            watch.worked()
                        } else {
                            waitForDecoder()
                        }
                        continue
                    }
                    val packet = heldPacket?.also { heldPacket = null } ?: queue.poll()
                    if (packet == null) {
                        if (!queue.hasNews) worker.napUntil(WORKER_POLL, queue.dataSignal)
                        continue
                    }
                    var kept = false
                    var refused = false
                    try {
                        val strength = config.audio.dolbyCompression
                        val night = session.audio?.nightMode == true
                        if (decoder !== toldDecoder || strength != toldStrength || night != toldNight) {
                            decoder.setDynamicRange(strength, night)
                            toldDecoder = decoder
                            toldStrength = strength
                            toldNight = night
                        }
                        while (!decoder.send(packet)) {
                            val buffer = decoder.receive()
                            if (buffer != null) watch.worked()
                            refused = buffer == null
                            if (buffer == null || !offerBuffer(session, worker, buffer, epoch, keep)) {
                                // The decoder has not taken the packet yet, so it is sent again, after
                                // the release when the worker parks.
                                kept = true
                                heldPacket = packet
                                heldPacketEpoch = epoch
                                heldFor = lane
                                break
                            }
                        }
                    } finally {
                        if (!kept) packet.close()
                    }
                    if (refused) waitForDecoder() else if (!kept) watch.worked()
                } catch (failure: Throwable) {
                    throwIfOwnCancellation(failure)
                    // The next item is not heard yet, so its failure drops the preload.
                    if (session.preloading.value) throw failure
                    broken = true
                    session.brokenSound.value = BrokenSound(active, failure)
                    host.finished(WorkerOutcome(session.token, SOUND_DECODER, failure))
                }
            }
        } finally {
            heldBuffer?.close()
            heldPacket?.close()
        }
    }

    private suspend fun passBuffer(
        session: OpenSession,
        worker: Worker,
        decoder: AudioDecoder,
        epoch: Generation,
        keep: ((AudioBuffer) -> Unit)? = null,
    ): Boolean {
        val buffer = decoder.receive() ?: return false
        offerBuffer(session, worker, buffer, epoch, keep)
        return true
    }

    /**
     * Hands [buffer] to the feed. False when a park request ended the wait: the buffer then goes to
     * [keep], for the release to hand on, or is closed when there is no [keep].
     */
    private suspend fun offerBuffer(
        session: OpenSession,
        worker: Worker,
        buffer: AudioBuffer,
        epoch: Generation,
        keep: ((AudioBuffer) -> Unit)? = null,
    ): Boolean {
        var ownsBuffer = true
        try {
            if (buffer.generation != epoch) return true
            // Audio is trimmed to the target too, and for the same reason video is. A precise seek that
            // starts its sound at the keyframe plays up to a whole group of pictures of audio from before the
            // position that was asked for, which is the one part of a seek a listener hears immediately.
            // Whole buffers only: the one that straddles the target is kept, which is at most one buffer of
            // imprecision against a sample-exact trim that needs a filter this build does not have.
            val bufferEndUs = buffer.pts.micros + buffer.format.durationOf(buffer.frameCount).micros
            val discardBefore = maxOf(
                session.discardBeforeUs.value,
                session.audioSwitchDiscardBeforeUs.value,
            )
            if (bufferEndUs <= discardBefore) return true
            // Counted BEFORE the offer, not inside it: the feeder lowers this the moment it is done
            // with a buffer, and a count raised after a successful handoff could be lowered before
            // it was ever raised. An abandoned offer puts it back below.
            session.audioInFlight.incrementAndGet()
            while (true) {
                if (worker.quiesceRequested) {
                    session.audioInFlight.decrementAndGet()
                    if (keep != null) {
                        ownsBuffer = false
                        keep(buffer)
                    }
                    return false
                }
                // A select rather than a cancelled send, for the same reason the actor uses one: a send
                // cancelled at the wrong instant can leave a buffer neither queued nor owned by anyone.
                // Not cancellable: a select cancelled at the wrong instant may have queued the buffer
                // and still thrown, and the finally below then closed a buffer the feeder would
                // read (#715). The wait ends within one poll anyway, and a cancellation is met at
                // the next suspension.
                // The clause takes the ownership away itself, because withContext still throws on
                // its way out when the lane was cancelled meanwhile, and drops its result.
                val sent = withContext(NonCancellable) {
                    select<Boolean> {
                        session.decodedAudio.onSend(buffer) {
                            ownsBuffer = false
                            true
                        }
                        // The quiesce request ends the wait like a timeout does: the caller loops and
                        // reads its own flags, which is what a bare timeout made it wait to do.
                        worker.onWake { false }
                        onTimeout(worker.paced(WORKER_POLL)) { false }
                    }
                }
                if (sent) {
                    ownsBuffer = false
                    return true
                }
            }
        } finally {
            if (ownsBuffer) buffer.close()
        }
    }

    /**
     * The picture [epoch] starts on, for a sound that may start after it (#526), or null when the
     * session shows no moving picture, as with none, one turned off, cover art or a sparse stream,
     * whose sound carries the timeline, or when its picture has not come within [LANDING_GRACE]. The decoder that
     * records it never waits on this worker, and a quiesce ends the wait at once.
     */
    private suspend fun pictureStartUs(session: OpenSession, worker: Worker, epoch: Generation): Long? {
        val picture = session.videoStream
        if (session.video == null || picture == null || picture.isCoverArt || picture.isSparse) return null
        if (session.videoParked.value) return null
        // A preload takes the ring with its first picture decoded, and never waits, because the
        // ring runs dry meanwhile (#1162).
        if (session.preloading.value) return session.firstVideo.of(epoch)?.micros
        val deadline = clock.nanos() + LANDING_GRACE.inWholeNanoseconds
        while (true) {
            session.firstVideo.of(epoch)?.let { return it.micros }
            if (worker.quiesceRequested || clock.nanos() >= deadline) return null
            worker.nap(HANDOFF_POLL)
        }
    }

    /**
     * Writes silence from [fromUs] to [untilUs] ahead of a sound that starts after where playing
     * starts (#526), so the clock runs from the picture rather than jumping to the first sample, and
     * the picture before the sound shows. mpv and VLC play such a file the same way. Written in
     * slices through the same door as decoded sound, so the conversion and the clock see one
     * stream, and the taps hear the silence too. False when a quiesce abandoned it part way.
     */
    private suspend fun feedSilence(
        session: OpenSession,
        worker: Worker,
        audio: AudioPlayback,
        fromUs: Long,
        untilUs: Long,
        format: AudioFormat,
        epoch: Generation,
    ): Boolean {
        val totalFrames = (untilUs - fromUs) * format.sampleRate / 1_000_000L
        if (totalFrames <= 0) return true
        val slice = (format.sampleRate / 10).coerceAtLeast(1)
        val silence = FloatArray(slice * format.channels)
        session.firstAudio.record(epoch, Pts(fromUs))
        session.landingArrived.trySend(Unit)
        var written = 0L
        while (written < totalFrames) {
            if (worker.quiesceRequested) return false
            val frames = minOf(slice.toLong(), totalFrames - written).toInt()
            val pts = Pts(fromUs + written * 1_000_000L / format.sampleRate)
            host.deliverToTaps(Generation(session.audioGeneration.value), pts, silence, frames, format)
            audio.submitDecoded(pts, silence, frames, format, { worker.quiesceRequested }, idle = worker::nap)
            written += frames
        }
        return !worker.quiesceRequested
    }

    /**
     * Turns decoded buffers into what the device took, and hands them to the ring.
     *
     * The ring's single producer is this worker, which is why the conversion stage lives on it too. The
     * handover is bounded for the same reason the video one is: while the device is paused the ring
     * stays full, and a feeder that waited for ever inside it could never be parked for a seek. What is
     * abandoned is audio from an epoch the seek is about to flush.
     */
    suspend fun runAudioFeed(session: OpenSession, worker: Worker) {
        val interleaver = Interleaver()
        var epoch = worker.epoch
        var restarts = worker.releases
        // How far this epoch's sound is written, which decides whether an A-B loop's end came in
        // time to be taken (#467).
        var fedUntilUs = Long.MIN_VALUE
        // The format of the last decoded sound, which silence after it is written in (#1162).
        var fedFormat: AudioFormat? = null
        // True once that silence has begun, so its last step is written too.
        var padding = false
        // The buffer that reaches past a taken pass end, kept unwritten from the end on.
        var held: AudioBuffer? = null
        var heldAt: PassEnd? = null
        // After a crossfade gave this item the ring: the buffers the mix was in, the frames of the
        // first already heard, and the rest of a fade-in that the item before ended short of (#434).
        val rest = session.fadeInRest
        session.fadeInRest = null
        val carried = ArrayDeque(rest?.buffers.orEmpty())
        var carriedSkip = rest?.skipFrames ?: 0
        var fadeInDone = rest?.done ?: 0L
        var fadeInFrames = rest?.frames ?: 0L
        try {
            while (true) {
                // Every park comes before the ring is cleared, by a seek or a track change, or before
                // the next pass follows the end, so the kept buffer is never written after one. It
                // goes now, as the decoded buffers waiting in the channel go.
                if (worker.quiesceRequested) {
                    held?.let { kept ->
                        held = null
                        heldAt = null
                        kept.close()
                        session.audioInFlight.decrementAndGet()
                    }
                }
                worker.checkpoint()
                if (worker.releases != restarts) {
                    restarts = worker.releases
                    if (worker.epoch != epoch) {
                        fedUntilUs = Long.MIN_VALUE
                        // A seek leaves a fade-in behind with the sound it was for.
                        fadeInDone = fadeInFrames
                    }
                    epoch = worker.epoch
                }
                val waiting = held
                var resumeFromUs = Long.MIN_VALUE
                var skipFrames = 0
                val pickedUp = carried.removeFirstOrNull()
                val buffer = if (pickedUp != null) {
                    skipFrames = carriedSkip
                    carriedSkip = 0
                    pickedUp
                } else if (waiting != null) {
                    val end = heldAt ?: error("a held buffer has its end")
                    // Kept while the end stands: the next pass takes the ring from here, or the
                    // end is lifted and this pass carries on from it. A quiesce ends the nap, and
                    // the buffer goes at the top of the loop.
                    if (session.passEnd.value === end) {
                        worker.nap(HANDOFF_POLL)
                        continue
                    }
                    held = null
                    heldAt = null
                    resumeFromUs = end.us
                    if (end.stops) {
                        session.audio?.goOnFromStop()
                        fadeInDone = 0L
                        fadeInFrames = waiting.format.sampleRate * STOP_FADE_US / 1_000_000L
                    }
                    waiting
                } else {
                    // Not cancellable, for the same reason as the decoder's send: a cancelled select
                    // may have taken the buffer and still thrown, and the buffer then had no owner
                    // and held audioInFlight up for ever (#715).
                    // The clause records the buffer, because withContext still throws on its way out
                    // when the lane was cancelled meanwhile, and drops its result: the buffer is then
                    // closed and uncounted here.
                    var received: AudioBuffer? = null
                    try {
                        withContext(NonCancellable) {
                            select<AudioBuffer?> {
                                session.decodedAudio.onReceive { taken -> taken.also { received = it } }
                                worker.onWake { null }
                                onTimeout(worker.paced(WORKER_POLL)) { null }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        received?.let { lost ->
                            lost.close()
                            session.audioInFlight.decrementAndGet()
                        }
                        throw cancelled
                    }
                }
                if (buffer == null) {
                    // Nothing waiting. If the session has said the stream is over and the handoff is
                    // provably empty, push the DSP tail into the ring and answer. This worker owns the
                    // pipeline, so it is the only place that may.
                    val audio = session.audio
                    // The picture outlasts the sound, and the next item follows the picture (#1162).
                    val padTo = session.padSoundToUs.value
                    if (padTo == Long.MIN_VALUE) padding = false
                    if (padTo != Long.MIN_VALUE && session.audioInFlight.value == 0) {
                        val format = fedFormat
                        // A shorter difference is how files are cut, but one that began is filled to its end.
                        val least = if (padding) 0L else JOIN_SILENCE_MIN_US
                        if (audio == null || format == null || fedUntilUs == Long.MIN_VALUE || padTo - fedUntilUs <= least) {
                            session.soundPaddedToUs.value = padTo
                        } else {
                            padding = true
                            // In steps, so that a park in between costs one step and not the whole.
                            val until = minOf(padTo, fedUntilUs + JOIN_SILENCE_MIN_US)
                            if (feedSilence(session, worker, audio, fedUntilUs, until, format, epoch)) fedUntilUs = until
                            continue
                        }
                    }
                    if (session.audioLane != null && audio != null && session.audioEosRequested.value &&
                        !session.audioTailFlushed.value &&
                        session.audioInFlight.value == 0
                    ) {
                        audio.finishDecoded({ worker.quiesceRequested }, worker::nap)
                        // Only after the tail is in the ring, so the terminal state cannot read this
                        // as done while a quiesce abandoned the submit half way.
                        if (!worker.quiesceRequested) session.audioTailFlushed.value = true
                    }
                    continue
                }
                var keep = false
                try {
                    if (buffer.generation != epoch) continue
                    val audio = session.audio ?: continue
                    // A unit passing through to a receiver is kept or dropped whole: a cut unit is
                    // noise to the receiver. No mix, no taps and no fade reach it (#180).
                    if (buffer is EncodedAudioBuffer) {
                        // Read before the output changed to one that takes decoded sound (#1148).
                        if (audio.passthroughOpened == null) continue
                        val endUs = buffer.pts.micros + buffer.format.durationOf(buffer.frameCount).micros
                        val switchDiscard = session.audioSwitchDiscardBeforeUs.value
                        val discardBefore = maxOf(session.discardBeforeUs.value, session.otherSoundFromUs, maxOf(switchDiscard, resumeFromUs))
                        if (discardBefore != Long.MIN_VALUE && endUs <= discardBefore) continue
                        val clipEndUs = host.soundEndUs(session, endUs)
                        if (clipEndUs != NO_CLIP_END && buffer.pts.micros >= clipEndUs) continue
                        session.firstAudio.record(epoch, buffer.pts)
                        session.landingArrived.trySend(Unit)
                        if (audio.submitEncoded(buffer.pts, buffer.bytes, buffer.frameCount, { worker.quiesceRequested }, worker::nap)) {
                            fedUntilUs = maxOf(fedUntilUs, endUs)
                        }
                        // Also the limit of a seek that the actor handed on while this buffer, which it cut, was on its way.
                        if (discardBefore != Long.MIN_VALUE) {
                            session.audioSwitchDiscardBeforeUs.compareAndSet(discardBefore, Long.MIN_VALUE)
                        }
                        if (switchDiscard != Long.MIN_VALUE) {
                            session.audioSwitchDiscardBeforeUs.compareAndSet(switchDiscard, Long.MIN_VALUE)
                        }
                        continue
                    }
                    // Decoded before the output changed to one that takes compressed units (#1148).
                    if (audio.passthroughOpened != null) continue
                    // Read before the landing below is signalled. The actor ends the seek and clears the
                    // boundary as soon as it sees the landing, and a trim that read it afterwards kept
                    // the samples before the target (#292).
                    val switchDiscard = session.audioSwitchDiscardBeforeUs.value
                    // A buffer kept at a pass end that was lifted resumes where its written half ended.
                    val discardBefore = maxOf(session.discardBeforeUs.value, session.otherSoundFromUs, maxOf(switchDiscard, resumeFromUs))
                    // Where the sound must start when it starts later than this buffer says: at the
                    // switch point after an in-place change, or at the picture the epoch starts on,
                    // so the clock starts with the picture (#526).
                    if (resumeFromUs == Long.MIN_VALUE && (switchDiscard != Long.MIN_VALUE || fedUntilUs == Long.MIN_VALUE)) {
                        val from = if (switchDiscard != Long.MIN_VALUE) switchDiscard else pictureStartUs(session, worker, epoch)
                        if (worker.quiesceRequested) continue
                        // A join leaves out a start of a few pictures, which a pause between two
                        // songs would be heard for.
                        val least = if (session.preloading.value && switchDiscard == Long.MIN_VALUE) JOIN_SILENCE_MIN_US else 0L
                        if (from != null && buffer.pts.micros - from > least) {
                            if (!feedSilence(session, worker, audio, from, buffer.pts.micros, buffer.format, epoch)) continue
                            fedUntilUs = buffer.pts.micros
                        }
                    }
                    // A hole that the stream itself states is as long as it says (#1708). Written in steps,
                    // so that a park in between costs one step, and no further than the item plays.
                    if (fedUntilUs != Long.MIN_VALUE && buffer.pts.micros - fedUntilUs > JOIN_SILENCE_MIN_US &&
                        discardBefore <= fedUntilUs && session.source.leavesOut(Pts(fedUntilUs), buffer.pts)
                    ) {
                        val goesTo = minOf(buffer.pts.micros, session.passEnd.value?.us ?: Long.MAX_VALUE, host.soundEndUs(session, buffer.pts.micros))
                        while (fedUntilUs < goesTo) {
                            val until = minOf(goesTo, fedUntilUs + JOIN_SILENCE_MIN_US)
                            if (!feedSilence(session, worker, audio, fedUntilUs, until, buffer.format, epoch)) break
                            fedUntilUs = until
                        }
                        if (fedUntilUs < goesTo) continue
                    }
                    var interleaved = interleaver.interleave(buffer)
                    var pts = buffer.pts
                    var frames = buffer.frameCount
                    // The frames of a crossfade's last buffer that the mix already played (#434).
                    if (skipFrames > 0 && buffer.format.sampleRate > 0) {
                        val cut = skipFrames.coerceAtMost(frames)
                        val channels = buffer.format.channels
                        interleaved = interleaved.copyOfRange(cut * channels, frames * channels)
                        pts = Pts(pts.micros + buffer.format.durationOf(cut).micros)
                        frames -= cut
                    }
                    // Sample-exact trim of the one buffer that straddles the seek target. The decode
                    // side drops whole buffers that END before the target; this slices the leading
                    // pre-target samples off the survivor, so a precise seek starts its sound AT the
                    // target instead of up to one buffer early. Runs at most once per
                    // seek, so the one copyOfRange is off any steady-state path.
                    if (discardBefore != Long.MIN_VALUE && pts.micros < discardBefore && buffer.format.sampleRate > 0) {
                        val skipFrames = ((discardBefore - pts.micros) * buffer.format.sampleRate / 1_000_000L)
                            .coerceIn(0L, frames.toLong()).toInt()
                        if (skipFrames > 0) {
                            val channels = buffer.format.channels
                            interleaved = interleaved.copyOfRange(skipFrames * channels, frames * channels)
                            pts = Pts(pts.micros + buffer.format.durationOf(skipFrames).micros)
                            frames -= skipFrames
                        }
                    }
                    // The A-B loop's end, the mirror of the trim above (#467): the samples before it
                    // are written, and the buffer is kept from it on, so the next pass's first
                    // sample follows the last one before B.
                    val end = session.passEnd.value?.takeIf { fedUntilUs <= it.us }
                    if (end != null && buffer.format.sampleRate > 0) {
                        val before = ((end.us - pts.micros) * buffer.format.sampleRate / 1_000_000L)
                            .coerceIn(0L, frames.toLong()).toInt()
                        if (before < frames) {
                            keep = true
                            held = buffer
                            heldAt = end
                            if (before > 0) interleaved = interleaved.copyOfRange(0, before * buffer.format.channels)
                            frames = before
                        }
                    }
                    // The item's clip end (#456): nothing at or past it is heard, and the rest of the
                    // buffer goes with it. The sound of a next item that joins on these reads goes on.
                    val clipEndUs = host.soundEndUs(session, pts.micros + buffer.format.durationOf(frames).micros)
                    if (!keep && clipEndUs != NO_CLIP_END && buffer.format.sampleRate > 0) {
                        val before = ((clipEndUs - pts.micros) * buffer.format.sampleRate / 1_000_000L)
                            .coerceIn(0L, frames.toLong()).toInt()
                        if (before < frames) {
                            if (before > 0) interleaved = interleaved.copyOfRange(0, before * buffer.format.channels)
                            frames = before
                        }
                    }
                    if (frames == 0) {
                        if (keep) reachEnd(end, audio, worker)
                        continue
                    }
                    // A crossfade into the next item mixes its share in here, before the taps and the
                    // ring, and the next item finishes a fade-in the item before ended short of (#434).
                    session.crossfade.value?.takeIf { it.epoch == epoch }?.let { fade ->
                        val outputChannels = session.negotiatedFormat?.channels ?: 2
                        awaitShare(fade, audio, worker, pts, frames, buffer.format, epoch, outputChannels)
                        mixCrossfade(fade, pts, interleaved, frames, buffer.format, epoch, outputChannels)
                    }
                    if (fadeInDone < fadeInFrames) {
                        fadeInDone = fadeIn(interleaved, frames, buffer.format.channels, fadeInDone, fadeInFrames)
                    }
                    if (end?.stops == true) fadeToStop(interleaved, frames, buffer.format, end.us - pts.micros)
                    // The landing is the first sample that will be heard, so it is recorded after the trim.
                    session.firstAudio.record(epoch, pts)
                    session.landingArrived.trySend(Unit)
                    // The trimmed block goes to the taps first, then to the device.
                    host.deliverToTaps(Generation(session.audioGeneration.value), pts, interleaved, frames, buffer.format)
                    // One call, no external timeout, no retry. The old shape cancelled submitDecoded
                    // mid-buffer on a deadline and called it again with the same input, which replayed
                    // samples the ring had already accepted and ran the stateful conversion twice
                    // The abort callback bounds the wait instead: while the ring is full
                    // the submit polls it, and a quiesce request abandons the unaccepted remainder,
                    // which the seek's flush was about to discard anyway. The wait on a full ring is
                    // the worker's nap, so the same request also ends that wait at once.
                    audio.submitDecoded(
                        pts, interleaved, frames, buffer.format, { worker.quiesceRequested },
                        nightCompressed = buffer.isNightCompressed, idle = worker::nap,
                    )
                    fedUntilUs = maxOf(fedUntilUs, pts.micros + buffer.format.durationOf(frames).micros)
                    fedFormat = buffer.format
                    // Only once the samples before the end are in the ring, because the handoff that
                    // this answer starts parks this worker, and a park abandons what is unwritten.
                    if (keep) reachEnd(end, audio, worker)
                    // Also the limit of a seek that the actor handed on while this buffer, which it cut, was on its way.
                    if (discardBefore != Long.MIN_VALUE) {
                        session.audioSwitchDiscardBeforeUs.compareAndSet(discardBefore, Long.MIN_VALUE)
                    }
                    if (switchDiscard != Long.MIN_VALUE) {
                        session.audioSwitchDiscardBeforeUs.compareAndSet(switchDiscard, Long.MIN_VALUE)
                    }
                } finally {
                    if (!keep) {
                        buffer.close()
                        // Lowered only here, after the buffer is finished with on every path including the
                        // epoch skip above, so the count covers the conversion and not just the queue.
                        session.audioInFlight.decrementAndGet()
                    }
                }
            }
        } finally {
            held?.let { kept ->
                kept.close()
                session.audioInFlight.decrementAndGet()
            }
            carried.forEach { left ->
                left.close()
                session.audioInFlight.decrementAndGet()
            }
        }
    }

    /**
     * Mixes the next item's share of [fade] into [out], [frames] frames of the current item's sound
     * at [pts], in place (#434). From the fade's start, the current item is scaled by cos(pi/2 x)
     * and the next item by sin(pi/2 x), with x the part of the fade written so far, so two unrelated
     * sounds keep their loudness through it. Past the fade, the current item is silent.
     */
    private fun mixCrossfade(
        fade: Crossfade,
        pts: Pts,
        out: FloatArray,
        frames: Int,
        format: AudioFormat,
        epoch: Generation,
        outputChannels: Int,
    ) {
        val rate = format.sampleRate
        val channels = format.channels
        if (rate <= 0 || channels <= 0) return
        synchronized(fade.lock) {
            var at = 0
            if (fade.frames == 0L) {
                // The fade's first buffer: it starts at its start, or here, that much shorter, when
                // this feeder had written past the start before the next item was ready.
                val startsAt = (fade.startUs - pts.micros) * rate / 1_000_000L
                if (startsAt >= frames) return
                at = startsAt.coerceAtLeast(0L).toInt()
                val left = (fade.endUs - maxOf(fade.startUs, pts.micros)) * rate / 1_000_000L
                if (left <= 0L) {
                    // Written past the end already: nothing is left to fade, and the join is gapless.
                    fade.dropBuffers()
                    fade.incoming = null
                    fade.frames = -1L
                    return
                }
                fade.frames = left
            }
            if (fade.frames < 0L) return
            while (at < frames) {
                val available = nextShare(fade, frames - at, format, epoch, outputChannels)
                val count = if (available > 0) available else frames - at
                for (i in 0 until count) {
                    val x = (fade.done + i).toDouble() / fade.frames
                    val outGain = if (x >= 1.0) 0f else cos(x * PI / 2).toFloat()
                    val inGain = if (x >= 1.0) 1f else sin(x * PI / 2).toFloat()
                    val o = (at + i) * channels
                    if (available > 0) {
                        val n = (fade.used + i) * channels
                        val share = inGain * fade.gainRatio
                        for (c in 0 until channels) out[o + c] = out[o + c] * outGain + fade.samples[n + c] * share
                    } else {
                        for (c in 0 until channels) out[o + c] *= outGain
                    }
                }
                if (available > 0) {
                    fade.used += available
                    fade.taken += available
                }
                fade.done += count
                at += count
            }
        }
    }

    /**
     * How many frames of the next item's sound [fade] has ready, up to [max], pulling its next
     * decoded buffer when the one being mixed is used up (#434), in the current item's [format] (#1878). The next item's own start, a start
     * position or a clip's, trims its first buffer to the sample, as its feeder would. Zero when its
     * sound is taken back or not decoded yet. Under the fade's lock.
     */
    private fun nextShare(fade: Crossfade, max: Int, format: AudioFormat, epoch: Generation, outputChannels: Int): Int {
        while (true) {
            if (fade.used < fade.ready) return minOf(max, fade.ready - fade.used)
            if (!pullShare(fade, format, epoch, outputChannels)) return 0
        }
    }

    /**
     * Waits until [fade] has the next item's sound for the [frames] frames at [pts], which can take more
     * buffers than the decoder keeps ready, while the ring still covers the wait (#1878).
     */
    private suspend fun awaitShare(
        fade: Crossfade,
        audio: AudioPlayback,
        worker: Worker,
        pts: Pts,
        frames: Int,
        format: AudioFormat,
        epoch: Generation,
        outputChannels: Int,
    ) {
        if (fade.frames < 0L || pts.micros + format.durationOf(frames).micros <= fade.startUs) return
        while (!worker.quiesceRequested) {
            val enough = synchronized(fade.lock) {
                while (fade.ready - fade.used < frames && pullShare(fade, format, epoch, outputChannels)) { /* one more */ }
                val incoming = fade.incoming
                incoming == null || fade.ready - fade.used >= frames ||
                    incoming.audioQueue?.let { it.isEndOfStream && it.count == 0 } == true && incoming.audioInFlight.value <= fade.held.size
            }
            if (enough || audio.buffered <= HANDOFF_MARGIN) return
            worker.nap(HANDOFF_POLL)
        }
    }

    /** Takes the next decoded buffer of [fade]'s next item, if there is one, and makes it fit [format]. Under the fade's lock. */
    private fun pullShare(fade: Crossfade, format: AudioFormat, epoch: Generation, outputChannels: Int): Boolean {
        val incoming = fade.incoming ?: return false
        fade.releaseHeard()
        val next = incoming.decodedAudio.tryReceive().getOrNull() ?: return false
        val converter = fade.converter
            ?: FadeConverter(next.format, format, config.audio.downmix, outputChannels).also { fade.converter = it }
        val sameFormat = alike(next.format, converter.source) && alike(format, converter.target)
        if (next.generation != epoch || !sameFormat) {
            next.close()
            incoming.audioInFlight.decrementAndGet()
            // A sound that changed its format part way cannot be mixed sample for sample.
            if (!sameFormat) {
                fade.dropBuffers()
                fade.incoming = null
            }
            return sameFormat
        }
        val discardBefore = maxOf(incoming.discardBeforeUs.value, incoming.otherSoundFromUs)
        val skip = if (discardBefore != Long.MIN_VALUE && next.pts.micros < discardBefore) {
            ((discardBefore - next.pts.micros) * next.format.sampleRate / 1_000_000L).coerceIn(0L, next.frameCount.toLong()).toInt()
        } else {
            0
        }
        fade.held.addLast(HeldShare(next, fade.fed - skip))
        fade.fed += next.frameCount - skip
        val made = converter.convert(fade.interleaver.interleave(next), skip, next.frameCount - skip)
        fade.add(converter.output, made, format.channels)
        return true
    }

    private fun alike(one: AudioFormat, other: AudioFormat): Boolean =
        one.sampleRate == other.sampleRate && one.channels == other.channels

    /** Fades the last moment before a stop out, which is [leftUs] after the first frame of [out], so it ends without a click (#1814). */
    private fun fadeToStop(out: FloatArray, frames: Int, format: AudioFormat, leftUs: Long) {
        val fade = format.sampleRate * STOP_FADE_US / 1_000_000L
        val left = leftUs * format.sampleRate / 1_000_000L
        for (frame in maxOf(0L, left - fade).toInt().coerceAtMost(frames) until frames) {
            val gain = ((left - frame).toFloat() / fade).coerceIn(0f, 1f)
            for (c in 0 until format.channels) out[frame * format.channels + c] *= gain
        }
    }

    /** Every sample before [end] is written. For a stop, what the conversion stages hold goes out too (#1814). */
    private suspend fun reachEnd(end: PassEnd?, audio: AudioPlayback, worker: Worker) {
        if (end?.stops == true) audio.finishAtStop({ worker.quiesceRequested }, worker::nap)
        end?.reached?.value = true
    }

    /**
     * Scales [frames] frames of [out] by the rest of a crossfade's fade-in, sin(pi/2 x) from [done]
     * of [total] frames on (#434), and returns how far it got.
     */
    private fun fadeIn(out: FloatArray, frames: Int, channels: Int, done: Long, total: Long): Long {
        var at = done
        for (frame in 0 until frames) {
            if (at >= total) break
            val gain = sin(at.toDouble() / total * PI / 2).toFloat()
            val o = frame * channels
            for (c in 0 until channels) out[o + c] *= gain
            at++
        }
        return at
    }

    /**
     * The presentation loop.
     *
     * It runs in one of three modes because the schedule is the picture: running is playback, one frame
     * is what an open and a seek end with, and idle is a pause. A paused schedule is a parked loop and
     * not a frame timer that keeps advancing, so nothing accumulates while the viewer waits.
     */
    suspend fun runVideoSchedule(session: OpenSession, worker: Worker) {
        val video = session.video ?: return
        while (true) {
            worker.checkpoint()
            // A picture turned off ended this lane while it was parked (#529).
            if (session.videoScheduler !== worker) return
            when (session.schedulerMode.value) {
                SCHEDULER_RUNNING -> {
                    // The pause and resume arithmetic of the design, applied here and not by the actor,
                    // because the video clock has one owner and this loop is it. Both calls are
                    // idempotent, so they cost a boolean read on every pass and act on the pass where the
                    // mode changed. Without the resume the interval the player spent paused counts as
                    // time already spent on the frame on screen, and every frame behind it is late the
                    // instant playback resumes: measured, one frame dropped and one repeated at the start
                    // of every file, because an open ends paused on its first frame.
                    val master = masterReading(session)
                    val joinsIn = latePictureWait(session, video, master)
                    if (joinsIn > Duration.ZERO) {
                        worker.nap(minOf(joinsIn, WORKER_POLL).atLeastOneTick())
                        continue
                    }
                    video.resumeSchedule()
                    val none = session.framesOut(video) == 0L
                    val queued = video.queuedFrames
                    val size = session.renderer.presentedSize
                    val wait = video.tick(master?.pts, master?.speed, master?.settled == true)
                    recordVideoClock(session, video)
                    // The actor does not follow each picture (#1775). What it says about one at once,
                    // the first, another size and the last in the queue, wakes it here.
                    if ((none && session.framesOut(video) > 0L) || (queued > 0 && video.queuedFrames == 0) ||
                        session.renderer.presentedSize != size
                    ) {
                        host.wakeActor()
                    }
                    // The pacing wait yields to a park request like every other idle wait: while
                    // playing, this sleep IS the schedule, so a seek that did not interrupt it paid
                    // most of a frame period before the pipeline could be parked.
                    if (wait > Duration.ZERO) worker.nap(minOf(wait, WORKER_POLL).atLeastOneTick())
                }
                SCHEDULER_ONE_FRAME -> {
                    // Released and not shown: a renderer that refuses still consumed the frame, so
                    // a gate counting successes alone would tick the whole queue away one frame at
                    // a time looking for a success that is never coming.
                    val before = session.framesReleased(video)
                    val wait = video.presentNext(masterPosition(session))
                    recordVideoClock(session, video)
                    if (session.framesReleased(video) > before) {
                        session.schedulerMode.compareAndSet(SCHEDULER_ONE_FRAME, SCHEDULER_IDLE)
                        // The actor's presentFirstFrame is watching these counters; wake it.
                        session.landingArrived.trySend(Unit)
                    } else if (wait > Duration.ZERO) {
                        worker.nap(minOf(wait, WORKER_POLL).atLeastOneTick())
                    }
                }
                else -> {
                    video.pauseSchedule()
                    // A slot published before the pause ends at a time the pause has moved on.
                    session.shownSlot.value = null
                    select<Unit> {
                        session.schedulerNudge.onReceive { }
                        worker.onWake { }
                        onTimeout(worker.paced(WORKER_POLL)) { }
                    }
                }
            }
        }
    }

    /**
     * How long the next picture still has to wait for the sound to reach it, after a landing whose
     * sound plays before the first picture (#1830). Zero lets the schedule go on, from a fresh start
     * when it waited. A sound that is over reaches nothing, so the picture no longer waits for it.
     */
    private fun latePictureWait(session: OpenSession, video: VideoPlayback, master: ClockSnapshot?): Duration {
        if (!session.pictureJoinsLate.value) return Duration.ZERO
        val sound = session.audio
        val follows = config.syncMode != SyncMode.VideoMaster && session.audioLane != null && sound != null &&
            (sound.buffered > Duration.ZERO || session.audioQueue?.isEndOfStream == false)
        if (follows) {
            val at = master?.pts ?: return WORKER_POLL
            val next = video.nextPts() ?: return WORKER_POLL
            val aheadUs = next.micros - at.micros
            if (aheadUs > 0) return (aheadUs / wakeRate()).toLong().microseconds.atLeastOneTick()
        }
        session.pictureJoinsLate.value = false
        video.restartSchedule()
        return Duration.ZERO
    }

    /**
     * What the master clock reads, from the worker that needs it.
     *
     * Audio drives when there is audio, because the ear notices a discontinuity in sound immediately and
     * the eye rarely notices a duplicated frame. With no audio the schedule paces itself from its own
     * timestamps, which is what passing null means.
     */
    private fun masterPosition(session: OpenSession): Pts? = when {
        config.syncMode == SyncMode.VideoMaster -> null
        // The audio-delay bias: reading the master AHEAD by the delay presents every frame that
        // much earlier, which is exactly what a sound that arrives late at the ear needs.
        session.audioLane == null -> null
        else -> session.audio?.position()?.let { Pts(it.micros + host.audioDelay.inWholeMicroseconds) }
    }

    /**
     * The audio clock in one reading, for the schedule: its position, biased like [masterPosition],
     * and the rate the listener hears. Null when video is the master or nothing is audible yet.
     */
    private fun masterReading(session: OpenSession): ClockSnapshot? {
        if (config.syncMode == SyncMode.VideoMaster || session.audioLane == null) return null
        val reading = session.audio?.clockSnapshot() ?: return null
        val pts = reading.pts ?: return null
        return reading.copy(pts = Pts(pts.micros + host.audioDelay.inWholeMicroseconds))
    }

    /**
     * The rate that turns a media distance into a wake-up delay. After a speed change the device
     * still plays the old rate for the ring's depth, so the faster of the two is used: waking early
     * costs one pass, waking late misses the moment.
     */
    fun wakeRate(): Double {
        val audible = host.audibleRate
        return if (audible > 0.0) maxOf(host.speed, audible) else host.speed
    }

    /** Publishes what the scheduler alone may read, so the actor never touches the video clock. */
    private fun recordVideoClock(session: OpenSession, video: VideoPlayback) {
        // With neither sound nor picture nothing plays, so the position stands with the picture (#1155).
        if (!session.videoParked.value || session.audioLane != null) {
            session.lastVideoPtsUs.value = video.position()?.micros ?: NO_POSITION
        }
        session.shownSlot.value = video.shownSlot()
        session.driftUs.value = video.drift.inWholeMicroseconds
    }
}

/** How long a CEA-708 service goes without a packet before it is given an empty one (#880). */
private const val CAPTION_SERVICE_TICK_US: Long = 100_000L

/** How long the sound fades out before a marker that stops playback, and in after it, in microseconds (#1814). */
private const val STOP_FADE_US: Long = 3_000L

/** The bytes of a CEA-708 service's tick: none, so it only moves the reader's time on. */
private val EMPTY_CAPTION_BYTES: ByteArray = ByteArray(0)
