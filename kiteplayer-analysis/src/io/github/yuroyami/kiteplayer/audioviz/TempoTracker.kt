package io.github.yuroyami.kiteplayer.audioviz

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.round

/** Causal pulse-rate and phase estimates. No meter, downbeat or phrase inference occurs here. */
internal class TempoTracker(private val analysesPerSecond: Float) {
    init { require(analysesPerSecond.isFinite() && analysesPerSecond > 0f) }

    private val historySize = (analysesPerSecond * 6f).toInt().coerceAtLeast(64)
    private val history = FloatArray(historySize)
    private val attacks = FloatArray(historySize)
    /** The filled history in time order, and the same less its mean. [estimate] writes both. */
    private val curve = FloatArray(historySize)
    private val centred = FloatArray(historySize)
    private var writeIndex = 0
    private var filled = 0
    private val shortestLag = (analysesPerSecond * 60f / FASTEST_BPM).toInt().coerceAtLeast(2)
    private val longestLag = (analysesPerSecond * 60f / SLOWEST_BPM).toInt().coerceAtMost(historySize / 2)
    private val scores = FloatArray((longestLag - shortestLag + 1).coerceAtLeast(1))
    private val folded = FloatArray(longestLag + 2)
    private var sinceEstimate = 0
    private var sinceAttack = Float.POSITIVE_INFINITY
    private var curveVariance = 0f
    private var phaseSupport = 0f
    private var gridCoverage = 0f
    private val lock = RhythmLock()

    /** Diagnostic candidate, retained after expiry. It is not permission to predict beats. */
    var bpm: Float = 0f
        private set
    /** Correlation support, not a probability of the tempo being correct. */
    var tempoConfidence: Float = 0f
        private set
    /** Phase alignment support, distinct from periodicity support and from event energy. */
    var confidence: Float = 0f
        private set
    var alternativeBpm: Float = 0f
        private set
    var alternativeConfidence: Float = 0f
        private set
    var revision: Long = 0L
        private set
    val usable: Boolean get() = lock.usable
    val remainingEvidenceSeconds: Float get() =
        (maxOf(1f, if (bpm > 0f) 120f / bpm else 1f) - sinceAttack).coerceAtLeast(0f)
    var beatPhase: Float = 0f
        private set
    var beatInSeconds: Float = -1f
        private set
    var beatTicked: Boolean = false
        private set

    // Compatibility accessors deliberately report unknown. A pulse counter is not musical meter.
    val barTicked: Boolean get() = false
    fun alignedBarPhase(): Float = 0f
    fun alignedPhrasePhase(): Float = 0f

    /** One uniformly spaced activation sample. [onsetStrength] indicates a detected attack. */
    fun feed(novelty: Float, onsetStrength: Float, deltaSeconds: Float) {
        val dt = deltaSeconds.takeIf { it.isFinite() && it > 0f } ?: return
        val attack = onsetStrength.isFinite() && onsetStrength > 0f
        sinceAttack = if (attack) 0f else sinceAttack + dt
        history[writeIndex] = if (novelty.isFinite()) novelty.coerceAtLeast(0f) else 0f
        attacks[writeIndex] = if (attack) 1f else 0f
        writeIndex = (writeIndex + 1) % historySize
        if (filled < historySize) filled++

        beatTicked = false
        if (bpm > 0f && evidenceFresh()) {
            val next = beatPhase + dt * bpm / 60f
            beatTicked = usable && next >= 1f
            beatPhase = next - floor(next)
        }
        if (++sinceEstimate >= (analysesPerSecond * 0.5f).toInt().coerceAtLeast(1)) {
            sinceEstimate = 0
            estimate()
        }
        if (!evidenceFresh()) {
            confidence = 0f
            tempoConfidence = 0f
            alternativeConfidence = 0f
        }
        lock.update(confidence, dt, valid = evidenceFresh() && bpm > 0f)
        if (!usable) beatTicked = false
        beatInSeconds = if (usable) (1f - beatPhase) * 60f / bpm else -1f
    }

    private fun evidenceFresh(): Boolean = sinceAttack <= maxOf(1f, if (bpm > 0f) 120f / bpm else 1f)

    private fun estimate() {
        if (filled < analysesPerSecond * 2f || longestLag <= shortestLag) return
        // Every step below reads the whole history many times, so it is put in time order once.
        val oldest = if (filled < historySize) 0 else writeIndex
        history.copyInto(curve, 0, oldest, filled)
        history.copyInto(curve, filled - oldest, 0, oldest)
        var mean = 0f
        for (index in 0 until filled) mean += curve[index]
        mean /= filled
        var variance = 0f
        for (index in 0 until filled) {
            val distance = curve[index] - mean
            centred[index] = distance
            variance += distance * distance
        }
        variance /= filled
        curveVariance = variance
        if (variance <= 1e-12f) {
            confidence = 0f
            tempoConfidence = 0f
            return
        }

        var best = 0f
        var bestLag = 0
        for (lag in shortestLag..longestLag) {
            val match = if (filled >= lag * 3) correlationAt(lag).coerceIn(0f, 1f) else 0f
            scores[lag - shortestLag] = match
        }
        for (lag in shortestLag..longestLag) {
            val index = lag - shortestLag
            val match = scores[index]
            if (match <= 0f || index > 0 && scores[index - 1] > match ||
                index < scores.lastIndex && scores[index + 1] > match) continue
            // A multiple of the pulse interval explains only a fraction of equal attacks.
            // The small prior cannot outweigh that missing evidence.
            val coverage = alignment(refineLag(lag), move = false)
            val perMinute = analysesPerSecond * 60f / lag
            var score = match * (0.5f + 0.5f * coverage) * tempoPreference(perMinute)
            if (bpm > 0f && abs(perMinute - bpm) < bpm * 0.06f) score *= HOLD
            if (score > best) { best = score; bestLag = lag }
        }
        if (bestLag == 0) {
            confidence = 0f
            tempoConfidence = 0f
            return
        }

        val pulseLag = refineLag(bestLag)
        val tatumLag = subdivision(pulseLag)
        val level = beatLevel(tatumLag)
        val candidate = (analysesPerSecond * 60f / (tatumLag * level)).coerceIn(SLOWEST_BPM, FASTEST_BPM)
        if (bpm > 0f && abs(candidate - bpm) > bpm * 0.08f) { lock.reset(); revision++ }
        bpm = if (bpm > 0f && abs(candidate - bpm) < bpm * 0.06f) bpm + (candidate - bpm) * 0.3f else candidate
        val period = analysesPerSecond * 60f / bpm
        val coverage = alignment(period, move = true)
        val beatLag = round(period).toInt().coerceIn(shortestLag, longestLag)
        var hits = 0f
        for (index in 0 until filled) hits += attacks[index]
        val expectedHits = filled / period
        val eventSupport = (hits / expectedHits.coerceAtLeast(1f)).coerceIn(0f, 1f)
        tempoConfidence = (scores[beatLag - shortestLag] / 0.65f).coerceIn(0f, 1f) * eventSupport
        confidence = tempoConfidence * phaseSupport * (maxOf(coverage, gridCoverage) / 0.5f).coerceIn(0f, 1f)
        alternativeBpm = 0f
        alternativeConfidence = 0f
        for (factor in listOf(0.5f, 2f)) {
            val alternate = bpm * factor
            if (alternate !in SLOWEST_BPM..FASTEST_BPM) continue
            val lag = round(analysesPerSecond * 60f / alternate).toInt()
            if (lag !in shortestLag..longestLag) continue
            val support = scores[lag - shortestLag] * eventSupport
            if (support > alternativeConfidence && support >= scores[beatLag - shortestLag] * 0.8f) {
                alternativeBpm = alternate
                alternativeConfidence = support.coerceIn(0f, 1f)
            }
        }
    }

    /** Fold activation into one period, preserving fractional lag. Returns explained activation. */
    private fun alignment(lag: Float, move: Boolean): Float {
        val count = kotlin.math.ceil(lag).toInt().coerceIn(2, folded.size)
        folded.fill(0f)
        var total = 0f
        for (index in 0 until filled) {
            val back = (filled - 1 - index).toFloat()
            val phase = back / lag - floor(back / lag)
            val bin = phase * count
            val lower = bin.toInt().coerceAtMost(count - 1)
            val value = curve[index]
            folded[lower] += value * (1f - (bin - lower))
            folded[(lower + 1) % count] += value * (bin - lower)
            total += value
        }
        if (total <= 1e-12f) { if (move) { phaseSupport = 0f; gridCoverage = 0f }; return 0f }
        var best = 0
        for (index in 1 until count) if (folded[index] > folded[best]) best = index
        val before = folded[(best + count - 1) % count]
        val here = folded[best]
        val after = folded[(best + 1) % count]
        var covered = 0f
        // About +/- 30 ms, independent of tempo. Only a concentration of activation supports phase.
        val radius = (analysesPerSecond * 0.03f * count / lag).toInt().coerceAtLeast(1)
        for (offset in -radius..radius) covered += folded[(best + offset + count) % count]
        if (move) {
            val alone = (radius * 2f + 1f) / count
            phaseSupport = ((covered / total - alone) / 0.45f).coerceIn(0f, 1f)
            gridCoverage = covered / total
            // A groove plays between its beats too: eighths, triplets, sixteenths. Activation on
            // an even subdivision of the beat, with the beat itself the strongest instant, is
            // the same grid and supports the phase as well. What chance alone would put on the
            // grid is taken away first, and the room left above it scales the requirement.
            for (parts in 2..4) {
                val chance = alone * parts
                if (chance > 0.75f) break
                var onGrid = 0f
                for (part in 0 until parts) {
                    val centre = round(best + part * count.toFloat() / parts).toInt()
                    for (offset in -radius..radius) onGrid += folded[((centre + offset) % count + count) % count]
                }
                val support = ((onGrid / total - chance) / (0.45f * (1f - chance) / (1f - alone))).coerceIn(0f, 1f)
                if (support > phaseSupport) {
                    phaseSupport = support
                    gridCoverage = onGrid / total
                }
            }
            val curve = before - 2f * here + after
            val shift = if (curve < -1e-12f) (0.5f * (before - after) / curve).coerceIn(-0.5f, 0.5f) else 0f
            val target = (best + shift) / count
            var error = target - beatPhase
            error -= round(error)
            // While acquiring no drawing is locked. Continuous clients perform their own handover.
            val next = beatPhase + error * if (usable) 0.25f else 1f
            beatPhase = next - floor(next)
        }
        return (covered / total).coerceIn(0f, 1f)
    }

    /**
     * How many pulses of [pulseLag] make the beat a listener taps: 1, 2 or 3, or 0.5 when the
     * pulse is two beats.
     *
     * The strongest periodicity of a groove is often its hats or its ride, on every eighth note,
     * and the accent curve's autocorrelation alone cannot tell that from a beat. Folded over two
     * or three pulses, a tapped beat stands out: the kick and the snare land on one pulse of the
     * group and mostly hats on the others. The reverse also happens: a slow pulse whose kick and
     * snare alternate is two beats, and its halfway point carries as much accent as its start.
     * Equal pulses, as from a click on every beat, stay the beat, so clean fast or slow pulse
     * evidence is never folded into a middle range.
     */
    private fun beatLevel(pulseLag: Float): Float {
        val pulseBpm = analysesPerSecond * 60f / pulseLag
        // The level already held needs a clear margin to give way, so a reading near a limit does
        // not flip the beat between two levels and reset the lock on each flip.
        fun held(perMinute: Float) = bpm > 0f && abs(perMinute - bpm) < bpm * 0.08f
        if (pulseBpm < DOUBLE_BELOW_BPM) {
            if (pulseBpm * 2f > DOUBLE_UP_TO_BPM) return 1f
            val split = dominance(pulseLag, 2)
            var limit = foldLimit(pulseBpm * 2f)
            if (held(pulseBpm)) limit += LEVEL_MARGIN else if (held(pulseBpm * 2f)) limit -= LEVEL_MARGIN
            return if (split >= limit) 0.5f else 1f
        }
        if (pulseBpm <= FOLD_ABOVE_BPM) return 1f
        // Of the groupings under their limits, the more uneven wins.
        var level = 1f
        var furthest = 1f
        if (pulseBpm >= TRIPLE_FROM_BPM && filled >= pulseLag * 6f && pulseLag * 3f + 2f < folded.size) {
            val triple = dominance(pulseLag * 3f, 3)
            var limit = TRIPLE_DOMINANCE
            if (held(pulseBpm / 3f)) limit += LEVEL_MARGIN else if (held(pulseBpm)) limit -= LEVEL_MARGIN
            if (triple < limit) { furthest = triple; level = 3f }
        }
        if (pulseBpm / 2f >= SLOWEST_BEAT_BPM && filled >= pulseLag * 4f && pulseLag * 2f + 2f < folded.size) {
            val pair = dominance(pulseLag * 2f, 2)
            var limit = foldLimit(pulseBpm)
            if (held(pulseBpm / 2f)) limit += LEVEL_MARGIN else if (held(pulseBpm)) limit -= LEVEL_MARGIN
            if (pair < limit && pair < furthest) { furthest = pair; level = 2f }
        }
        return level
    }

    /**
     * The fastest regular pulse under [pulseLag]: its half or its third when the groove plays
     * there too, as hats on every eighth under a beat do. The autocorrelation can peak on two
     * eighths of a 6/8 groove as readily as on three, and only the eighths themselves, grouped
     * by where the accents fall, tell the two apart.
     */
    private fun subdivision(pulseLag: Float): Float {
        val pulseBpm = analysesPerSecond * 60f / pulseLag
        for (parts in intArrayOf(3, 2)) {
            if (pulseBpm * parts > FASTEST_BPM || pulseLag / parts < shortestLag) continue
            if (dominance(pulseLag, parts) >= SUBDIVIDED) return pulseLag / parts
        }
        return pulseLag
    }

    /**
     * How little accent the second of two pulses may carry, against the first, for the pair to
     * be one beat. A faster pulse is more likely a subdivision, so it folds on less evidence.
     */
    private fun foldLimit(fastBpm: Float): Float =
        FOLD_DOMINANCE + FOLD_DOMINANCE_RISE * ((fastBpm - FOLD_DOMINANCE_FROM_BPM) / 50f).coerceIn(0f, 1f)

    /**
     * The mean activation of the other [group] - 1 equal parts of [lag] against the part that
     * holds the most, each part read within about 30 ms of its own instant.
     */
    private fun dominance(lag: Float, group: Int): Float {
        val count = kotlin.math.ceil(lag).toInt().coerceIn(2, folded.size)
        folded.fill(0f)
        for (index in 0 until filled) {
            val back = (filled - 1 - index).toFloat()
            val phase = back / lag - floor(back / lag)
            folded[(phase * count).toInt().coerceAtMost(count - 1)] += curve[index]
        }
        var best = 0
        for (index in 1 until count) if (folded[index] > folded[best]) best = index
        val radius = (analysesPerSecond * 0.03f * count / lag).toInt().coerceAtLeast(1)
        fun around(centre: Float): Float {
            var sum = 0f
            val middle = round(centre).toInt()
            for (offset in -radius..radius) sum += folded[((middle + offset) % count + count) % count]
            return sum
        }
        val beat = around(best.toFloat())
        if (beat <= 1e-9f) return 1f
        var others = 0f
        for (part in 1 until group) others += around(best + part * count.toFloat() / group)
        return others / (group - 1) / beat
    }

    private fun correlationAt(lag: Int): Float {
        val count = filled - lag
        if (count <= 0) return 0f
        var sum = 0f
        for (index in lag until filled) sum += centred[index] * centred[index - lag]
        return sum / count / curveVariance
    }

    private fun refineLag(bestLag: Int): Float {
        val index = bestLag - shortestLag
        if (index <= 0 || index >= scores.lastIndex) return bestLag.toFloat()
        val before = scores[index - 1]
        val here = scores[index]
        val after = scores[index + 1]
        val curve = before - 2f * here + after
        if (curve >= -1e-12f) return bestLag.toFloat()
        return bestLag + (0.5f * (before - after) / curve).coerceIn(-0.5f, 0.5f)
    }

    private fun tempoPreference(perMinute: Float): Float {
        val distance = ln(perMinute / 120f)
        return 0.95f + 0.05f * exp(-distance * distance / 2f)
    }

    fun reset() {
        history.fill(0f)
        attacks.fill(0f)
        writeIndex = 0
        filled = 0
        sinceEstimate = 0
        sinceAttack = Float.POSITIVE_INFINITY
        curveVariance = 0f
        phaseSupport = 0f
        gridCoverage = 0f
        bpm = 0f
        confidence = 0f
        tempoConfidence = 0f
        alternativeBpm = 0f
        alternativeConfidence = 0f
        beatPhase = 0f
        beatInSeconds = -1f
        beatTicked = false
        revision = 0L
        lock.reset()
    }

    private companion object {
        const val SLOWEST_BPM = 40f
        const val FASTEST_BPM = 240f
        // Rhythm method 2 (#1031). Each value was set on the development grooves of
        // BeatTrackingTest, never on the held-out corpus.
        /** The weight of a periodicity peak at the rate already held, so one reading does not move it. */
        const val HOLD = 1.3f
        /** A pulse faster than this may be a subdivision, and is tested for folding into a beat. */
        const val FOLD_ABOVE_BPM = 140f
        /** The pair limit of [foldLimit] at and below [FOLD_DOMINANCE_FROM_BPM]... */
        const val FOLD_DOMINANCE = 0.6f
        /** ...rising by this much over the next 50 BPM. */
        const val FOLD_DOMINANCE_RISE = 0.3f
        const val FOLD_DOMINANCE_FROM_BPM = 150f
        /** Grouping in threes is tested only on pulses this fast: eighths of a compound meter. */
        const val TRIPLE_FROM_BPM = 170f
        const val TRIPLE_DOMINANCE = 0.6f
        /** How far past its limit a reading must go to move the beat off the level already held. */
        const val LEVEL_MARGIN = 0.1f
        /** How much accent between pulses, against the pulse, makes those in-between points a subdivision. */
        const val SUBDIVIDED = 0.35f
        /** No grouping makes a beat slower than this. */
        const val SLOWEST_BEAT_BPM = 50f
        /** A pulse slower than this may be two beats, and is tested for splitting. */
        const val DOUBLE_BELOW_BPM = 75f
        const val DOUBLE_UP_TO_BPM = 160f
    }
}

/** Entry and exit timers use elapsed analysis time, never frame counts. */
internal class RhythmLock {
    var usable: Boolean = false
        private set
    private var held = 0f

    fun update(confidence: Float, deltaSeconds: Float, valid: Boolean = true) {
        if (!valid || !confidence.isFinite()) { reset(); return }
        val qualifies = if (usable) confidence < 0.4f else confidence >= 0.6f
        held = if (qualifies) held + deltaSeconds.coerceAtLeast(0f) else 0f
        if (held >= 1f) { usable = !usable; held = 0f }
    }

    fun reset() { usable = false; held = 0f }
}
