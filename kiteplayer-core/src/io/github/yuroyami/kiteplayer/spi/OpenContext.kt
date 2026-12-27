package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.DecoderTuning
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.SegmentStore
import kotlin.time.Duration

/**
 * The player settings that an open needs beyond the item itself (#1005).
 *
 * The engine passes one to [MediaBackend.open] and to [MediaIoResolverProvider.createWith] at every
 * open. A backend or a provider reads the fields it can apply and leaves the rest. [toString] prints
 * the proxy's host and port only, never its credentials, and says only how many keys there are.
 */
public class OpenContext(
    /**
     * How long a read may wait for the source without a byte, from
     * [io.github.yuroyami.kiteplayer.BufferPolicy.stallTimeout]. [Duration.INFINITE] waits for ever.
     */
    public val stallTimeout: Duration = Duration.INFINITE,
    /**
     * The proxy that every network request goes through, from
     * [io.github.yuroyami.kiteplayer.NetworkConfig.proxy], or null to connect directly. A backend or a
     * provider that cannot send a request through it must refuse rather than connect past it.
     */
    public val proxy: NetworkProxy? = null,
    /** Where segments are kept, from [io.github.yuroyami.kiteplayer.NetworkConfig.segmentStore], or null. */
    public val segmentStore: SegmentStore? = null,
    /**
     * Where downloaded renditions are kept, from
     * [io.github.yuroyami.kiteplayer.NetworkConfig.downloadStore], or null (#680).
     */
    public val downloadStore: SegmentStore? = null,
    /**
     * Whether no network request may be made, from [io.github.yuroyami.kiteplayer.NetworkConfig.offline].
     * A provider that is offline answers only from [downloadStore] and fails what is not there with
     * [io.github.yuroyami.kiteplayer.PlaybackError.NotDownloaded].
     */
    public val offline: Boolean = false,
    /** How video decoders are opened, from [io.github.yuroyami.kiteplayer.PlayerConfig.decoderTuning] (#1266). */
    public val decoderTuning: DecoderTuning = DecoderTuning(),
    /**
     * The keys of the item that opens, from [io.github.yuroyami.kiteplayer.MediaItem.drm], or null when
     * the app gave none. A reader of a manifest plays a protected stream only when they hold its keys.
     */
    public val itemKeys: ItemKeys? = null,
    /**
     * Whether packets are read after the open, as they are to play the item. False when only the tracks,
     * the length and the tags are wanted, as for [io.github.yuroyami.kiteplayer.KitePlayer.inspect]. A
     * backend can then open a file that it could not go back in to play (#1889).
     */
    public val readsPackets: Boolean = true,
    /**
     * How long an open goes on while the server answers that it is busy, from
     * [io.github.yuroyami.kiteplayer.NetworkConfig.retryOpenFor]. [Duration.ZERO] fails at the first such answer.
     */
    public val retryOpenFor: Duration = Duration.ZERO,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpenContext) return false
        return stallTimeout == other.stallTimeout &&
            proxy == other.proxy &&
            segmentStore == other.segmentStore &&
            downloadStore == other.downloadStore &&
            offline == other.offline &&
            decoderTuning == other.decoderTuning &&
            itemKeys == other.itemKeys &&
            readsPackets == other.readsPackets &&
            retryOpenFor == other.retryOpenFor
    }

    override fun hashCode(): Int {
        var result = stallTimeout.hashCode()
        result = 31 * result + proxy.hashCode()
        result = 31 * result + segmentStore.hashCode()
        result = 31 * result + downloadStore.hashCode()
        result = 31 * result + offline.hashCode()
        result = 31 * result + decoderTuning.hashCode()
        result = 31 * result + itemKeys.hashCode()
        result = 31 * result + readsPackets.hashCode()
        result = 31 * result + retryOpenFor.hashCode()
        return result
    }

    override fun toString(): String =
        "OpenContext(stallTimeout=$stallTimeout, proxy=$proxy, segmentStore=$segmentStore, " +
            "downloadStore=$downloadStore, offline=$offline, decoderTuning=$decoderTuning, itemKeys=$itemKeys, " +
            "readsPackets=$readsPackets, retryOpenFor=$retryOpenFor)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        stallTimeout: Duration = this.stallTimeout,
        proxy: NetworkProxy? = this.proxy,
        segmentStore: SegmentStore? = this.segmentStore,
        downloadStore: SegmentStore? = this.downloadStore,
        offline: Boolean = this.offline,
        decoderTuning: DecoderTuning = this.decoderTuning,
        itemKeys: ItemKeys? = this.itemKeys,
        readsPackets: Boolean = this.readsPackets,
        retryOpenFor: Duration = this.retryOpenFor,
    ): OpenContext = OpenContext(
        stallTimeout = stallTimeout,
        proxy = proxy,
        segmentStore = segmentStore,
        downloadStore = downloadStore,
        offline = offline,
        decoderTuning = decoderTuning,
        itemKeys = itemKeys,
        readsPackets = readsPackets,
        retryOpenFor = retryOpenFor,
    )
}
