package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.AsyncMediaRuntime
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.spi.MediaBackend

/**
 * The FFmpeg backend for the player in a web worker (#568). It reads every item that brings its own
 * reader through [runtime], KiteFFmpeg's async runtime, so a read that waits for the network
 * suspends instead of blocking the worker's one thread. An item without a reader opens through the
 * page's blocking codec module, as with [KiteFFmpegMediaBackend].
 *
 * The parameters other than [runtime] mean what they mean in [KiteFFmpegMediaBackend].
 */
@KitePlayerInternalApi
public fun KiteFFmpegAsyncMediaBackend(
    runtime: AsyncMediaRuntime,
    onWarning: (PlaybackWarning) -> Unit = {},
    decoderOptions: Map<String, String> = emptyMap(),
    lowDelayDecode: Boolean = false,
): MediaBackend = KiteFFmpegMediaBackend(onWarning, decoderOptions, lowDelayDecode).also { it.readerOpener = AsyncReaderOpener(runtime) }
