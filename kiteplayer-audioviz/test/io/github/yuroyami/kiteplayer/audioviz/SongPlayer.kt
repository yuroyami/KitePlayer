package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizFuture
import io.github.yuroyami.kiteplayer.audioviz.viz.asFuture

/**
 * Plays synthetic PCM against an independent audible clock with 200 ms of decoded audio ahead.
 *
 * The production analyser and event cursor remain real. This is a deterministic render fixture,
 * not a hardware clock or a held-out recognition corpus. End of input drains without looping.
 */
internal class SongPlayer(
    mono: FloatArray,
    private val sampleRate: Int = 48_000,
    bandCount: Int = BAND_COUNT,
    /** Audio skipped at attachment, after feeding it to settle analysis history. */
    warmupSeconds: Float = 3f,
    /** Left is mono plus side; right is mono minus side. Channel power remains independent. */
    private val side: FloatArray? = null,
    /** A fixed loudness reference, as a song map supplies, so two levels can be compared. */
    referencePower: Double? = null,
    /** Which of the three large outputs the analyser fills, as [AnalyserOutputs] bits (#949). */
    outputs: Int = AnalyserOutputs.ALL,
) {
    private val timeline = SpectrumTimeline(capacity = 512)
    private val analyzer = SpectrumAnalyzer(bandCount = bandCount, sampleRate = sampleRate).apply {
        onAnalysis = timeline::push
        this.outputs = outputs
    }
    private val events = timeline.eventCursor()
    private val source = mono
    private var readIndex = 0
    private var clockSeconds = 0.0
    private val playedMicros: Long get() = (clockSeconds * 1_000_000.0).toLong()
    private val timelineFuture = timeline.asFuture { playedMicros }

    val future: VizFuture = object : VizFuture {
        override fun at(secondsAhead: Float): SpectrumFrame? =
            if (secondsAhead in 0f..0.1f) timelineFuture.at(secondsAhead) else null
        override val nextOnsetSeconds: Float
            get() = timelineFuture.nextOnsetSeconds.let { if (it in 0f..0.1f) it else -1f }
        override fun nextEvent(kind: AudioEventKind): UpcomingAudioEvent? =
            timelineFuture.nextEvent(kind)?.takeIf { it.secondsUntil in 0f..0.1f }
    }

    init {
        require(warmupSeconds.isFinite() && warmupSeconds >= 0f)
        analyzer.setSongReferencePower(referencePower)
        val warmup = (warmupSeconds * sampleRate).toInt().coerceAtMost(source.size)
        if (warmup > 0) {
            feed(0, warmup)
            readIndex = warmup
            clockSeconds = warmup.toDouble() / sampleRate
        }
        fillAhead()
        events.sample(playedMicros)
    }

    /** Advance the audible clock once, then sample features and all delivered events there. */
    fun next(deltaSeconds: Float): SpectrumFrame {
        require(deltaSeconds.isFinite() && deltaSeconds >= 0f)
        clockSeconds += deltaSeconds
        fillAhead()
        val at = playedMicros
        val delivery = events.sample(at)
        val frame = timeline.interpolated(at) ?: SpectrumFrame.silent(analyzer.bandCount, analyzer.scopePoints)
        return frame.withDeliveredEvents(delivery)
    }

    private fun fillAhead() {
        val through = minOf(source.size.toLong(), (clockSeconds * sampleRate).toLong() + sampleRate / 5).toInt()
        if (through <= readIndex) return
        feed(readIndex, through - readIndex)
        readIndex = through
    }

    private fun feed(from: Int, count: Int) {
        // PTS comes from source sample count, independently of display cadence and its rounding.
        val ptsMicros = from * 1_000_000L / sampleRate
        val stereo = side
        if (stereo == null) {
            analyzer.feed(source.copyOfRange(from, from + count), count, channels = 1, ptsMicros = ptsMicros)
            return
        }
        val interleaved = FloatArray(count * 2)
        for (index in 0 until count) {
            val middle = source[from + index]
            val spread = stereo.getOrElse(from + index) { 0f }
            interleaved[index * 2] = middle + spread
            interleaved[index * 2 + 1] = middle - spread
        }
        analyzer.feed(interleaved, count, channels = 2, ptsMicros = ptsMicros)
    }

    val latest: SpectrumFrame get() = analyzer.latest
}
