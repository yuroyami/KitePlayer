@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.PlaybackCore
import io.github.yuroyami.kiteplayer.internal.PlaybackDispatchers
import io.github.yuroyami.kiteplayer.internal.platformPlaybackDispatchers
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkFactory
import io.github.yuroyami.kiteplayer.spi.BackendSession
import io.github.yuroyami.kiteplayer.spi.MediaBackend
import io.github.yuroyami.kiteplayer.spi.OutputBackend
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * A player whose every lane runs on [dispatcher], under [parent], for `kiteplayer-test` (#1631). [config]
 * has to name its backends.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun playerOn(dispatcher: CoroutineDispatcher, parent: Job?, config: PlayerConfig): KitePlayer = KitePlayer(
    PlaybackCore(
        config = config,
        backend = requireNotNull(config.backends.backend),
        output = requireNotNull(config.backends.output),
        dispatchers = PlaybackDispatchers.sharing(dispatcher),
        closeDispatchers = false,
        parent = parent,
    ),
)

/**
 * A player that stays idle and opens nothing, for the preview of a screen in an IDE (#1631). It loads no
 * native library and touches no device.
 */
@KitePlayerInternalApi
@HiddenFromObjC
public fun previewPlayer(): KitePlayer = KitePlayer(
    // No close comes from a preview, so nothing watches for one.
    PlaybackCore(PlayerConfig(), PreviewBackend, PreviewOutput, platformPlaybackDispatchers()),
)

private fun nothingPlays(): Nothing =
    throw PlaybackException(PlaybackError.ConfigurationInvalid("the player of a preview opens no media"))

private object PreviewBackend : MediaBackend {
    override suspend fun open(media: MediaItem): BackendSession = nothingPlays()
}

private object PreviewOutput : OutputBackend {
    override val clock: MonotonicClock get() = MonotonicClock.System
    override val audioSink: AudioSinkFactory = object : AudioSinkFactory {
        override val name: String get() = "preview"
        override suspend fun create(): AudioSink = nothingPlays()
    }
}
