@file:OptIn(ExperimentalAtomicApi::class)

package io.github.yuroyami.kiteplayer.network

import kotlinx.coroutines.delay
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Who may use the network: the players of the app first, and its downloads when no player waits for bytes (#1807).
 *
 * A player reads as fast as the network gives while its buffer has room, and only as fast as it plays once the buffer is
 * full. So a response whose bytes come late and are taken at once belongs to a player that wants more than it has. One
 * whose bytes stand and wait for their reader belongs to a player that has enough.
 */
internal object NetworkTurns {
    /** One response of a player, for as long as its bytes come. */
    class Response(private val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic) {
        @Volatile
        private var asked: kotlin.time.ComparableTimeMark? = null

        @Volatile
        private var heldUp: kotlin.time.ComparableTimeMark? = null

        /** The copy waits for the network from now on. */
        fun waits() {
            asked = clock.markNow()
        }

        /** Bytes came, and are given to the reader. */
        fun came() {
            val since = asked ?: return
            asked = null
            if (since.elapsedNow() > NOTICED && !hasEnough()) lastNeed.store(clock.markNow())
        }

        /** The reader took the last bytes only after [took]. */
        fun given(took: Duration) {
            if (took > NOTICED) heldUp = clock.markNow()
        }

        fun needs(): Boolean = asked?.let { it.elapsedNow() > NOTICED } == true && !hasEnough()

        private fun hasEnough(): Boolean = heldUp?.let { it.elapsedNow() < ENOUGH_FOR } == true
    }

    private val responses = AtomicReference(emptyList<Response>())
    private val lastNeed = AtomicReference<kotlin.time.ComparableTimeMark?>(null)

    /** Runs [copy], the arrival of one response for a player. */
    suspend fun asPlayer(copy: suspend (Response) -> Unit) {
        val response = Response()
        change { it + response }
        try {
            // The first bytes of a segment are on their way, and the wait for them counts too.
            lastNeed.store(TimeSource.Monotonic.markNow())
            copy(response)
        } finally {
            change { it - response }
        }
    }

    /** True while a player wants bytes that did not come yet, and for a moment after, as the next segment is asked for. */
    fun playerNeedsNetwork(): Boolean =
        lastNeed.load()?.let { it.elapsedNow() < BETWEEN_RESPONSES } == true || responses.load().any { it.needs() }

    /** Waits until a download may read. [letGo] runs once when that takes long, and closes the connection. */
    suspend fun awaitTurn(letGo: () -> Unit = {}) {
        if (!KiteDownloads.givesWay || !playerNeedsNetwork()) return
        val since = TimeSource.Monotonic.markNow()
        var held = true
        while (KiteDownloads.givesWay && playerNeedsNetwork()) {
            if (held && since.elapsedNow() > KEPT_OPEN) {
                held = false
                letGo()
            }
            delay(LOOK_EVERY)
        }
    }

    private inline fun change(to: (List<Response>) -> List<Response>) {
        while (true) {
            val old = responses.load()
            if (responses.compareAndSet(old, to(old))) return
        }
    }

    /** A shorter wait says nothing of who is behind. */
    private val NOTICED = 5.milliseconds

    /** For how long after its reader let bytes wait a player has enough. */
    private val ENOUGH_FOR = 300.milliseconds
    private val BETWEEN_RESPONSES = 500.milliseconds
    private val LOOK_EVERY = 50.milliseconds

    /** What is on its way to a reader that waits still fills the line, so a longer wait closes the connection. */
    private val KEPT_OPEN = 1.seconds
}

/** The highest rate of all downloads together (#1807). */
internal object DownloadPace {
    private val lock = StoreLock()
    private val origin = TimeSource.Monotonic.markNow()

    /** When the bytes read so far would have come at the highest rate, in microseconds since [origin]. */
    private var paidUntil = 0L

    /** Waits after [bytes] came until the next ones may. */
    suspend fun after(bytes: Int) {
        val limit = KiteDownloads.maxBitsPerSecond ?: return
        val wait = lock.withLock {
            val now = origin.elapsedNow().inWholeMicroseconds
            paidUntil = maxOf(paidUntil, now) + (bytes * 8_000_000.0 / limit).toLong()
            paidUntil - now
        }
        if (wait > 0) delay(wait.microseconds)
    }
}
