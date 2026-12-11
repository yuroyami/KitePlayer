package io.github.yuroyami.kiteplayer.audioviz

import kotlin.math.abs

/**
 * Plays audio through the live analyser and scores what it reports against known times (#681,
 * #1031). The held-out corpus and the development grooves use this one harness, so a fault in the
 * scoring shows on music whose beats are known exactly before it shows on the corpus.
 */
internal object BeatScoring {

    /** How close a report has to be to count, in seconds. The standard's 70 ms. */
    const val WINDOW = 0.07f

    class Found(val onsets: List<Float>, val beats: List<Float>, val usableAfter: Float, val lastBpm: Float)

    class Score(val precision: Float, val recall: Float, val f1: Float, val medianMillis: Float)

    /**
     * Runs the analyser over [samples], fed one block at a time as the player feeds it, and
     * collects the onsets and beats it reports.
     *
     * The tracker reports a rate and a phase rather than a list of beats. A beat is counted where
     * the phase wraps while the estimate is usable, and it is dated from the phase itself: the
     * frame's phase says how far past the beat its own timestamp is, so the beat lies that many
     * beat periods before the frame. Dating it at the frame instead would put every beat up to one
     * analysis hop late.
     */
    fun detect(samples: FloatArray, sampleRate: Int, blockFrames: Int = samples.size): Found {
        val analyzer = SpectrumAnalyzer(sampleRate = sampleRate)
        val onsets = ArrayList<Float>()
        var usableAfter = -1f
        val beats = ArrayList<Float>()
        var lastPhase = -1f
        analyzer.onAnalysis = { frame ->
            frame.detections?.let { batch ->
                for (index in 0 until batch.size) {
                    val detection = batch[index]
                    if (detection.isHit && detection.kind == AudioEventKind.Onset) {
                        onsets += detection.ptsMicros / 1_000_000f
                    }
                }
            }
            val rhythm = frame.rhythm
            if (rhythm != null && rhythm.usable && rhythm.bpm > 0f) {
                if (usableAfter < 0f) usableAfter = frame.ptsMicros / 1_000_000f
                val phase = rhythm.beatPhase
                if (lastPhase >= 0f && phase < lastPhase - 0.5f) {
                    beats += rhythm.ptsMicros / 1_000_000f - phase * 60f / rhythm.bpm
                }
                lastPhase = phase
            } else {
                lastPhase = -1f
            }
        }
        var from = 0
        while (from < samples.size) {
            val count = minOf(blockFrames, samples.size - from)
            analyzer.feed(samples.copyOfRange(from, from + count), count, 1, from * 1_000_000L / sampleRate)
            from += count
        }
        return Found(onsets, beats, if (usableAfter < 0f) Float.NaN else usableAfter, analyzer.latest.bpm)
    }

    /** Precision, recall, F1 and the signed median error of [found] against [truth], within [window]. */
    fun match(truth: List<Float>, found: List<Float>, window: Float = WINDOW): Score {
        if (truth.isEmpty() || found.isEmpty()) return Score(0f, 0f, 0f, Float.NaN)
        val taken = BooleanArray(found.size)
        val errors = ArrayList<Float>()
        var hits = 0
        for (time in truth) {
            var best = -1
            var closest = window
            for (index in found.indices) {
                if (taken[index]) continue
                val gap = abs(found[index] - time)
                if (gap <= closest) { closest = gap; best = index }
            }
            if (best >= 0) {
                taken[best] = true
                hits++
                errors += (found[best] - time) * 1000f
            }
        }
        val precision = hits.toFloat() / found.size
        val recall = hits.toFloat() / truth.size
        val f1 = if (precision + recall <= 0f) 0f else 2f * precision * recall / (precision + recall)
        val median = if (errors.isEmpty()) Float.NaN else errors.sorted()[errors.size / 2]
        return Score(precision, recall, f1, median)
    }
}
