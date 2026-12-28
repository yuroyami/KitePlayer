package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioRoute
import android.content.Context
import android.media.AudioManager
import io.github.yuroyami.kiteplayer.AudioContent
import io.github.yuroyami.kiteplayer.AudioPurpose
import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.AudioOutputState
import io.github.yuroyami.kiteplayer.LatencyQuality
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioRenderCallback
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkBuffer
import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.EncodedAudioFormat
import io.github.yuroyami.kiteplayer.spi.EncodedRenderCallback
import io.github.yuroyami.kiteplayer.spi.PassthroughAudioSink
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * The Android audio output: one `AudioTrack` in MODE_STREAM behind the engine's pull contract.
 *
 * `AudioTrack` is a push API while the engine and `KotlinAudioRing` expose a pull callback that
 * owns the audio clock anchor. The adaptation is the one wrapper the `AudioSink` KDoc names for
 * push platforms: a dedicated priority-audio writer thread turns "the device has room" into a
 * pull. Each loop iteration computes the deadline of the LAST frame of the requested block,
 * invokes the engine's [AudioRenderCallback] into a preallocated buffer, silences any tail a
 * short return leaves (nothing above the sink zeroes it, per the callback contract), and loops
 * `write(..., WRITE_BLOCKING)` until the block is fully submitted or a lifecycle signal lands.
 *
 * The sink opens the layout of the source, or a common one for 1, 2, 6 or 8 channels of a source that
 * names none, and answers anything else with stereo, which the engine's mixer then produces. A sink from a
 * factory with a `Context` opens a surround source on headphones or the phone's speaker with its
 * surround layout only when Android's spatialiser places that layout around the listener, and
 * reports it in [outputState]; otherwise it opens stereo there (#699). A sample rate that Android
 * refuses opens at the next lower one that [outputRatesFor] names (#1117). It never
 * converts: mixing and resampling remain in the engine, where their latency is known and where
 * they are testable in commonMain.
 *
 * The internal constructor takes the driver factory and the clock so the host suite drives every
 * lifecycle and arithmetic arm with a fake, and so production cannot accidentally pair
 * `AudioTimestamp` (`System.nanoTime` CLOCK_MONOTONIC base) with another time base: the public constructor
 * hard-wires [AndroidMonotonicClock].
 */
public class AudioTrackSink internal constructor(
    private val driverFactory: AudioTrackDriverFactory,
    private val clock: MonotonicClock,
    /** The output delay last measured on each route, for this process (#821). A host test passes its own. */
    private val routeGaps: MutableMap<String, Long> = processRouteGaps,
    /**
     * What the system says about the output before a track opens (#699), or null for a sink made
     * without a `Context`, which opens what the engine asks.
     */
    private val probe: AudioOutputProbe? = null,
    /** Opens a compressed track for passthrough to a receiver (#180). */
    private val encodedFactory: EncodedTrackDriverFactory = EncodedTrackDriverFactory(::PlatformEncodedTrackDriver),
    /** Whether the current route takes a compressed format unchanged (#180). */
    private val passthroughCheck: (EncodedAudioFormat) -> Boolean = ::platformSupportsPassthrough,
) : PassthroughAudioSink {

    public constructor() : this(null)

    internal constructor(probe: AudioOutputProbe?) : this(
        object : AudioTrackDriverFactory {
            override fun open(accepted: AudioFormat, sound: TrackSound): AudioTrackDriver =
                openWithFloatFallback { encoding -> PlatformAudioTrackDriver(accepted, encoding, sound) }

            override fun openBitPerfect(accepted: AudioFormat, sound: TrackSound, mixer: MixerFormat): AudioTrackDriver =
                PlatformAudioTrackDriver(accepted, mixer.encoding, sound)
        },
        AndroidMonotonicClock,
        processRouteGaps,
        probe,
    )

    /* Lock discipline, learned from a real deadlock this file shipped for eleven minutes: the
     * writer thread takes [headLock] on every loop (head extension) and NOTHING else; lifecycle
     * methods take [lifecycle] for state transitions but ALWAYS release it before joining the
     * writer, because a join taken under any lock the writer can want is a deadlock. */
    private val lifecycle = Any()
    private val headLock = Any()

    private var driver: AudioTrackDriver? = null
    /* The buffer size of [driver], kept beside it, so the engine reads a number and never calls
     * into a track that a recovery on the writer thread may be releasing (#1043). */
    @Volatile private var driverBufferFrames = 0
    /* What the next open declares, set by the engine before it opens. A recovery reopens with it too. */
    @Volatile private var sound = TrackSound()
    private var accepted: AudioFormat? = null
    private var render: AudioRenderCallback? = null
    private var blockFrames = 0
    private var blockBuffer = FloatArray(0)
    private var blockAdapter: BlockBuffer? = null

    private var writer: Thread? = null

    /* The interrupted block held across a pause. Writer-confined: the pause path's
     * join and the resume path's thread start are the only handovers. Cleared by stop's flush
     * and by open, because a flush discards exactly what this holds. */
    private var heldBlockFloats = 0
    private var heldBlockOffset = 0
    private var heldBlockShort = false
    @Volatile private var writerRun = false
    @Volatile private var draining = false
    private var closed = false

    /** Frames handed to the device since the last stop, written only by the writer thread. */
    @Volatile private var submittedFrames = 0L

    /** Set by the writer on device failure, cleared by the recovery arm of start. */
    private var writerFailed = false

    /* Timestamp acceptance state, written only by the writer thread. */
    @Volatile private var lastAcceptedTimestampFrames = -1L
    @Volatile private var lastAcceptedTimestampNanos = Long.MIN_VALUE

    /**
     * No device timestamp sampled BEFORE this instant may anchor the clock.
     * Legacy HALs answer the first post-resume getTimestamp with the cached pre-pause reading,
     * and every monotone admission check accepts an unchanged reading, so a pause of N seconds
     * mis-anchored the master clock by up to N. Set at resume from the sink's own monotonic
     * clock, which shares AudioTimestamp's System.nanoTime domain.
     */
    private var timestampFloorNanos = Long.MIN_VALUE
    @Volatile private var timestampSourceObserved: String = "none"

    /*
     * The output delay after the play head (#821). The head counts frames the mixer took, not
     * frames heard, so a head deadline is early by the mixer, driver and headset delay.
     * [measuredGapNanos] is that delay at the last accepted timestamp, on [gapRoute].
     * [keptGapNanos] carries it across a pause or a stop, until the next accepted timestamp, a new
     * track or a change of route. [coldTrack] is true from an open until the first accepted
     * timestamp; until then the head path starts from the delay last measured on the route.
     * Written by the writer thread, and by lifecycle calls only after the writer is joined.
     */
    @Volatile private var measuredGapNanos: Long? = null
    @Volatile private var keptGapNanos: Long? = null
    @Volatile private var gapRoute: String? = null
    @Volatile private var coldTrack = true

    /* Unsigned 32-bit playback-head extension, written under [lifecycle] or by the writer. */
    private var headLastRaw = 0L
    private var headWrapBase = 0L

    private val eventFlow = MutableSharedFlow<AudioSinkEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override val events: Flow<AudioSinkEvent> get() = eventFlow

    /** Whether the 16-bit fallback was reported. Written by the writer thread only. */
    @Volatile private var reportedPcm16 = false

    /** The device's underrun count when the writer last looked, reset with each new track (#825). */
    @Volatile private var seenUnderruns = 0

    override val deviceBufferFrames: Int
        get() = driverBufferFrames

    /* Null before open and after close, because a session id outlives its track as a number that
     * still looks usable: an AudioEffect attached to a released session is silently inert, and a
     * caller that sees null can wait for the next open instead of attaching to nothing. */
    override val platformSessionId: Int?
        get() = synchronized(lifecycle) { driver?.sessionId }

    override val latencyQuality: LatencyQuality
        /* The playback-head fallback is an estimate even on the runs where timestamps are
         * usually present, so the honest declared quality is the weaker of the two (step 6). */
        get() = LatencyQuality.Estimated

    /** Which deadline source the writer last used: "timestamp", "head" or "none". Test seam. */
    internal val observedDeadlineSource: String get() = timestampSourceObserved

    override fun setContent(content: AudioContent) {
        sound = sound.copy(content = content)
    }

    override fun setPurpose(purpose: AudioPurpose) {
        sound = sound.copy(purpose = purpose)
    }

    /* The volume the mixer applies after the track's buffer (#14). Written under [lifecycle], and
     * given to every track this sink opens, a recovery's included. */
    private var deviceGain = 1f

    override fun setDeviceGain(gain: Float): Boolean {
        require(gain.isFinite() && gain in 0f..1f) { "a device gain must be between 0 and 1, was $gain" }
        synchronized(lifecycle) {
            deviceGain = gain
            driver?.setVolume(gain)
            encoded?.setVolume(gain)
        }
        return true
    }

    /**
     * The room a float track is promised above full scale, about 3 dB, before its volume applies
     * (#612). Android's `AudioTrack.write` for floats permits samples up to 3 dB past the nominal
     * range. A track opened in 16 bits, or in any integer encoding for bit-perfect output (#432),
     * clips at full scale on the way in, so it answers 1.
     */
    override val deviceGainHeadroom: Float
        get() = synchronized(lifecycle) {
            when (driver?.encoding) {
                null, DriverEncoding.Float -> FLOAT_TRACK_HEADROOM
                else -> 1f
            }
        }

    override suspend fun open(request: AudioFormat, render: AudioRenderCallback): AudioFormat {
        synchronized(lifecycle) {
            check(!closed) { "AudioTrackSink is closed" }
            check(driver == null) { "AudioTrackSink is already open" }
            /* Fail before device creation: the sink never converts, so a request it cannot
             * satisfy honestly must be refused here rather than negotiated dishonestly. */
            require(request.sampleRate > 0) { "invalid sample rate ${request.sampleRate}" }
            require(request.channels >= 1) { "a request with no channels cannot be opened" }
            refusal = null
            /* Bit-perfect output takes the source's own channels and leaves spatial audio alone;
             * everything else goes through the spatial plan (#432, #699). */
            val bitPerfect = if (outputMode == AudioOutputMode.BitPerfect) chooseBitPerfect(request) else null
            val plan = if (bitPerfect != null) ChannelPlan(request.channels, spatialized = false) else planFor(request)
            /* Every channel of the source plays where the route takes its layout, instead of a forced
             * downmix; stereo, which the pipeline's mixer can always produce, is the last resort. A
             * surround source on headphones opens stereo unless the system spatialises it (#699).
             * Android up to version 15 refuses a rate above 192 kHz, so a lower one follows (#1117). */
            val layouts = trackLayouts(plan.channels, request.channelLayoutMask.takeIf { request.channels == plan.channels })
            val formats = outputRatesFor(request.sampleRate).flatMap { rate ->
                layouts.map { AudioFormat(rate, it.channels, SampleFormat.F32, channelLayoutMask = it.mask) }
            }
            val (format, opened) = bitPerfect?.let { (route, mixer) ->
                val exact = AudioFormat(request.sampleRate, request.channels, SampleFormat.F32, channelLayoutMask = defaultLayoutMask(request.channels))
                openBitPerfectOrNull(exact, route, mixer)?.let { exact to it }
            } ?: openFirst(formats)
            opened.setVolume(deviceGain)
            driver = opened
            driverBufferFrames = opened.bufferSizeInFrames
            seenUnderruns = 0
            accepted = format
            this.render = render
            /* The callback block is exactly min(deviceBufferFrames, 512) frames, and both the
             * float array and its AudioSinkBuffer adapter are allocated HERE, never in the loop
             * (step 4). */
            blockFrames = minOf(opened.bufferSizeInFrames, 512)
            blockBuffer = FloatArray(512 * format.channels)
            blockAdapter = BlockBuffer(format, blockBuffer)
            heldBlockFloats = 0
            heldBlockOffset = 0
            heldBlockShort = false
            submittedFrames = 0L
            resetTimestampState()
            forgetGap()
            openedRequest = request
            openedPlan = plan
            state = AudioOutputState(
                if (bitPerfectFormat != null) AudioOutputMode.BitPerfect else AudioOutputMode.Pcm,
                format.channels,
                format.sampleRate,
                spatialized = plan.spatialized && format.channels == plan.channels,
            )
            if (stopWatch == null) stopWatch = probe?.watch(::outputMayHaveChanged)
            return format
        }
    }

    /**
     * Opens the first of [formats] that the platform takes. Throws the first refusal, with the others
     * attached. A track with no buffer is a refusal too, and is released at once.
     */
    private fun openFirst(formats: List<AudioFormat>): Pair<AudioFormat, AudioTrackDriver> {
        var refused: Exception? = null
        for (format in formats) {
            try {
                val track = driverFactory.open(format, sound)
                val frames = track.bufferSizeInFrames
                if (frames > 0) return format to track
                track.release()
                throw IllegalStateException("AudioTrack reported a $frames-frame buffer; the device open failed")
            } catch (failure: Exception) {
                refused?.addSuppressed(failure) ?: run { refused = failure }
            }
        }
        throw refused ?: IllegalStateException("no format to open")
    }

    /* What the last open asked for and chose, for the watch to compare against (#699). */
    /** The passthrough writer while a compressed track is open, or null (#180). */
    @Volatile private var encoded: EncodedTrackOutput? = null

    override fun supportsPassthrough(format: EncodedAudioFormat): Boolean {
        val taken = takes(format)
        synchronized(lifecycle) { passthroughAnswers[format] = taken }
        return taken
    }

    private fun takes(format: EncodedAudioFormat): Boolean = runCatching { passthroughCheck(format) }.getOrDefault(false)

    /* What the route said to each compressed format the engine asked about, for the watch to compare
     * against: a receiver turned on during playback changes an answer (#1148). Under [lifecycle]. */
    private val passthroughAnswers = LinkedHashMap<EncodedAudioFormat, Boolean>()

    override suspend fun openPassthrough(format: EncodedAudioFormat, render: EncodedRenderCallback): EncodedAudioFormat {
        val track = synchronized(lifecycle) {
            check(!closed) { "AudioTrackSink is closed" }
            check(driver == null && encoded == null) { "AudioTrackSink is already open" }
            encodedFactory.open(format, sound.content)
        }
        synchronized(lifecycle) {
            // A close between the two blocks found nothing to release (#1195).
            if (closed) {
                track.release()
                throw IllegalStateException("AudioTrackSink is closed")
            }
            try {
                track.setVolume(deviceGain)
            } catch (failure: Throwable) {
                track.release()
                throw failure
            }
            encoded = EncodedTrackOutput(track, format, render, clock) { why ->
                eventFlow.tryEmit(
                    AudioSinkEvent.FormatChangeRequested("the receiver takes no more ${format.encoding} ($why)", replace = true),
                )
            }
            state = AudioOutputState(AudioOutputMode.Passthrough, format.channels, format.sampleRate, codec = format.codec)
            if (stopWatch == null) stopWatch = probe?.watch(::outputMayHaveChanged)
        }
        return format
    }

    @Volatile private var openedRequest: AudioFormat? = null
    @Volatile private var openedPlan: ChannelPlan? = null
    @Volatile private var state: AudioOutputState? = null
    private var stopWatch: (() -> Unit)? = null

    override val outputState: AudioOutputState? get() = state

    /** The writer thread asks the driver for its route on every block, which keeps this answer up to date. */
    override val playsOnHeadphones: Boolean? get() = driver?.playsOnHeadphones()

    override val route: AudioRoute? get() = driver?.route() ?: encoded?.route()

    /* The mode the engine asks for before each open (#1008). */
    @Volatile private var outputMode: AudioOutputMode = AudioOutputMode.Pcm

    override fun setOutputMode(mode: AudioOutputMode) {
        outputMode = mode
    }

    /* Why the last open played PCM in place of the mode asked for (#432). */
    @Volatile private var refusal: String? = null

    override val outputModeRefusal: String? get() = refusal

    /* The USB output whose mixer this sink set, and the format, while a bit-perfect track is open (#432). */
    @Volatile private var mixerRoute: UsbRoute? = null
    @Volatile private var bitPerfectFormat: MixerFormat? = null

    /**
     * The USB output and its bit-perfect mixer format for [request], or null with [refusal] saying
     * why not (#432). Called under [lifecycle] by open.
     */
    private fun chooseBitPerfect(request: AudioFormat): Pair<UsbRoute, MixerFormat>? {
        val p = probe ?: run {
            refusal = "this AudioTrackSink was made without a Context, so it cannot ask Android for bit-perfect output"
            return null
        }
        if (request.channels !in BIT_PERFECT_CHANNELS) {
            refusal = "bit-perfect output takes 1, 2, 6 or 8 channels, and this source has ${request.channels}"
            return null
        }
        val routes = runCatching { p.usbRoutes() }.getOrDefault(emptyList())
        val route = usbRouteForMedia(routes)
        if (route == null && routes.isNotEmpty()) {
            refusal = "media does not play on the USB audio device ${routes.first().name}"
            return null
        }
        return when (val plan = planBitPerfect(p.sdkInt, route, request.sampleRate, request.channels)) {
            is BitPerfectPlan.Refused -> {
                refusal = plan.reason
                null
            }
            is BitPerfectPlan.Open -> route?.let { it to plan.format }
        }
    }

    /**
     * Asks Android for [mixer] on [route] and opens the track in it, or answers null with
     * [refusal] saying why, and the route given back to the system's mixer (#432).
     */
    private fun openBitPerfectOrNull(format: AudioFormat, route: UsbRoute, mixer: MixerFormat): AudioTrackDriver? {
        val p = probe ?: return null
        triedUsbRoutes += route.name
        if (!runCatching { p.preferMixer(route, mixer) }.getOrDefault(false)) {
            refusal = "Android did not take the bit-perfect mixer for ${route.name}"
            return null
        }
        return try {
            driverFactory.openBitPerfect(format, sound, mixer).also {
                mixerRoute = route
                bitPerfectFormat = mixer
            }
        } catch (failure: Exception) {
            runCatching { p.clearMixer(route) }
            refusal = "the bit-perfect track for ${route.name} did not open: ${failure.message}"
            null
        }
    }

    /** Gives the USB output back to the system's own mixer, once (#432). */
    private fun releaseMixer() {
        val route = mixerRoute ?: return
        mixerRoute = null
        bitPerfectFormat = null
        runCatching { probe?.clearMixer(route) }
    }

    /** The channels to open for [request], by what [probe] says of the route (#699). */
    private fun planFor(request: AudioFormat): ChannelPlan {
        val p = probe ?: return planOutputChannels(request.channels, null, { false }, request.channelLayoutMask)
        return planOutputChannels(
            request.channels,
            p.routeChannelCount(),
            { p.spatializes(request.sampleRate, it, channelMaskFor(it, request.channelLayoutMask), sound.content) },
            request.channelLayoutMask,
        )
    }

    /**
     * Spatial audio was turned on or off, or an output came or went. When the next open would
     * choose other channels, the engine is asked for a new output, which reopens from the same
     * factory; a change that leaves the choice alone asks for nothing (#699).
     */
    private fun outputMayHaveChanged() {
        if (synchronized(lifecycle) { closed }) return
        if (mixerRoute != null) {
            // A bit-perfect track whose USB output went away plays nowhere useful (#432).
            if (usbRouteForMedia(runCatching { probe?.usbRoutes() }.getOrNull().orEmpty()) == null) {
                eventFlow.tryEmit(AudioSinkEvent.FormatChangeRequested("the USB audio device of the bit-perfect output is gone", replace = true))
            }
            return
        }
        if (passthroughMayHaveChanged() || bitPerfectMayHaveCome()) return
        val request = openedRequest ?: return
        val before = openedPlan ?: return
        if (synchronized(lifecycle) { closed }) return
        val now = runCatching { planFor(request) }.getOrNull() ?: return
        if (now == before) return
        openedPlan = now
        eventFlow.tryEmit(
            AudioSinkEvent.FormatChangeRequested(
                if (now.spatialized != before.spatialized) {
                    "spatial audio is now ${if (now.spatialized) "on" else "off"} for ${request.channels} channels"
                } else {
                    "the output now takes ${now.channels} channels"
                },
            ),
        )
    }

    /* The USB outputs that an open or a request for one has tried, so each is asked for once (#1200). */
    private val triedUsbRoutes = HashSet<String>()

    /**
     * Asks for a new output when a USB output that takes the track bit-perfect came while the sink
     * plays PCM, although bit-perfect output is wanted (#1200).
     */
    private fun bitPerfectMayHaveCome(): Boolean {
        if (outputMode != AudioOutputMode.BitPerfect) return false
        val request = openedRequest ?: return false
        val came = synchronized(lifecycle) {
            val said = refusal
            val route = chooseBitPerfect(request)?.first
            // The refusal explains the output that plays, not the one that may come.
            refusal = said
            route != null && triedUsbRoutes.add(route.name)
        }
        if (came) {
            eventFlow.tryEmit(AudioSinkEvent.FormatChangeRequested("a USB audio device that plays this track bit-perfect came"))
        }
        return came
    }

    /**
     * Asks for a new output when a receiver that takes the track's compressed sound came, or the one
     * it plays through no longer does (#1148). The engine then makes its plan again. True when this
     * sink passes sound through, for which the channels of the route say nothing.
     */
    private fun passthroughMayHaveChanged(): Boolean {
        val passing = encoded != null
        val changed = synchronized(lifecycle) {
            passthroughAnswers.keys.filter { takes(it) != passthroughAnswers[it] }.onEach { format ->
                passthroughAnswers[format] = passthroughAnswers[format] != true
            }
        }
        if (changed.isEmpty()) return passing
        val gone = changed.filter { passthroughAnswers[it] != true }
        eventFlow.tryEmit(
            AudioSinkEvent.FormatChangeRequested(
                if (gone.isEmpty()) "the output takes ${changed.first().encoding} as it is" else "the output no longer takes ${gone.first().encoding} as it is",
                replace = passing && gone.any { it.codec == state?.codec },
            ),
        )
        return true
    }

    override suspend fun start() {
        encoded?.let { it.start(); return }
        recoverIfFailed()
        synchronized(lifecycle) {
            val d = driver ?: error("start before open")
            if (writerRun) return
            d.play()
            startWriterLocked()
        }
    }

    /**
     * The recovery arm: after a device failure the old AudioTrack is dead, so the next
     * start releases it and opens a fresh one for the accepted format. The submitted count and
     * timestamp state restart with the new device; the DeviceLost event already told the
     * application WHY. Outside [lifecycle] for the join, like every writer join here.
     */
    private fun recoverIfFailed() {
        val dead = synchronized(lifecycle) {
            if (!writerFailed) return
            driver
        }
        joinWriterOutsideLock()
        synchronized(lifecycle) {
            if (!writerFailed) return
            val format = accepted ?: return
            driverBufferFrames = 0
            dead?.release()
            // Null before the open, as the desktop sink does it: a reopen that throws left `driver`
            // on the track released just above, so the next pause, stop or close called it and
            // threw (#665). Null and still failed is the honest state, and the next start retries.
            driver = null
            val fresh = bitPerfectFormat?.let { driverFactory.openBitPerfect(format, sound, it) }
                ?: driverFactory.open(format, sound)
            try {
                fresh.setVolume(deviceGain)
            } catch (failure: Throwable) {
                fresh.release()
                throw failure
            }
            driver = fresh
            driverBufferFrames = fresh.bufferSizeInFrames
            seenUnderruns = 0
            submittedFrames = 0L
            resetTimestampState()
            forgetGap()
            writerFailed = false
        }
    }

    override suspend fun stop() {
        encoded?.let { it.stop(); return }
        /* Signal, unblock the blocking write, join, THEN flush: flushing while the writer still
         * writes would interleave discarded and live frames (step 7's ordering). The join runs
         * outside [lifecycle] per the lock discipline above. */
        val d = synchronized(lifecycle) {
            val d = driver ?: return
            writerRun = false
            d.pause()
            d.stop()
            d
        }
        joinWriterOutsideLock()
        synchronized(lifecycle) {
            d.flush()
            submittedFrames = 0L
            resetTimestampState()
            keepGap()
        }
        /* The flush discarded exactly what the held block was; after the join the
         * writer is gone, so this clear races nothing. */
        heldBlockFloats = 0
        heldBlockOffset = 0
        heldBlockShort = false
    }

    override suspend fun drain() {
        encoded?.let { it.drain(); return }
        val d = synchronized(lifecycle) { driver ?: return }
        synchronized(lifecycle) {
            draining = true
        }
        try {
            awaitWriterExit()
        } catch (cancellation: CancellationException) {
            /* The caller's deadline passed, which a track that stopped pulling causes. A join
             * here blocked the engine for ever (#222); the writer is released as stop() releases
             * it, and the next stop or close does the rest. */
            synchronized(lifecycle) {
                writerRun = false
                d.pause()
                d.stop()
                draining = false
            }
            joinWriterOutsideLock()
            throw cancellation
        }
        /* Bounded poll until everything submitted is audible: the queue is at most the device
         * buffer plus one block, so the bound is that duration plus scheduling slack. */
        val format = accepted ?: return
        val queuedLimitNanos = framesToNanos(
            (d.bufferSizeInFrames + blockFrames).toLong(),
            format.sampleRate,
        ) + 500_000_000L
        /* The bound counts real sleeps rather than reading [clock]: the injected test clock is
         * deliberately frozen, and a bound on a frozen clock is no bound at all (caught by the
         * host suite hanging here, 2026-08-12). */
        var polls = (queuedLimitNanos / 10_000_000L).coerceAtLeast(1)
        while (extendedHead(d) < submittedFrames && polls-- > 0) {
            delay(10)
        }
        synchronized(lifecycle) {
            draining = false
            writerRun = false
            d.stop() /* without flush: this is the end-of-media path */
            /* Mirror stop's accounting reset: everything submitted has been
             * heard, and a later latencyNanos against a fresh head read minutes of pending
             * audio out of the stale counter. */
            submittedFrames = 0L
            resetTimestampState()
        }
    }

    override suspend fun setPaused(paused: Boolean): Boolean {
        encoded?.let { if (paused) it.pause() else it.start(); return true }
        if (paused) {
            /* Signal, pause the driver to unblock a blocking write, join WITHOUT flushing:
             * pause discards nothing (step 7). Join outside the lock, as always. */
            synchronized(lifecycle) {
                val d = driver ?: return true
                writerRun = false
                d.pause()
            }
            joinWriterOutsideLock()
            keepGap()
        } else {
            recoverIfFailed()
            synchronized(lifecycle) {
                val d = driver ?: return true
                timestampFloorNanos = clock.nanos()
                d.play()
                startWriterLocked()
            }
        }
        return true
    }

    override fun latencyNanos(): Long {
        encoded?.let { return it.latencyNanos() }
        // Under the lock that guards the release, because any thread may ask (#1195).
        return synchronized(lifecycle) {
            val d = driver ?: return 0
            val format = accepted ?: return 0
            val queued = submittedFrames - newestPlayedPosition(d)
            if (queued <= 0) 0 else framesToNanos(queued, format.sampleRate)
        }
    }

    override fun close() {
        val d = synchronized(lifecycle) {
            if (closed) return
            closed = true
            stopWatch?.invoke()
            stopWatch = null
            state = null
            encoded?.let { output ->
                encoded = null
                output.close()
                return
            }
            val d = driver ?: return
            writerRun = false
            d.pause()
            d.stop()
            d
        }
        joinWriterOutsideLock()
        synchronized(lifecycle) {
            d.flush()
            /* Release only after the join: no release can race a write, and no lifecycle call
             * enters AudioTrack after release (step 7). The fake driver records a violation of
             * either as a hard failure, and the host suite's negative control proves it can. */
            driverBufferFrames = 0
            d.release()
            driver = null
            releaseMixer()
        }
    }

    /* ── The writer (step 5) ────────────────────────────────────────────────────────────── */

    private fun startWriterLocked() {
        /* One writer, ever. A duplicate resume used to start a second thread over the
         * same driver and block buffer. */
        if (writer?.isAlive == true && writerRun) return
        writerRun = true
        val thread = Thread({ writerLoop() }, "kiteplayer-audiotrack-writer")
        writer = thread
        thread.start()
    }

    private fun joinWriterOutsideLock() {
        val t = synchronized(lifecycle) { writer }
        t?.join()
        synchronized(lifecycle) { if (writer === t) writer = null }
    }

    /** [joinWriterOutsideLock] that suspends between checks, so a caller's timeout can end it. */
    private suspend fun awaitWriterExit() {
        val t = synchronized(lifecycle) { writer }
        while (t?.isAlive == true) delay(WRITER_EXIT_POLL_MILLIS)
        synchronized(lifecycle) { if (writer === t) writer = null }
    }

    private fun writerLoop() {
        val d = driver ?: return
        d.onWriterThreadStart()
        // Said from here, once for the sink, and not from open: the engine listens to the events
        // only once the session that opened the device exists, and a flow with no listener drops
        // what it is given (#445).
        if (d.encoding == DriverEncoding.Pcm16 && !reportedPcm16) {
            reportedPcm16 = true
            eventFlow.tryEmit(
                AudioSinkEvent.DeviceChanged(
                    "this device refused 32-bit float output, so the sound plays as 16-bit PCM with dither",
                ),
            )
        }
        val format = accepted ?: return
        val callback = render ?: return
        val adapter = blockAdapter ?: return
        val channels = format.channels
        while (writerRun) {
            /* An interrupted block's unwritten tail was already pulled from the
             * ring, so a resumed writer submits the REMAINDER first instead of dropping up to a
             * block of decoded audio at every pause. The held state is writer-confined: the
             * join in pause and the thread start in resume are its happens-before edges. */
            val resuming = heldBlockFloats > 0
            val short: Boolean
            val startFloats: Int
            val totalFloats: Int
            if (resuming) {
                short = heldBlockShort
                startFloats = heldBlockOffset
                totalFloats = heldBlockFloats
            } else {
                val deadline = deadlineForBlock(d, format)
                val written = callback.onRender(adapter, blockFrames, deadline)
                short = written < blockFrames
                if (short) {
                    /* The tail is the sink's own obligation: nothing above this line zeroes it. */
                    adapter.writeSilence(written.coerceAtLeast(0), blockFrames - written.coerceAtLeast(0))
                }
                startFloats = 0
                totalFloats = blockFrames * channels
            }
            var offsetFloats = startFloats
            var failed = false
            while (offsetFloats < totalFloats) {
                val n = d.write(blockBuffer, offsetFloats, totalFloats - offsetFloats)
                if (n > 0) {
                    offsetFloats += n
                    /* A short POSITIVE count is also how the platform hands a
                     * write back at an interrupt. Re-entering the blocking write here on a
                     * paused, full track was a writer nothing could join. */
                    if (!writerRun) break
                    continue
                }
                if (!writerRun) break /* pause or stop interrupted the blocking write */
                /* Zero or negative with the writer still live is a device failure, never a
                 * busy loop (step 5). */
                /* A dead device marks the machine FAILED and drops writerRun, so the
                 * sink is startable again (start recovers) instead of wedged behind a true
                 * writerRun with no writer. State BEFORE the event: the event is what wakes a
                 * listener that immediately calls start, and start must see the failure. */
                synchronized(lifecycle) {
                    writerFailed = true
                    writerRun = false
                }
                eventFlow.tryEmit(
                    AudioSinkEvent.DeviceLost("AudioTrack.write returned $n mid-block"),
                )
                failed = true
                break
            }
            /* Count what the device actually took. A pause or stop that interrupts
             * the blocking write mid-block, and a device failure partway, both leave a partial
             * count; claiming the whole block made latency and the head fallback lie by up to
             * one block. Full blocks land on exactly the old arithmetic; a resumed remainder
             * counts only its own newly written part. */
            submittedFrames += ((offsetFloats - startFloats) / channels).toLong()
            if (offsetFloats < totalFloats && !failed) {
                heldBlockFloats = totalFloats
                heldBlockOffset = offsetFloats
                heldBlockShort = short
            } else {
                heldBlockFloats = 0
                heldBlockOffset = 0
                heldBlockShort = false
            }
            if (failed) break
            // The ring sees only a ring that runs dry; a writer that stalled longer than the
            // track's buffer is heard as a gap the ring never saw. The track counts those (#825).
            val underruns = d.underrunCount()
            if (underruns > seenUnderruns) {
                eventFlow.tryEmit(
                    AudioSinkEvent.Underrun(
                        "the AudioTrack ran out of written audio ${underruns - seenUnderruns} time(s); " +
                            "its buffer holds ${d.bufferSizeInFrames} frames",
                    ),
                )
            }
            seenUnderruns = underruns
            if (draining && short) {
                /* The drain contract: keep pulling until the callback's first short return,
                 * silence and submit that final tail, then exit (step 7). */
                break
            }
        }
    }

    /* ── Deadline and clock arithmetic (step 6), package-private for the host clock suite. ─ */

    private fun deadlineForBlock(d: AudioTrackDriver, format: AudioFormat): Long {
        val route = d.routeKey()
        if (route != null && route != gapRoute) {
            // A delay measured on one route says nothing about another.
            if (gapRoute != null) {
                measuredGapNanos = null
                keptGapNanos = null
            }
            gapRoute = route
        }
        val ts = readTimestamp(d, writerTimestamp)
        if (ts != null && acceptTimestamp(ts)) {
            timestampSourceObserved = "timestamp"
            val gap = (ts.nanoTime - clock.nanos() + framesToNanos(extendedHead(d) - ts.framePosition, format.sampleRate))
                .coerceAtLeast(0L)
            measuredGapNanos = gap
            keptGapNanos = null
            coldTrack = false
            if (route != null) routeGaps[route] = gap
            return timestampDeadline(
                ts.nanoTime,
                ts.framePosition,
                submittedFrames,
                blockFrames,
                format.sampleRate,
            )
        }
        timestampSourceObserved = "head"
        val queued = submittedFrames - extendedHead(d)
        // The head is not the ear: add the delay kept from before the pause, or on a new track the
        // one last measured on this route, or nothing when neither is known (#821).
        val gap = keptGapNanos ?: (if (coldTrack && route != null) routeGaps[route] else null) ?: 0L
        return clock.nanos() + framesToNanos(queued.coerceAtLeast(0) + blockFrames, format.sampleRate) + gap
    }

    /**
     * The one place a driver timestamp is read. Legacy HALs feed AudioTimestamp from a
     * 32-bit counter, so the position wraps at about 24.85 hours at 48 kHz exactly like the
     * playback head; the same extension law covers it. A position already past 32 bits is a
     * genuine 64-bit counter and passes through untouched.
     *
     * The driver fills one scratch holder, and two threads read through it: the writer for every
     * block's deadline, and the actor through [latencyNanos] for the stats. So the driver call and
     * the copy happen under [headLock], into a holder each reader owns, and a (position, time) pair
     * is never mixed from two readings (#261). Nothing allocates per poll.
     */
    private fun readTimestamp(d: AudioTrackDriver, into: DriverTimestamp): DriverTimestamp? {
        synchronized(headLock) {
            val ts = d.timestamp() ?: return null
            into.framePosition = extendTimestampFrames(ts.framePosition, tsState)
            into.nanoTime = ts.nanoTime
        }
        return into
    }

    /** The writer thread's own copy of a driver timestamp. */
    private val writerTimestamp = DriverTimestamp()

    /** The copy [latencyNanos] reads, from whatever thread calls it. */
    private val latencyTimestamp = DriverTimestamp()

    private val tsState = WrapState()

    private fun acceptTimestamp(ts: DriverTimestamp): Boolean {
        /* Reject a timestamp ahead of submitted data or behind the prior accepted one: either
         * shape would anchor the master clock to a fiction (step 6). */
        if (ts.framePosition < 0 || ts.framePosition > submittedFrames) return false
        if (ts.framePosition < lastAcceptedTimestampFrames) return false
        if (ts.nanoTime < lastAcceptedTimestampNanos) return false
        /* A reading sampled before the resume instant is the cached pre-pause value, however
         * plausible its numbers look. The head fallback answers until the HAL
         * produces a post-resume reading. */
        if (ts.nanoTime < timestampFloorNanos) return false
        lastAcceptedTimestampFrames = ts.framePosition
        lastAcceptedTimestampNanos = ts.nanoTime
        return true
    }

    private fun extendedHead(d: AudioTrackDriver): Long {
        synchronized(headLock) {
            // Read under the lock, as the timestamp path reads: a stale reading from before a wrap,
            // committed after a newer one from after it, made the next sample a second wrap, and
            // the played position jumped by 2^32 frames (#816).
            val raw = d.playbackHeadPosition().toLong() and 0xFFFF_FFFFL
            if (raw < headLastRaw && headLastRaw - raw > 0x8000_0000L) {
                headWrapBase += 1L shl 32
            }
            headLastRaw = raw
            return headWrapBase + raw
        }
    }

    private fun newestPlayedPosition(d: AudioTrackDriver): Long {
        val ts = readTimestamp(d, latencyTimestamp)
        return if (ts != null && ts.framePosition in 0..submittedFrames) {
            ts.framePosition
        } else {
            extendedHead(d)
        }
    }

    /** A pause or a stop: the delay measured last carries the head path until a timestamp comes. */
    private fun keepGap() {
        measuredGapNanos?.let { keptGapNanos = it }
    }

    /** A new track: nothing measured on the old one is kept, and the route's delay seeds it. */
    private fun forgetGap() {
        measuredGapNanos = null
        keptGapNanos = null
        gapRoute = null
        coldTrack = true
    }

    private fun resetTimestampState() {
        lastAcceptedTimestampFrames = -1L
        lastAcceptedTimestampNanos = Long.MIN_VALUE
        timestampFloorNanos = Long.MIN_VALUE
        tsState.lastRaw = 0L
        tsState.wrapBase = 0L
        synchronized(headLock) {
            headLastRaw = 0L
            headWrapBase = 0L
        }
        /* timestampSourceObserved deliberately survives a stop: it is a diagnostic of the last
         * source actually used, and the device test reads it after stopping. */
    }

    internal companion object {

        /** The output delay last measured on each route, kept for the life of the process (#821). */
        private val processRouteGaps: MutableMap<String, Long> = java.util.concurrent.ConcurrentHashMap()

        /** How often a drain checks that the writer ended. */
        private const val WRITER_EXIT_POLL_MILLIS = 5L

        /** `deadline = ts.nanoTime + duration(submitted + requested - ts.framePosition)`. */
        internal fun timestampDeadline(
            timestampNanos: Long,
            timestampFrames: Long,
            submittedFrames: Long,
            requestedFrames: Int,
            sampleRate: Int,
        ): Long = timestampNanos +
            framesToNanos(submittedFrames + requestedFrames - timestampFrames, sampleRate)

        internal fun framesToNanos(frames: Long, sampleRate: Int): Long =
            if (sampleRate <= 0) 0 else frames * 1_000_000_000L / sampleRate

        /** The wrap law, pure for the host suite: same shape as the head extension. */
        internal fun extendTimestampFrames(raw: Long, state: WrapState): Long {
            if (raw > 0xFFFF_FFFFL || raw < 0) return raw
            if (raw < state.lastRaw && state.lastRaw - raw > 0x8000_0000L) {
                state.wrapBase += 1L shl 32
            }
            state.lastRaw = raw
            return state.wrapBase + raw
        }
    }

    /** Mutable wrap-extension state for [extendTimestampFrames]; writer-thread confined. */
    internal class WrapState {
        var lastRaw: Long = 0
        var wrapBase: Long = 0
    }

    /** The preallocated [AudioSinkBuffer] over the block array. */
    private class BlockBuffer(
        override val format: AudioFormat,
        private val data: FloatArray,
    ) : AudioSinkBuffer {

        private val channels = format.channels

        override fun writeInterleaved(
            source: FloatArray,
            sourceOffset: Int,
            destinationFrameOffset: Int,
            frames: Int,
        ) {
            source.copyInto(
                destination = data,
                destinationOffset = destinationFrameOffset * channels,
                startIndex = sourceOffset,
                endIndex = sourceOffset + frames * channels,
            )
        }

        override fun writeSilence(frameOffset: Int, frames: Int) {
            data.fill(0f, frameOffset * channels, (frameOffset + frames) * channels)
        }
    }
}

/**
 * Creates [AudioTrackSink]s for the engine. One sink per playback session.
 *
 * With a [context], it can also say how many channels the route media plays through carries, which
 * [io.github.yuroyami.kiteplayer.AudioConfig.matchOutputChannels] needs (#466), and its sinks can ask
 * Android's spatialiser whether a surround track on headphones is placed around the listener (#699).
 * Without one it cannot, because Android answers both only through a `Context`.
 */
public class AudioTrackSinkFactory(context: Context?) : AudioSinkFactory {
    public constructor() : this(null)

    private val audioManager: AudioManager? =
        context?.applicationContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    override suspend fun create(): AudioSink = AudioTrackSink(audioManager?.let(::PlatformAudioOutputProbe))
    override val name: String get() = "AudioTrack"

    override fun outputChannelCount(): Int? =
        audioManager?.let { runCatching { mediaRouteChannelCount(it) }.getOrNull() }
}

/** The channel counts a bit-perfect track can open, those AudioTrack has masks for (#432). */
private val BIT_PERFECT_CHANNELS = setOf(1, 2, 6, 8)

/** 3 dB above full scale, the room `AudioTrack.write` promises a float track (#612). */
private const val FLOAT_TRACK_HEADROOM: Float = 1.4125376f
