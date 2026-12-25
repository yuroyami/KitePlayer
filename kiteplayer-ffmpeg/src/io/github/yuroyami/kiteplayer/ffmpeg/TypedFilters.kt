package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.dsl.AudioStep
import io.github.yuroyami.kiteffmpeg.dsl.FilterChain
import io.github.yuroyami.kiteffmpeg.dsl.VideoStep
import io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi
import io.github.yuroyami.kiteplayer.MediaItem

/**
 * The typed route to [MediaItem.videoFilter]: a chain built with KiteFFmpeg's `videoFilters { }`
 * lands on the item as the string the graph builder reads. No opt-in needed, because the DSL is
 * not raw FFmpeg syntax; the raw field stays behind [KitePlayerLowLevelApi] for chains the typed
 * set lacks. A chain from `audioFilters { }` does not compile here. See [withAudioFilter].
 */
@OptIn(KitePlayerLowLevelApi::class)
public fun MediaItem.withVideoFilter(chain: FilterChain<VideoStep>): MediaItem = copy(videoFilter = chain.compile())

/**
 * The typed route to [MediaItem.audioFilter], as [withVideoFilter] is for the picture: a chain built
 * with KiteFFmpeg's `audioFilters { }`, such as `audioFilters { volume(0.5) }`. No opt-in needed.
 *
 * A chain from `videoFilters { }` does not compile here.
 *
 * On the web, an item with a filter fails to open with a typed error when the async codec modules read it.
 */
@OptIn(KitePlayerLowLevelApi::class)
public fun MediaItem.withAudioFilter(chain: FilterChain<AudioStep>): MediaItem = copy(audioFilter = chain.compile())
