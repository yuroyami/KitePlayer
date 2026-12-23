package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.dsl.Aresample
import io.github.yuroyami.kiteffmpeg.dsl.Atempo
import io.github.yuroyami.kiteffmpeg.dsl.AudioFormat
import io.github.yuroyami.kiteffmpeg.dsl.Crop
import io.github.yuroyami.kiteffmpeg.dsl.Deinterlace
import io.github.yuroyami.kiteffmpeg.dsl.DrawBox
import io.github.yuroyami.kiteffmpeg.dsl.FilterChain
import io.github.yuroyami.kiteffmpeg.dsl.FilterStep
import io.github.yuroyami.kiteffmpeg.dsl.Format
import io.github.yuroyami.kiteffmpeg.dsl.Fps
import io.github.yuroyami.kiteffmpeg.dsl.Loudnorm
import io.github.yuroyami.kiteffmpeg.dsl.Pad
import io.github.yuroyami.kiteffmpeg.dsl.Pan
import io.github.yuroyami.kiteffmpeg.dsl.Scale
import io.github.yuroyami.kiteffmpeg.dsl.Transpose
import io.github.yuroyami.kiteffmpeg.dsl.Volume
import io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi
import io.github.yuroyami.kiteplayer.MediaItem

/**
 * The typed route to [MediaItem.videoFilter]: a chain built with KiteFFmpeg's `videoFilters { }`
 * lands on the item as the string the graph builder reads. No opt-in needed, because the DSL is
 * not raw FFmpeg syntax; the raw field stays behind [KitePlayerLowLevelApi] for chains the typed
 * set lacks.
 *
 * @throws IllegalArgumentException when [chain] holds a filter for sound, as one from
 *         `audioFilters { }` does. See [withAudioFilter].
 */
@OptIn(KitePlayerLowLevelApi::class)
public fun MediaItem.withVideoFilter(chain: FilterChain): MediaItem {
    val stray = chain.steps.firstOrNull { it.filtersSound() }
    require(stray == null) { "${stray?.compile()} filters sound and not the picture; use withAudioFilter" }
    return copy(videoFilter = chain.compile())
}

/**
 * The typed route to [MediaItem.audioFilter], as [withVideoFilter] is for the picture: a chain built
 * with KiteFFmpeg's `audioFilters { }`, such as `audioFilters { volume(0.5) }`. No opt-in needed.
 *
 * The web build has no filter graph. An item with a filter fails to open there with a typed error.
 *
 * @throws IllegalArgumentException when [chain] holds a filter for the picture, as one from
 *         `videoFilters { }` does.
 */
@OptIn(KitePlayerLowLevelApi::class)
public fun MediaItem.withAudioFilter(chain: FilterChain): MediaItem {
    val stray = chain.steps.firstOrNull { it.filtersPicture() }
    require(stray == null) { "${stray?.compile()} filters the picture and not the sound; use withVideoFilter" }
    return copy(audioFilter = chain.compile())
}

// KiteFFmpeg has one chain type for both, so a chain of the wrong kind compiles and FFmpeg then refuses
// the open (#1273). A step in neither list, such as a raw one, is left for FFmpeg to judge.
private fun FilterStep.filtersSound(): Boolean =
    this is Volume || this is Atempo || this is Aresample || this is Pan || this is AudioFormat || this is Loudnorm

private fun FilterStep.filtersPicture(): Boolean =
    this is Scale || this is Crop || this is Pad || this is Transpose || this is Fps || this is Format ||
        this is Deinterlace || this is DrawBox
