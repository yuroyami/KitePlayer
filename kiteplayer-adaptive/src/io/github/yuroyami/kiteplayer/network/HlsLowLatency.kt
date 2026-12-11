@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.native.HiddenFromObjC

/*
 * Low-latency HLS (#458), read in Kotlin so FFmpeg keeps reading an ordinary playlist.
 *
 * FFmpeg's HLS reader reads none of the low-latency tags, and a patch to it would fork from
 * upstream. A live media playlist that carries `EXT-X-PART` and `CAN-BLOCK-RELOAD=YES` is therefore
 * served to FFmpeg as a playlist of short segments, each one a part:
 *
 * - Each part becomes a segment of the served playlist, with a sequence number of its own that never
 *   changes. A segment that the playlist first listed whole stays one segment; one that it first
 *   listed in parts stays in parts, after it is complete too.
 * - The served `EXT-X-TARGETDURATION` is the part target, rounded up, and FFmpeg reloads a live
 *   playlist after the length of its last segment, so it reloads at the part cadence.
 * - Each reload asks the server to hold its answer until the next part exists, with `_HLS_msn` and
 *   `_HLS_part` ([reload]).
 * - The part that `EXT-X-PRELOAD-HINT` names is fetched as soon as the playlist names it ([hint]),
 *   and that response is the part when FFmpeg asks for it, so no part is fetched twice.
 * - The served playlist starts as far from its end as `PART-HOLD-BACK` asks, through an
 *   `EXT-X-START` that FFmpeg reads, as it reads one in any live playlist (#627). Without it the
 *   start is three part targets from the end, the least the RFC allows.
 *
 * Delta updates (`_HLS_skip`) and rendition reports are not asked for. A playlist without the
 * tags is not read here, and reaches FFmpeg as it always did.
 */

/**
 * The low-latency form of one live media playlist, read again at each reload (#458). See the note
 * at the top of this file.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsLowLatencyPlaylist {

    /**
     * Reads [text], the playlist as the server sent it from [base], and answers the playlist FFmpeg
     * is given: absolute addresses, a part for each segment. Null when [text] is not a blocking
     * low-latency playlist and no read before it was one, so it reaches FFmpeg as sent.
     */
    public fun read(text: String, base: String): String? = null

    /**
     * The query a reload adds to the playlist's address so the server holds its answer until the
     * part after the newest one read exists, as `_HLS_msn=12&_HLS_part=3`, or null before a
     * low-latency read or once the playlist has ended.
     */
    public val reload: String? get() = null

    /**
     * The address of the part `EXT-X-PRELOAD-HINT` named in the newest read, or null when it named
     * none, or named a byte range, which is fetched when FFmpeg asks for it.
     */
    public val hint: String? get() = null
}
