@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.runtime.Composable
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import io.github.yuroyami.kiteplayer.AudioTap
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

/** One shared analysis worker. The playback tap only validates, copies and signals bounded work. */
internal class AudioVizFeed(
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    pcmQueue: AudioPcmQueue = AudioPcmQueue(),
    private val clock: MonotonicClock = MonotonicClock.System,
) : AudioTap, AutoCloseable, SongMapTarget {
    /** [before] is the epoch whose sound plays right up to this one's: its queued blocks still count (#1113). */
    private class Epoch(
        val generation: Generation,
        val revision: Long,
        before: Epoch? = null,
        /** The map of the song this epoch is no longer about. The scanner removes it only when the join is heard (#1473). */
        val leftMap: MapInstall? = null,
    ) {
        // One step back only. A song shorter than the queue is not worth a chain of them.
        val before: Epoch? = before?.let { if (it.before == null) it else Epoch(it.generation, it.revision, leftMap = it.leftMap) }

        fun sameAs(other: Epoch): Boolean = generation == other.generation && revision == other.revision

        fun covers(other: Epoch): Boolean = sameAs(other) || before?.sameAs(other) == true

        fun of(slot: AudioPcmQueue.Slot): Epoch? = when {
            slot.generation == generation && slot.revision == revision -> this
            before != null && slot.generation == before.generation && slot.revision == before.revision -> before
            else -> null
        }
    }

    val timeline = SpectrumTimeline(TIMELINE_CAPACITY)

    /** The surfaces that draw from this feed, each with the outputs its drawings read (#949). */
    private val demands = AtomicReference(emptyArray<AnalyserDemand>())

    /** Whether a view draws this sound now. */
    private val watched = MutableStateFlow(false)

    /**
     * Whether the item has a picture of its own. The sound of a film is analysed only while a view
     * draws it, because nobody sees the result otherwise (#1124).
     */
    private val pictured = AtomicBoolean(false)

    /** What the analyser fills with no view: everything for a caller that reads the timeline itself, nothing for a player. */
    var unwatchedOutputs: Int = AnalyserOutputs.ALL
    private val epoch = AtomicReference(Epoch(Generation.Initial, 0L))
    private val closed = AtomicBoolean(false)
    private val queue = AtomicReference<AudioPcmQueue?>(pcmQueue)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineName("audioviz-analysis"))
    val stats = AudioAnalysisStats(pcmQueue.reservedBytes) { queue.load()?.pendingNanos ?: 0L }

    // One writer, the audio feed. A run of rejected blocks publishes one reset, not one per retry.
    private var gapOpen = false

    // Only the analysis coroutine owns these fields and every analyser buffer.
    private var handled: Epoch? = null
    private var analyzer: SpectrumAnalyzer? = null
    private var format: AudioFormat? = null
    private var expectedMicros: Long? = null

    // A song map handed over by the scanner, applied and verified on the analysis worker only.
    private val pendingMap = AtomicReference<MapInstall?>(null)
    private var appliedMap: MapInstall? = null
    private var verification: MapVerification? = null

    /** Which items a background scan may read. The newest view to configure it sets it. */
    val scanPolicy = AtomicReference(SongScanPolicy.Default)

    /** Where finished maps are kept between runs. The newest view to configure it sets it. */
    val mapStore = AtomicReference(SongMapStore.None)
    private val scanStarted = AtomicBoolean(false)

    /** Moves whenever [scanPolicy] changes what it allows, so the scanner looks again (#289). */
    private val policyVersion = MutableStateFlow(0L)

    /**
     * Sets the scan policy and the map store. A policy that allows the same kinds of item as the
     * current one changes nothing, so a view that builds a new policy on every composition does
     * not restart a scan. A new store takes the next write.
     */
    fun configureScan(policy: SongScanPolicy, store: SongMapStore) {
        val old = scanPolicy.exchange(policy)
        mapStore.store(store)
        val same = old.localFiles == policy.localFiles && old.network == policy.network &&
            old.customReaders == policy.customReaders
        if (!same) policyVersion.value++
    }

    /** Hands a finished map to the analysis worker, or removes the current one with null. Any thread. */
    override fun install(install: MapInstall?) {
        pendingMap.store(install)
        wake.trySend(Unit)
    }

    /** Starts following [source] for song scans, once, for as long as this feed lives. */
    fun startSongScan(source: SongScanSource, scanDispatcher: CoroutineDispatcher = songScanDispatcher) {
        if (!scanStarted.compareAndSet(false, true) || closed.load()) return
        // A film is a target only while a view draws its sound (#1124).
        val wanted = object : SongScanSource by source {
            override val targets = combine(source.targets, watched) { target, shown ->
                pictured.store(target?.pictured == true)
                target?.takeIf { !it.pictured || shown }
            }
        }
        SongScanner(
            wanted, this, { scanPolicy.load() }, scanDispatcher,
            store = { mapStore.load() },
            policyChanges = policyVersion,
        ).start(scope)
    }

    private val worker = scope.launch {
        try {
            for (signal in wake) {
                val pending = queue.load() ?: break
                var batch = 0
                while (!closed.load()) {
                    val slot = pending.peek() ?: break
                    try {
                        epoch.load().of(slot)?.let { process(slot, it) }
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        val _ = stats.failures.fetchAndAdd(1L)
                        handled = null
                        analyzer = null
                        expectedMicros = null
                        timeline.reset(epoch.load().generation)
                        val _ = stats.resets.fetchAndAdd(1L)
                    } finally {
                        pending.release(slot)
                    }
                    if (++batch == 4) {
                        batch = 0
                        yield()
                    }
                }
            }
        } finally {
            analyzer = null
            format = null
            handled = null
            expectedMicros = null
        }
    }

    val isClosed: Boolean get() = closed.load()
    internal suspend fun awaitClosed() { worker.join() }

    override fun onAudio(pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) {
        onAudio(epoch.load().generation, pts, interleaved, frames, format)
    }

    override fun onAudio(generation: Generation, pts: Pts, interleaved: FloatArray, frames: Int, format: AudioFormat) {
        if (frames == 0 || closed.load()) return
        if (pictured.load() && demands.load().isEmpty()) return
        var current = epoch.load()
        if (generation < current.generation) return
        if (generation > current.generation) current = resetEpoch(generation)
        val pending = queue.load() ?: return
        val started = clock.nanos()
        val result = if (format.channels > 64 || format.sampleRate !in 1_000..768_000) AudioPcmQueue.Offer.Invalid else
            pending.offer(current.generation, current.revision, pts.micros, interleaved, frames, format, afterHole = gapOpen)
        if (result == AudioPcmQueue.Offer.Accepted) {
            val _ = stats.copies.fetchAndAdd(1L)
            gapOpen = false
        } else {
            val _ = stats.drops.fetchAndAdd(1L)
            val _ = stats.droppedFrames.fetchAndAdd(frames.coerceAtLeast(0).toLong())
            if (result == AudioPcmQueue.Offer.Invalid) { val _ = stats.invalid.fetchAndAdd(1L) }
            // Only this block is lost. The queued blocks are the sound heard first after a seek, and
            // retiring them with a new epoch threw their analysis away whenever the decoder's burst
            // outran the worker, as at double speed, where 200 ms of output is 400 ms of media (#962).
            // The next block that fits starts after the hole, and the worker starts over there.
            gapOpen = true
        }
        // Wake even after a drop so the worker releases queued data from the retired local epoch.
        wake.trySend(Unit)
        val elapsed = (clock.nanos() - started).coerceAtLeast(0L)
        val _ = stats.copyTime.fetchAndAdd(elapsed)
        stats.copyMax.store(maxOf(stats.copyMax.load(), elapsed))
    }

    override fun onDiscontinuity() {
        onDiscontinuity(epoch.load().generation.next())
    }

    override fun onDiscontinuity(generation: Generation) {
        if (closed.load()) return
        resetEpoch(generation)
        wake.trySend(Unit)
    }

    override fun onContinuation(generation: Generation, sameItem: Boolean) {
        if (closed.load()) return
        resetEpoch(generation, stillHeard = true, newSong = !sameItem)
        wake.trySend(Unit)
    }

    /**
     * Starts [generation]. With [stillHeard], what is analysed and queued so far keeps its place in
     * front of it. With [newSong], the map installed now is the last song's.
     */
    private fun resetEpoch(generation: Generation, stillHeard: Boolean = false, newSong: Boolean = false): Epoch {
        while (true) {
            val old = epoch.load()
            if (generation < old.generation) return old
            val leftMap = if (newSong) pendingMap.load() else if (stillHeard) old.leftMap else null
            val next = Epoch(generation, old.revision + 1L, if (stillHeard) old else null, leftMap)
            if (epoch.compareAndSet(old, next)) {
                if (stillHeard) timeline.continueWith(generation) else timeline.reset(generation)
                val _ = stats.resets.fetchAndAdd(1L)
                return next
            }
        }
    }

    private fun process(slot: AudioPcmQueue.Slot, current: Epoch) {
        val started = clock.nanos()
        val nextFormat = checkNotNull(slot.format)
        val jumped = slot.afterHole || (expectedMicros?.let { abs(slot.ptsMicros - it) > JUMP_MICROS } ?: false)
        var active = analyzer
        if (active == null || handled?.sameAs(current) != true || nextFormat != format || jumped) {
            // What was analysed before a hole in the sound is still to be heard, so it stays (#1113).
            // A new format starts clean. A new epoch opened its history as it began.
            if (handled?.sameAs(current) == true) {
                if (nextFormat == format) timeline.continueWith(current.generation) else timeline.reset(current.generation)
            }
            val _ = stats.resets.fetchAndAdd(1L)
            // A map that is about to change belongs to the song before, so its fixed reference is
            // let go before the reset, which then starts the causal reference again at 0.01. The
            // old order kept it through the reset and handed its level to the next song (#956).
            // After a gapless join the old map is still installed, so the epoch names it (#1473).
            val left = appliedMap != null && appliedMap === current.leftMap
            if (left) verification = null
            if (left || pendingMap.load() !== appliedMap) active?.setSongReferencePower(null)
            active = if (active != null && nextFormat == format) active.apply { reset() }
                else newAnalyzer(nextFormat.sampleRate)
            val publication = timeline.publisher(current.generation)
            active.generation = current.generation
            active.analysisRevision = publication.revision
            val owner = active
            active.onAnalysis = { frame ->
                if (!closed.load() && epoch.load().covers(current)) {
                    verify(frame, owner)
                    if (publication.push(frame)) { val _ = stats.analyses.fetchAndAdd(1L) }
                }
            }
            // The newest map first, then the reference of whatever map now applies: a new analyser
            // starts from the causal reference unless a map is applied.
            applyMap(active)
            active.setSongReferencePower(appliedMap?.takeIf { it !== current.leftMap }?.map?.referencePower)
            analyzer = active
            format = nextFormat
            handled = current
        }
        applyMap(active)
        active.outputs = wantedOutputs()
        // The analyser limits every sample as it reads it, and counts the ones it changed.
        val sanitised = active.sanitizedSamples
        active.feed(slot.samples, slot.frames, nextFormat, slot.ptsMicros)
        if (active.sanitizedSamples > sanitised) { val _ = stats.sanitized.fetchAndAdd(active.sanitizedSamples - sanitised) }
        expectedMicros = slot.ptsMicros + slot.frames * 1_000_000L / nextFormat.sampleRate
        val _ = stats.analysisTime.fetchAndAdd((clock.nanos() - started).coerceAtLeast(0L))
    }

    /** Worker only: brings the applied map up to the newest one the scanner handed over. */
    private fun applyMap(analyzer: SpectrumAnalyzer) {
        val pending = pendingMap.load()
        if (pending === appliedMap) return
        appliedMap = pending
        verification = pending?.let { MapVerification(it.map) }
        analyzer.setSongReferencePower(pending?.map?.referencePower)
        timeline.installSongMap(pending?.let { SongMapEvents.from(it.identity, it.map) })
    }

    /** Worker only: compares live programme levels with the applied map and withdraws a map that disagrees. */
    private fun verify(frame: SpectrumFrame, analyzer: SpectrumAnalyzer) {
        val check = verification ?: return
        val install = appliedMap ?: return
        if (check.observe(frame) != MapVerification.Verdict.Rejected) return
        verification = null
        appliedMap = null
        val _ = pendingMap.compareAndSet(install, null)
        analyzer.setSongReferencePower(null)
        timeline.installSongMap(null)
        val _ = stats.rejectedMaps.fetchAndAdd(1L)
        install.onRejected()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        resetEpoch(epoch.load().generation)
        queue.store(null)
        wake.close()
        scope.cancel()
    }

    /** A say in what the analyser fills, for one surface. Release it when the surface leaves. */
    fun demand(): AnalyserDemand {
        val demand = AnalyserDemand(this)
        while (true) {
            val old = demands.load()
            if (demands.compareAndSet(old, old + demand)) {
                watched.value = true
                return demand
            }
        }
    }

    internal fun release(demand: AnalyserDemand) {
        while (true) {
            val old = demands.load()
            if (demand !in old) return
            if (demands.compareAndSet(old, old.filter { it !== demand }.toTypedArray())) {
                watched.value = demands.load().isNotEmpty()
                return
            }
        }
    }

    /**
     * The union of what every surface asks for, and [unwatchedOutputs] with no surface.
     */
    internal fun wantedOutputs(): Int {
        val all = demands.load()
        if (all.isEmpty()) return unwatchedOutputs
        var bits = 0
        for (demand in all) bits = bits or demand.outputs
        return bits
    }

    private fun newAnalyzer(rate: Int) = SpectrumAnalyzer(
        bandCount = BAND_COUNT,
        scopePoints = SCOPE_POINTS,
        sampleRate = rate,
    )
}

/**
 * What one surface's drawings read of the analyser, as [AnalyserOutputs] bits (#949). The surface
 * writes it on every drawn frame, and the feed reads it before each block of audio.
 */
internal class AnalyserDemand(private val feed: AudioVizFeed) : RememberObserver {
    @Volatile
    var outputs: Int = AnalyserOutputs.ALL

    fun release() {
        feed.release(this)
    }

    // Released by Compose, also for a composition that it started and never applied, for which a
    // disposal does not run (#1251).
    override fun onRemembered() = Unit
    override fun onForgotten() = release()
    override fun onAbandoned() = release()
}

/** The feed that the surfaces below report their drawings' needs to (#949). */
internal val LocalAnalyserFeed = compositionLocalOf<AudioVizFeed?> { null }

/** A demand on the feed above this surface, released when the surface leaves or the feed changes. */
@Composable
internal fun rememberAnalyserDemand(): AnalyserDemand? {
    val feed = LocalAnalyserFeed.current
    return remember(feed) { feed?.demand() }
}

internal const val BAND_COUNT = 40
internal const val SCOPE_POINTS = 256
// 5.12 s at the 10 ms hop, so the slot count does not cut the timeline's five seconds short (#963).
private const val TIMELINE_CAPACITY = 512
// Some container timestamps are quantised to milliseconds. Known dropped blocks reset explicitly.
private const val JUMP_MICROS = 2_000L
