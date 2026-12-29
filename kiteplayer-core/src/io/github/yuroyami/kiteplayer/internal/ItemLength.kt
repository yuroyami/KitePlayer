package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaContainer
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.PlayerMediaSource

/** Whether this is a complete file that does not say how long it is (#1826). */
internal val PlayerMediaSource.lacksLength: Boolean
    get() = (duration == null || durationIsEstimate) && seekable && liveWindow == null && streamRuns == null

/** Whether the last packets of this file tell its length. Those of an MP3 or an AAC file have no time of their own. */
internal val PlayerMediaSource.lengthIsAtTheEnd: Boolean
    get() = container == MediaContainer.Matroska || container == MediaContainer.WebM

/** The length that [measured] found for the file at [uri] of [sizeBytes] bytes. */
internal class FoundLength(val uri: String, val sizeBytes: Long?, val measured: Pts)
