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
 * the proxy's host and port only, never its credentials.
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
) {
    /** The constructor from before [downloadStore], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        stallTimeout: Duration = Duration.INFINITE,
        proxy: NetworkProxy? = null,
        segmentStore: SegmentStore? = null,
    ) : this(stallTimeout, proxy, segmentStore, downloadStore = null)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OpenContext) return false
        return stallTimeout == other.stallTimeout &&
            proxy == other.proxy &&
            segmentStore == other.segmentStore &&
            downloadStore == other.downloadStore &&
            offline == other.offline &&
            decoderTuning == other.decoderTuning
    }

    override fun hashCode(): Int {
        var result = stallTimeout.hashCode()
        result = 31 * result + proxy.hashCode()
        result = 31 * result + segmentStore.hashCode()
        result = 31 * result + downloadStore.hashCode()
        result = 31 * result + offline.hashCode()
        result = 31 * result + decoderTuning.hashCode()
        return result
    }

    override fun toString(): String =
        "OpenContext(stallTimeout=$stallTimeout, proxy=$proxy, segmentStore=$segmentStore, " +
            "downloadStore=$downloadStore, offline=$offline, decoderTuning=$decoderTuning)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        stallTimeout: Duration = this.stallTimeout,
        proxy: NetworkProxy? = this.proxy,
        segmentStore: SegmentStore? = this.segmentStore,
        downloadStore: SegmentStore? = this.downloadStore,
        offline: Boolean = this.offline,
        decoderTuning: DecoderTuning = this.decoderTuning,
    ): OpenContext = OpenContext(
        stallTimeout = stallTimeout,
        proxy = proxy,
        segmentStore = segmentStore,
        downloadStore = downloadStore,
        offline = offline,
        decoderTuning = decoderTuning,
    )

    /** The copy from before [downloadStore], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        stallTimeout: Duration = this.stallTimeout,
        proxy: NetworkProxy? = this.proxy,
        segmentStore: SegmentStore? = this.segmentStore,
    ): OpenContext = copy(stallTimeout = stallTimeout, proxy = proxy, segmentStore = segmentStore, downloadStore = downloadStore)
}
