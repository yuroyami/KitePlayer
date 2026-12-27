package io.github.yuroyami.kiteplayer

import kotlin.time.Duration

/**
 * Looks up where an item plays from, just before it opens (#1573). For a service whose addresses live
 * for minutes: the queue holds each video's page or id, and each item gets its address at its turn.
 *
 * ```kotlin
 * val player = KitePlayer {
 *     itemResolver = MediaItemResolver { item -> item.copy(uri = service.addressOf(item.uri)) }
 * }
 * ```
 *
 * The answer says what is opened: the address with its [MediaItem.headers], [MediaItem.io],
 * [MediaItem.openOptions] and [MediaItem.formatHint], and the subtitle and audio files beside it. An
 * answer made with [MediaItem.copy] keeps everything it does not change. One made from an address alone
 * takes the rest from the item, but not the headers and the open options, which belong to an address.
 *
 * The queue and [PlayerSnapshot.media] keep the first item, with its [MediaItem.id], its place, its clip
 * and its start position. Its title, artist, album, cover, chapters and thumbnails are filled from the
 * answer where the item has none. The looked up address never enters the state or a memento.
 *
 * Set it with [PlayerConfig.itemResolver].
 */
public fun interface MediaItemResolver {
    /**
     * The item to open in place of [item], or [item] itself when there is nothing to look up.
     *
     * Asked once for each open: for the next item that opens ahead of its turn, when an item opens again
     * for a change of settings or after a lost network, and when a server refuses an address that ended.
     * It can take as long as [BufferPolicy.stallTimeout] and runs away from the main thread. A failure
     * is a failed open of the item, so [QueueConfig.onItemFailure] decides what the queue does.
     */
    public suspend fun resolve(item: MediaItem): MediaItem

    /**
     * How long the address of [resolved], an answer of [resolve], works from now, or null when that is
     * not known. A player that was paused past that time looks the item up again when it plays on,
     * before a request can fail. Null by default, and then a refused address is what renews it.
     */
    public fun validFor(resolved: MediaItem): Duration? = null
}
