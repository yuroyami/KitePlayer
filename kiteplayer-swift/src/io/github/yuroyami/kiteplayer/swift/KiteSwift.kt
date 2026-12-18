package io.github.yuroyami.kiteplayer.swift

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SeekMode
import io.github.yuroyami.kiteplayer.TrackChange
import io.github.yuroyami.kiteplayer.TrackId
import io.github.yuroyami.kiteplayer.TrackKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * A running watch or call that Swift can cancel. Cancelling a call cancels the Kotlin coroutine
 * that runs it, so the player sees the same cancellation a Kotlin caller would cause.
 */
public class KiteTask internal constructor(private val job: Job) {
    public fun cancel() {
        job.cancel()
    }

    public val isActive: Boolean get() = job.isActive
}

/**
 * The calls of the Swift package's `KitePlayer` type, in shapes Swift can call (#393).
 *
 * Every suspend call takes a completion that runs exactly once: with null when the call finished,
 * or with the error. A cancelled call completes with its `CancellationException`. Times cross as
 * seconds in a `Double`, which Swift reads as a `TimeInterval`.
 */
public object KiteSwift {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** A player with the default configuration. */
    public fun createPlayer(): KitePlayer = KitePlayer(PlayerConfig())

    /** Sends each value of [flow] to [onEach], on a background thread, until the task is cancelled. */
    public fun <T> watch(flow: Flow<T>, onEach: (T) -> Unit): KiteTask =
        KiteTask(scope.launch(start = CoroutineStart.UNDISPATCHED) { flow.collect { onEach(it) } })

    /** [Duration] as seconds, for Swift. */
    public fun seconds(duration: Duration): Double = duration.inWholeNanoseconds / 1e9

    /** A nullable [Duration], which Swift sees as an opaque object, as seconds, or null. */
    public fun secondsOrNull(value: Any?): Double? = (value as? Duration)?.let(::seconds)

    /** Seconds as a [Duration], for Swift. */
    public fun duration(seconds: Double): Duration = (seconds * 1e9).toLong().nanoseconds

    public fun open(player: KitePlayer, media: MediaItem, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.open(media) }

    public fun openUri(player: KitePlayer, uri: String, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.open(MediaItem(uri)) }

    public fun seek(player: KitePlayer, seconds: Double, precise: Boolean, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.seek(duration(seconds), if (precise) SeekMode.Precise else SeekMode.KeyframeThenRefine) }

    public fun stop(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.stop() }

    public fun selectTrack(
        player: KitePlayer,
        kind: TrackKind,
        track: TrackId?,
        done: (TrackChange?, Throwable?) -> Unit,
    ): KiteTask = callFor(done) { player.selectTrack(kind, track) }

    public fun closeAndAwait(player: KitePlayer, done: (Throwable?) -> Unit): KiteTask =
        call(done) { player.closeAndAwait() }

    private fun call(done: (Throwable?) -> Unit, block: suspend () -> Unit): KiteTask =
        callFor<Unit>({ _, failure -> done(failure) }) { block() }

    private fun <T> callFor(done: (T?, Throwable?) -> Unit, block: suspend () -> T): KiteTask {
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try {
                block()
            } catch (failure: Throwable) {
                done(null, failure)
                // A cancelled call ends here; the completion above already said so.
                return@launch
            }
            done(result, null)
        }
        return KiteTask(job)
    }
}
