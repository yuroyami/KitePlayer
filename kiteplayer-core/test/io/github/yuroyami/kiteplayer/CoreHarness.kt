@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.PlaybackCore
import io.github.yuroyami.kiteplayer.internal.PlaybackDispatchers
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A clock that reads the test scheduler's virtual time.
 *
 * This is what makes a whole playback session deterministic. The engine reads time through
 * [MonotonicClock] and waits through `delay`, so pointing both at one virtual clock means a session
 * runs through minutes of media in milliseconds and does the same thing every time. A [TestClock] moved
 * by hand is right for a pure timing rule; a session with five workers in it needs the clock and the
 * dispatcher to agree, which is what this does.
 */
internal class VirtualClock(private val scheduler: TestCoroutineScheduler) : MonotonicClock {
    override fun nanos(): Long = scheduler.currentTime * 1_000_000L
}

/**
 * One scripted playback session, wired the way a real one is wired.
 *
 * Everything the core touches is scripted and inspectable: the media, the device, the renderer, and the
 * clock. Every worker shares the test dispatcher, which is a cooperative single thread, so the engine's
 * confinement rules hold exactly as they do on real single-thread dispatchers, and nothing is timing
 * dependent.
 */
internal class CoreHarness(
    scope: TestScope,
    val script: MediaScript = MediaScript(),
    val faults: FaultPlan = FaultPlan.None,
    config: PlayerConfig = PlayerConfig(),
    val ledger: LeakLedger = LeakLedger(),
    val renderer: RecordingRenderer? = RecordingRenderer(),
    parent: Job? = scope.backgroundScope.coroutineContext[Job],
    /** Turns on [ScriptedSink.publish]. Off by default; see that parameter for why. */
    publishesSinkEvents: Boolean = false,
    /** What the scripted device claims it is holding, for the stats that report it. */
    sinkLatencyNanos: Long = 0L,
    /** The platform effect handle the scripted device claims while open. Null on every platform but Android. */
    sinkSessionId: Int? = null,
    /** The format the scripted device answers every open with. Null accepts what was asked. */
    sinkAccepts: io.github.yuroyami.kiteplayer.spi.AudioFormat? = null,
    /** The output modes the scripted device can open, or null for one that reports none (#1008). */
    sinkOutputModes: Set<AudioOutputMode>? = null,
    /** The dispatcher every engine worker runs on, over the test's own scheduler. */
    engineDispatcher: (TestCoroutineScheduler) -> CoroutineDispatcher = { StandardTestDispatcher(it) },
    /**
     * A lane of its own for the session release at close, as a platform gives it, or null to keep it
     * on [engineDispatcher] with every other lane.
     */
    releaseDispatcher: CoroutineContext? = null,
    /** A raster lane of its own, which a test can hold back, or null to keep it with every other lane. */
    rasterDispatcher: CoroutineContext? = null,
    /** A video decode lane of its own, which a test can hold back, or null to keep it with every other lane. */
    videoDecodeDispatcher: CoroutineContext? = null,
    /** How long a close waits for the release before it reports a compromised runtime: production's ten seconds. */
    closeDeadline: Duration = 10.seconds,
    /** Whether the core acts as in a browser, which owns every connection (#703). */
    browserOwnsSockets: Boolean = false,
    /** What the device failed to decode, which players of one app share (#1791). */
    decodeLimits: io.github.yuroyami.kiteplayer.internal.DecodeLimits = io.github.yuroyami.kiteplayer.internal.DecodeLimits(),
    /** What each network carried, which players of one app share (#1694). */
    networkSpeeds: io.github.yuroyami.kiteplayer.internal.NetworkSpeeds = io.github.yuroyami.kiteplayer.internal.NetworkSpeeds(),
    /** What the system says about the memory (#1696). */
    deviceMemory: io.github.yuroyami.kiteplayer.internal.DeviceMemory = io.github.yuroyami.kiteplayer.internal.DeviceMemory.Unknown,
) {
    val scheduler: TestCoroutineScheduler = scope.testScheduler
    val clock: VirtualClock = VirtualClock(scheduler)

    /** One trace shared by the device, the decoders and the cursor, so the seek order is observable. */
    val trace: ScriptTrace = ScriptTrace()
    val backend: ScriptedBackend = ScriptedBackend(script, ledger, faults, trace, clock)
    val sink: ScriptedSink = ScriptedSink(
        accepts = sinkAccepts,
        faults = faults,
        trace = trace,
        publishesEvents = publishesSinkEvents,
        latencyNanosAnswer = sinkLatencyNanos,
        sessionIdAnswer = sinkSessionId,
        outputModes = sinkOutputModes,
    )
    val output: ScriptedOutput = ScriptedOutput(clock, sink)

    val core: PlaybackCore = PlaybackCore(
        config = config,
        backend = backend,
        output = output,
        dispatchers = PlaybackDispatchers.sharing(engineDispatcher(scheduler)).let { shared ->
            if (releaseDispatcher == null) shared else object : PlaybackDispatchers by shared {
                override val release: CoroutineContext get() = releaseDispatcher
            }
        }.let { shared ->
            if (rasterDispatcher == null) shared else object : PlaybackDispatchers by shared {
                override val raster: CoroutineContext get() = rasterDispatcher
            }
        }.let { shared ->
            if (videoDecodeDispatcher == null) shared else object : PlaybackDispatchers by shared {
                override val videoDecode: CoroutineContext get() = videoDecodeDispatcher
            }
        },
        closeDispatchers = false,
        closeDeadline = closeDeadline,
        recordTransitions = true,
        browserOwnsSockets = browserOwnsSockets,
        decodeLimits = decodeLimits,
        networkSpeeds = networkSpeeds,
        deviceMemory = deviceMemory,
        // Under the test's own background lifetime, so a test that fails an assertion before it closes
        // still leaves no worker running. Without it, one failed assertion leaves five loops on the
        // scheduler and the test framework drains them for ever.
        parent = parent,
    )

    /** The names of the handlers as they actually ran, once recording is switched on. */
    val handlerTrace: MutableList<String> = mutableListOf()

    /** Everything the session announced, in order. */
    val events: MutableList<PlayerEvent> = mutableListOf()

    /**
     * The device's own pull loop.
     *
     * In the background scope so it stops with the test rather than keeping it alive, and held here so a
     * campaign that runs a hundred sessions in one test can let each one go rather than accumulate a
     * hundred idle devices.
     */
    private val device: Job = scope.backgroundScope.launch { sink.runDevice(clock) }

    init {
        scope.backgroundScope.launch { core.events.collect { events += it } }
    }

    val source: ScriptedSource get() = backend.sessions.last().scriptedSource

    val session: ScriptedSession get() = backend.sessions.last()

    fun recordHandlers() {
        core.onHandlerRun = { handlerTrace += it }
    }

    fun stopRecordingHandlers() {
        core.onHandlerRun = null
    }

    /** Attaches the harness renderer, if it has one. */
    suspend fun attachRenderer() {
        renderer?.let { core.attachRenderer(it) }
    }

    suspend fun open(uri: String = "scripted://media") {
        core.open(MediaItem(uri))
    }

    /**
     * Opens an item whose bytes come from [io], which is what puts the engine's byte cache in the
     * path. A plain path opens on the backend's own protocol and the cache never sees a byte.
     */
    suspend fun openThroughIo(io: suspend () -> io.github.yuroyami.kiteplayer.MediaIo) {
        attachRenderer()
        core.open(MediaItem("scripted://media", io = io))
    }

    /** Opens with the renderer already attached, which is what a real caller does. */
    suspend fun openWithRenderer(uri: String = "scripted://media") {
        attachRenderer()
        open(uri)
    }

    suspend fun close() {
        core.closeAndAwait()
        device.cancel()
    }

    fun stopDevice() {
        device.cancel()
    }

    /** Lets virtual time pass while the session runs. */
    suspend fun run(duration: Duration) {
        delay(duration)
    }
}
