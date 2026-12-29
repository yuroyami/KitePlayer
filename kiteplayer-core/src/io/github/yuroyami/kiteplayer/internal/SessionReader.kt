package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException

/**
 * What a session's backend opens its item with: [first], the reader that the engine made for the session, and from then on a
 * new one from [again]. A backend opens the item a second time for its seek bar pictures and to count its pictures, and that
 * open must not read from, or close, the reader that plays (#1274).
 */
internal class SessionReader(private val address: String, private val first: MediaIo, private val again: suspend () -> MediaIo?) : MediaIoFactory {
    private val isGiven = atomic(false)

    override suspend fun open(): MediaIo {
        if (isGiven.compareAndSet(expect = false, update = true)) return first
        val reader = try {
            again()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: PlaybackException) {
            throw failure
        } catch (failure: Exception) {
            throw PlaybackException(PlaybackError.SourceUnavailable(address, failure, failure.message))
        }
        return reader ?: throw PlaybackException(PlaybackError.SourceUnavailable(address, null, "nothing reads it a second time"))
    }
}
