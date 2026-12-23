package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.spi.OpenContext

/** The source of [item] as the player opens it, through the backend (#1287). Closing it closes the session. */
internal suspend fun openSource(item: MediaItem): KiteFFmpegSource =
    KiteFFmpegMediaBackend().open(item, OpenContext()).source as KiteFFmpegSource
