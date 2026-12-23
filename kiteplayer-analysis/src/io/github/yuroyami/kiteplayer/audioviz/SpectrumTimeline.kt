@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class, ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicReference
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * Bounded analysis history aligned to the audible media clock.
 *
 * One thread pushes; any thread reads or resets. Reset replaces the whole history, so work already
 * publishing into the retired history cannot return to the new one. Each atomic slot carries its
 * sequence number: a wrapped slot cannot be mistaken for the older entry a reader was examining.
 */
@AudioVizAuthoringApi
public class SpectrumTimeline(public val capacity: Int = 128) {
    init {
        require(capacity in 2..1024) { "capacity must be in 2..1024, was $capacity" }
    }

    private class Entry(val sequence: Long, val frame: SpectrumFrame, val bytes: Long)
    private data class Head(
        val first: Long = 0L,
        val next: Long = 0L,
        val bytes: Long = 0L,
        val evicted: Long = 0L,
        val oversized: Long = 0L,
    )
    private class History(val generation: Generation, val revision: Long, val capacity: Int) {
        val events = AudioEventHistory(generation, revision)
        val structure = structureHistory(generation, revision)
        // Allocation belongs to the first analysis publication, never the tap's reset callback.
        @Volatile var slots: AtomicArray<Entry?>? = null
        val head = AtomicReference(Head())

        fun entry(sequence: Long): Entry? {
            if (sequence < 0) return null
            val entry = slots?.loadAt((sequence % capacity).toInt())
            return entry?.takeIf { it.sequence == sequence }
        }
        fun frame(sequence: Long): SpectrumFrame? = entry(sequence)?.frame
    }

    /**
     * The history that is heard, and behind it those that were written ahead of the sound: after a
     * join or a hole, the analysis goes on in a new history while the old one still plays (#1113).
     * Readers use the first and writers the one of their generation, so the two never mix.
     */
    private val histories = AtomicReference(listOf(History(Generation.Initial, 0L, capacity)))

    private fun heard(): History = histories.load().first()

    // The last position [follow] was given, to tell a step back from a hole.
    @Volatile private var lastMicros = Long.MIN_VALUE

    // A song map belongs to the track, so it survives the history resets of a seek.
    private val songMap = AtomicReference<SongMapEvents?>(null)

    /** The continuous audio timeline this history accepts. */
    public val generation: Generation get() = heard().generation

    /** Local continuity identity. Also changes on a dropped visual block or an analysis reset. */
    public val revision: Long get() = heard().revision

    /** Bounded event retention and detection-completion diagnostics for the current history. */
    public val eventStats: AudioEventHistoryStats get() = heard().events.stats

    /** Structural event retention and the structural watermark for the current history. */
    public val structureEventStats: AudioEventHistoryStats get() = heard().structure.stats

    /**
     * Installs the structural events of a song map for the current track, or removes them with
     * null. The caller replaces or removes the map when the track changes; a seek keeps it.
     */
    internal fun installSongMap(map: SongMapEvents?) {
        songMap.store(map)
    }

    /** Current feature retention, including evictions by count, media time or payload size. */
    public val historyStats: SpectrumHistoryStats get() {
        val head = heard().head.load()
        return SpectrumHistoryStats((head.next - head.first).toInt(), head.bytes, MAX_PAYLOAD_BYTES,
            RETENTION_MICROS, head.evicted, head.oversized)
    }

    /** A new independent consumer, initially discarding events at or before its first sample time. */
    public fun eventCursor(): AudioEventCursor = AudioEventCursor {
        val history = heard()
        EventSources(history.events, history.structure, songMap.load())
    }

    /** Publishes only frames matching both [generation] and [revision] of this history. */
    public fun push(frame: SpectrumFrame) {
        push(heard(), frame)
    }

    internal class Publication(val revision: Long, val push: (SpectrumFrame) -> Boolean)

    /** A publisher cannot write into a replacement history, even when its audio generation repeats. */
    internal fun publisher(generation: Generation = this.generation): Publication {
        val history = histories.load().lastOrNull { it.generation == generation }
            ?: return Publication(-1L) { false }
        return Publication(history.revision) { frame -> kept(history) && push(history, frame) }
    }

    private fun kept(history: History): Boolean = histories.load().any { it === history }

    private fun push(history: History, frame: SpectrumFrame): Boolean {
        if (!frame.hasTimestamp || frame.generation != history.generation || frame.analysisRevision != history.revision) return false
        val old = history.head.load()
        val sequence = old.next
        val last = history.frame(sequence - 1)
        if (last != null && frame.ptsMicros < last.ptsMicros) return false
        val bytes = frame.retainedPayloadBytes
        if (bytes > MAX_PAYLOAD_BYTES) {
            history.head.store(old.copy(oversized = old.oversized + 1))
            return false
        }
        if (frame.availability == AnalysisAvailability.Ready) {
            // Both batches are checked before either is published, so a frame lands whole or not at all.
            val transient = frame.detections
            val structural = frame.structure
            if (transient != null && !history.events.accepts(transient)) return history.events.reject()
            if (structural != null && !history.structure.accepts(structural)) return history.structure.reject()
            transient?.let { history.events.commit(it) }
            structural?.let { history.structure.commit(it) }
        }
        val slots = history.slots ?: AtomicArray<Entry?>(capacity) { null }.also { history.slots = it }
        var first = old.first
        var retainedBytes = old.bytes
        var evicted = old.evicted
        val earliest = if (frame.ptsMicros < Long.MIN_VALUE + RETENTION_MICROS) Long.MIN_VALUE else frame.ptsMicros - RETENTION_MICROS
        while (first < sequence) {
            val oldest = checkNotNull(history.entry(first))
            if (sequence - first < capacity && retainedBytes + bytes <= MAX_PAYLOAD_BYTES && oldest.frame.ptsMicros >= earliest) break
            retainedBytes -= oldest.bytes
            slots.storeAt((first % capacity).toInt(), null)
            first++
            evicted++
        }
        slots.storeAt((sequence % capacity).toInt(), Entry(sequence, frame, bytes))
        history.head.store(Head(first, sequence + 1, retainedBytes + bytes, evicted, old.oversized))
        return kept(history)
    }

    /** Newest retained analysis at or before [ptsMicros], expiring after 100 ms without new data. */
    public fun at(ptsMicros: Long): SpectrumFrame? {
        val history = heard()
        val frame = beforeAndAfter(history, ptsMicros).first ?: return null
        return frame.takeIf { heard() === history && ptsMicros - it.ptsMicros <= MAX_HOLD_MICROS }
    }

    /**
     * Actual, already analysed audio [seconds] ahead. Null beyond the available horizon or across a
     * gap; a past frame never substitutes for an unavailable future. Invalid offsets return null.
     */
    public fun ahead(ptsMicros: Long, seconds: Float): SpectrumFrame? {
        if (!seconds.isFinite() || seconds < 0f) return null
        val history = heard()
        val newest = history.frame(history.head.load().next - 1) ?: return null
        val offset = (seconds.toDouble() * 1_000_000.0).toLong()
        if (offset > 0 && ptsMicros > Long.MAX_VALUE - offset) return null
        val at = ptsMicros + offset
        if (at > newest.ptsMicros) return null
        return interpolate(history, at).takeIf { heard() === history }
    }

    /** Contiguous ready media seconds ahead, stopping at missing data or a gap over 100 ms. */
    public fun availableAheadSeconds(ptsMicros: Long): Float {
        val history = heard()
        if (interpolate(history, ptsMicros) == null) return 0f
        val head = history.head.load()
        var through = ptsMicros
        for (sequence in head.first until head.next) {
            val frame = history.frame(sequence) ?: return 0f
            if (frame.ptsMicros <= ptsMicros) continue
            if (frame.availability != AnalysisAvailability.Ready || frame.ptsMicros - through > MAX_HOLD_MICROS) break
            through = frame.ptsMicros
        }
        return if (heard() !== history) 0f else (through - ptsMicros) / 1_000_000f
    }

    /**
     * Next retained or mapped event of [kind] strictly after [ptsMicros], from any source, preserving
     * its original identity. Live structural confirmations lie in the past and rarely qualify.
     */
    public fun nextEvent(ptsMicros: Long, kind: AudioEventKind): AudioEvent? {
        val history = heard()
        var next: AudioEvent? = null
        for (events in arrayOf(history.events, history.structure)) {
            val head = events.snapshot
            for (sequence in head.nextSequence - 1 downTo head.firstSequence) {
                val candidate = events.event(sequence) ?: return null
                if (candidate.detection.ptsMicros <= ptsMicros) break
                if (candidate.detection.kind == kind &&
                    (next == null || candidate.detection.ptsMicros < next.detection.ptsMicros)) next = candidate
            }
        }
        songMap.load()?.let { map ->
            var index = map.firstAfter(ptsMicros)
            while (index < map.detections.size) {
                val detection = map.detections[index]
                if (next != null && detection.ptsMicros >= next.detection.ptsMicros) break
                if (detection.kind == kind) {
                    next = AudioEvent(history.generation, history.revision, index.toLong(), detection, AudioEventSource.SongMap)
                    break
                }
                index++
            }
        }
        return next.takeIf { heard() === history }
    }

    /** Seconds until the next retained onset, or -1 when none has been observed. */
    public fun nextOnsetSeconds(ptsMicros: Long): Float {
        val history = heard()
        val events = history.events.snapshot
        var soonest: Long? = null
        for (sequence in events.nextSequence - 1 downTo events.firstSequence) {
            val candidate = history.events.event(sequence)?.detection ?: return -1f
            if (candidate.ptsMicros <= ptsMicros) break
            if (candidate.kind == AudioEventKind.Onset) soonest = candidate.ptsMicros
        }
        val head = history.head.load()
        val end = head.next
        for (index in end - 1 downTo head.first) {
            val candidate = history.frame(index) ?: break
            if (candidate.ptsMicros <= ptsMicros) break
            // Author-created legacy frames may have no timestamped detection batch.
            if (candidate.detections == null && candidate.availability == AnalysisAvailability.Ready && candidate.beat > 0f) {
                soonest = minOf(soonest ?: candidate.ptsMicros, candidate.ptsMicros)
            }
        }
        return if (heard() !== history) -1f else soonest?.let { (it - ptsMicros) / 1_000_000f } ?: -1f
    }

    /** Continuous interpolation within one generation; unavailable data expires after 100 ms. */
    public fun interpolated(ptsMicros: Long): SpectrumFrame? {
        val history = heard()
        return interpolate(history, ptsMicros).takeIf { heard() === history }
    }

    private fun beforeAndAfter(history: History, at: Long): Pair<SpectrumFrame?, SpectrumFrame?> {
        val head = history.head.load()
        val end = head.next
        var after: SpectrumFrame? = null
        for (index in end - 1 downTo head.first) {
            val frame = history.frame(index) ?: return null to null
            if (frame.ptsMicros <= at) return frame to after
            after = frame
        }
        return null to after
    }

    private fun interpolate(history: History, at: Long): SpectrumFrame? {
        val (before, after) = beforeAndAfter(history, at)
        val earlier = before ?: return null
        if (earlier.availability != AnalysisAvailability.Ready) return null
        if (at - earlier.ptsMicros > MAX_HOLD_MICROS) return null
        val later = after ?: return earlier
        val span = later.ptsMicros - earlier.ptsMicros
        if (span <= 0L || at == earlier.ptsMicros) return earlier
        if (later.availability != AnalysisAvailability.Ready) return null
        if (earlier.analysisRevision != later.analysisRevision) return null
        if (span > MAX_HOLD_MICROS) return null
        return earlier.blend(later, (at - earlier.ptsMicros).toFloat() / span)
    }

    /**
     * Scalar event projection over `(previousPtsMicros, ptsMicros]`. Continuous features are
     * interpolated. This compatibility projection retains the strongest hit of each kind and does
     * not preserve event multiplicity. It must not be used to count events.
     */
    public fun sample(ptsMicros: Long, previousPtsMicros: Long): SpectrumFrame? {
        val history = heard()
        val frame = interpolate(history, ptsMicros) ?: return null
        val from = if (previousPtsMicros > ptsMicros) ptsMicros else previousPtsMicros
        var beat = 0f
        var kick = 0f
        var snare = 0f
        var hat = 0f
        var strength = 0f
        var drop = false
        val events = history.events.snapshot
        for (sequence in events.nextSequence - 1 downTo events.firstSequence) {
            val candidate = history.events.event(sequence)?.detection ?: return null
            if (candidate.ptsMicros <= from) break
            if (candidate.ptsMicros > ptsMicros) continue
            when (candidate.kind) {
                AudioEventKind.Onset -> if (candidate.isHit) {
                    beat = maxOf(beat, candidate.strength)
                    strength = maxOf(strength, candidate.strength)
                }
                AudioEventKind.LowTransient -> if (candidate.isHit) kick = maxOf(kick, candidate.strength)
                AudioEventKind.BodyTransient -> if (candidate.isHit) snare = maxOf(snare, candidate.strength)
                AudioEventKind.HighTransient -> if (candidate.isHit) hat = maxOf(hat, candidate.strength)
                AudioEventKind.EnergyRise -> drop = true
                AudioEventKind.Drop -> drop = true
                AudioEventKind.SectionBoundary, AudioEventKind.Breakdown -> Unit
            }
        }
        val head = history.head.load()
        val end = head.next
        for (index in end - 1 downTo head.first) {
            val candidate = history.frame(index) ?: break
            if (candidate.analysisRevision != frame.analysisRevision) break
            if (candidate.ptsMicros <= from) break
            if (candidate.detections != null || candidate.availability != AnalysisAvailability.Ready) continue
            if (candidate.ptsMicros <= ptsMicros) {
                beat = maxOf(beat, candidate.beat)
                kick = maxOf(kick, candidate.kick)
                snare = maxOf(snare, candidate.snare)
                hat = maxOf(hat, candidate.hat)
                strength = maxOf(strength, candidate.onsetStrength)
                drop = drop || candidate.drop
            }
        }
        return frame.withEvents(beat, kick, snare, hat, strength, drop).takeIf { heard() === history }
    }

    /** The newest retained analysis, without alignment. */
    public fun newest(): SpectrumFrame? {
        val history = histories.load().lastOrNull { it.head.load().next > 0L } ?: return null
        return history.frame(history.head.load().next - 1).takeIf { kept(history) }
    }

    public fun clear() {
        reset(generation)
    }

    /** Retires history and advances [revision]. An older audio generation is ignored. */
    public fun reset(generation: Generation) {
        while (true) {
            val old = histories.load()
            if (generation < old.last().generation) return
            if (histories.compareAndSet(old, listOf(old.after(generation)))) return
        }
    }

    /**
     * Opens a new history for the sound of [generation] that plays right after what is written for
     * it so far, or after the newest generation. The history before it stays readable until [follow]
     * finds that the sound has left it.
     */
    internal fun continueWith(generation: Generation) {
        while (true) {
            val old = histories.load()
            if (generation < old.first().generation) return
            // A hole in the old song can still be found after the next one has joined.
            val at = old.indexOfLast { it.generation <= generation } + 1
            // Nothing of a history that is empty so far would be missed.
            val kept = old.filter { it === old.first() || it.head.load().next > 0L || it.generation != generation }
            val place = at - (old.size - kept.size)
            val all = kept.subList(0, place) + old.after(generation) + kept.subList(place, kept.size)
            // More waiting histories than this is a stream of nothing but holes.
            val fits = if (all.size > MOST_HISTORIES) all.takeLast(MOST_HISTORIES) else all
            if (histories.compareAndSet(old, fits)) return
        }
    }

    private fun List<History>.after(generation: Generation) = History(generation, maxOf { it.revision } + 1, capacity)

    /** Moves on to the history that the sound of [generation] at [ptsMicros] belongs to. Any reader calls it before a frame. */
    @KitePlayerInternalApi
    @HiddenFromObjC
    public fun follow(generation: Generation, ptsMicros: Long) {
        val before = lastMicros
        lastMicros = ptsMicros
        while (true) {
            val all = histories.load()
            if (all.size == 1) return
            val left = if (all[0].generation != generation) {
                all.any { it.generation == generation }
            } else {
                all[1].generation == generation && passed(all[0], all[1], ptsMicros, before)
            }
            if (!left) return
            val _ = histories.compareAndSet(all, all.drop(1))
        }
    }

    /** Whether the sound at [at] has left [first] for [next], which follows it in one song after a hole or an overlap. */
    private fun passed(first: History, next: History, at: Long, before: Long): Boolean {
        val start = next.frame(next.head.load().first)?.ptsMicros ?: return false
        val end = first.frame(first.head.load().next - 1)?.ptsMicros ?: return true
        if (at > end) return at >= start
        // The sound stepped back to where the next history starts.
        return start <= at && at < before - MAX_HOLD_MICROS
    }
}

private const val MAX_HOLD_MICROS = 100_000L
private const val MOST_HISTORIES = 4
// The picture samples the analysis at the heard position, which trails the decode by the output
// buffer and the output's reported latency. Two seconds blanked the picture behind an output that
// reports more, an AirPlay speaker among them, so five are kept (#963).
private const val RETENTION_MICROS = 5_000_000L
private const val MAX_PAYLOAD_BYTES = 8 * 1024 * 1024L
