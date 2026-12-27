@file:OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class, io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.spi.AudioBuffer
import kotlin.time.Duration.Companion.microseconds
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * A crossfade from the current item into the next (#434): the next item's share, which the
 * current item's feeder mixes into its own sound before the ring. See `docs/gapless-queue.md`.
 *
 * The actor arms it once the next item is primed, and the feeder mixes. [incoming] and the
 * buffer it is mixed from are shared under [lock]: the actor takes the share back under it when
 * the preload is dropped, without parking the feeder, because a park abandons the sound the
 * feeder is writing, and this item goes on playing.
 */
internal class Crossfade(
    /** The epoch the fade was armed in. A seek moves on from it, and the feeder leaves the fade. */
    val epoch: Generation,
    /** Where the fade starts, in microseconds of the current item's file. */
    val startUs: Long,
    /** Where it ends: the current item's end. */
    val endUs: Long,
    /**
     * The next item's ReplayGain over the current one's. The current item's trim scales the
     * whole mix, so the next item's share comes out at its own gain.
     */
    val gainRatio: Float,
    incoming: OpenSession,
) {
    val lock = SynchronizedObject()

    /** The next item, or null once its share was taken back and only the fade-out goes on. */
    var incoming: OpenSession? = incoming

    /** The fade's length in frames, set at its first frame, or zero before. The feeder's. */
    var frames: Long = 0

    /** How many of [frames] were written. The feeder's. */
    var done: Long = 0

    /** The next item's buffer being mixed in, its sound interleaved, and the frames of it used. */
    var buffer: AudioBuffer? = null
    var samples: FloatArray = FloatArray(0)
    var used: Int = 0

    val interleaver = Interleaver()

    /** Closes the buffer being mixed, which the next item's lanes count as theirs. Under [lock]. */
    fun dropBuffer() {
        val held = buffer ?: return
        buffer = null
        used = 0
        held.close()
        incoming?.audioInFlight?.decrementAndGet()
    }
}

/**
 * Where the next item's feeder picks up after a crossfade gave it the ring (#434): the buffer
 * the fade was mixing from, with the frames of it already heard, and the rest of the fade-in
 * when the current item ended before the fade did.
 */
internal class FadeInRest(
    val buffer: AudioBuffer?,
    val skipFrames: Int,
    val done: Long,
    val frames: Long,
)

/**
 * The next queue item at [index], [item], which joins the current one on its reads (#456), and
 * [chainEndUs], where the run of parts of the file that follow one another in the play order
 * ends, which is where the reads go on to.
 */
internal class Join(val index: Int, val item: MediaItem, val chainEndUs: Long)

/**
 * Where one turn of an A-B loop stops (#467). The actor gives it at the start of the turn. The
 * feeder stops at it only while nothing it wrote in this epoch reaches past [us], so the ring
 * never holds a sample from past B ahead of the next pass: an end given too late is passed by,
 * and the B crossing goes back by the seek. Stopped at, the feeder writes up to [us] exactly,
 * keeps the rest of that buffer, and holds it, unwritten, until the next pass takes the ring or
 * the end is lifted, when it carries on from [us] with nothing lost. A new end is a new object,
 * so the feeder tells a lifted end from one given again for the same B.
 *
 * With [stops], nothing follows: playback pauses at a marker there (#1814), so the feeder also empties the
 * conversion stages and lets the last moment of the sound fade out.
 */
internal class PassEnd(val us: Long, val stops: Boolean = false) {
    /** True once every sample before [us] is written and the feeder holds the rest. */
    val reached = atomic(false)
}
