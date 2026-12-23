@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.KitePlayer
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.jvm.JvmOverloads

/**
 * The spectrum, the level and the beat of the sound that a player plays now, for a level meter, a
 * beat light or a picture of your own. Make one with [audioAnalysis].
 *
 * It needs no user interface library. The analysis runs on a background worker and is lined up with
 * the sound that is heard, so a pause, a seek, another speed and a change of track need no work here.
 *
 * Everything that listens to one player shares one analysis, a visualiser of `kiteplayer-audioviz`
 * included. It ends when the last of them closes.
 */
public class AudioAnalysis internal constructor(
    private val lease: AudioVizSessions.Lease?,
    private val clock: () -> HeardMoment,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val demand = lease?.feed?.demand()
    private val cursor = lease?.feed?.timeline?.eventCursor()

    // What the last reading was taken from. The cursor starts over when one of these changes.
    private var generation = -1L
    private var revision = -1L
    private var rate = 0.0

    /**
     * The analysis of the sound that is heard now. Call it as often as you draw, for example once
     * for each frame of the display.
     *
     * The hits, such as [SpectrumFrame.kick] and [SpectrumFrame.beat], are those since the last call,
     * so each one is reported once. Two readers with a call of their own each need an analysis of
     * their own. While the player is paused, the levels stand still and there are no hits.
     *
     * Null when there is nothing to report: nothing plays, the first moments of the sound are not
     * analysed yet, or this analysis or its player is closed.
     *
     * Call it from one thread at a time. After more than 250 ms of media time between two calls, the
     * hits in between are dropped.
     */
    public fun latest(): SpectrumFrame? {
        val feed = lease?.feed ?: return null
        val events = cursor ?: return null
        if (closed.load()) return null
        val now = clock()
        val at = now.micros
        // The analysis runs ahead of the sound. This is where the reading moves on to the next song.
        if (at != null) feed.timeline.follow(now.generation, at)
        val analysed = feed.timeline.revision
        if (now.generation.value != generation || analysed != revision || now.rate != rate) events.reset()
        generation = now.generation.value
        revision = analysed
        rate = now.rate
        val frame = at?.let(feed.timeline::interpolated)
            ?.takeIf { it.generation == now.generation && it.analysisRevision == analysed }
        if (at == null || frame == null) {
            events.reset()
            return null
        }
        val held = now.rate == 0.0
        val heard = frame.withDeliveredEvents(events.sample(at, paused = held))
        return if (held) heard.withPulseHeld() else heard
    }

    /** Stops listening to the player. [latest] is null from then on. Closing twice does nothing more. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        demand?.release()
        lease?.close()
    }
}

/** Where the sound that is heard now is in the media, null while nothing is heard. [rate] is zero while paused. */
internal class HeardMoment(val micros: Long?, val rate: Double, val generation: Generation)

/**
 * Analyses the sound of this player until [AudioAnalysis.close]:
 *
 * ```kotlin
 * val analysis = player.audioAnalysis()
 * val level = analysis.latest()?.level ?: 0f // the sound that is heard now
 * analysis.close()
 * ```
 *
 * From Java it is `AudioAnalysisKt.audioAnalysis(player)`. Close it before the player. On a player that
 * is closed already, it reports nothing.
 *
 * A song on this device is also read once ahead of time in the background, so that its key and its
 * sections are known from the first note. [songScan] says which items that may read: pass
 * [SongScanPolicy.Off] for a plain level meter. [songMapStore] keeps the result between runs of the
 * application. Null leaves each as another listener of the same player set it, and with no other
 * listener it means [SongScanPolicy.Default] and [SongMapStore.None].
 */
@JvmOverloads
public fun KitePlayer.audioAnalysis(
    songScan: SongScanPolicy? = null,
    songMapStore: SongMapStore? = null,
): AudioAnalysis = AudioAnalysis(
    playerAudioVizSessions.acquireOrNull(this) { feed ->
        feed.configureScan(songScan ?: feed.scanPolicy.load(), songMapStore ?: feed.mapStore.load())
    },
) {
    val now = audioClock()
    HeardMoment(now.position?.micros, now.rate, now.generation)
}
