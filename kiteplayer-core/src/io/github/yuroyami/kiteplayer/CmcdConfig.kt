package io.github.yuroyami.kiteplayer

/**
 * Tells the delivery network how playback goes, in the form of CTA-5004, Common Media Client Data version 1 (#1578).
 *
 * With [NetworkConfig.cmcd] set, each request of a playlist, a manifest, a segment, a key or a plain file carries a few short
 * values, such as the bit rate of the segment and how much is buffered. The network joins them with its logs. Nothing about
 * the viewer is sent: no name, no address of the page, no device. `docs/streaming.md` lists every value.
 */
public class CmcdConfig @Throws(IllegalArgumentException::class) constructor(
    /**
     * Names the content to the delivery network, up to 64 characters, or null to name none. It is the same for every item, so
     * in a queue [itemIdIsContentId] fits better.
     */
    public val contentId: String? = null,
    /** Takes [MediaItem.id] as the content id of an item that has one, and [contentId] for the others. */
    public val itemIdIsContentId: Boolean = false,
    /** Names the playback session, up to 64 characters. Null, the default, makes a random one for each item that opens. */
    public val sessionId: String? = null,
    /** Where the values go. */
    public val placement: CmcdPlacement = CmcdPlacement.Automatic,
    /** The values that may be sent. Take out what the delivery network must not learn. */
    public val keys: Set<CmcdKey> = CmcdKey.entries.toSet(),
) {
    init {
        for ((name, id) in listOf("contentId" to contentId, "sessionId" to sessionId)) {
            require(id == null || id.length in 1..MAX_ID) { "$name must have 1 to $MAX_ID characters, had ${id?.length}" }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CmcdConfig) return false
        return contentId == other.contentId &&
            itemIdIsContentId == other.itemIdIsContentId &&
            sessionId == other.sessionId &&
            placement == other.placement &&
            keys == other.keys
    }

    override fun hashCode(): Int {
        var result = contentId.hashCode()
        result = 31 * result + itemIdIsContentId.hashCode()
        result = 31 * result + sessionId.hashCode()
        result = 31 * result + placement.hashCode()
        result = 31 * result + keys.hashCode()
        return result
    }

    override fun toString(): String =
        "CmcdConfig(contentId=$contentId, itemIdIsContentId=$itemIdIsContentId, sessionId=$sessionId, placement=$placement, keys=$keys)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        contentId: String? = this.contentId,
        itemIdIsContentId: Boolean = this.itemIdIsContentId,
        sessionId: String? = this.sessionId,
        placement: CmcdPlacement = this.placement,
        keys: Set<CmcdKey> = this.keys,
    ): CmcdConfig = CmcdConfig(
        contentId = contentId,
        itemIdIsContentId = itemIdIsContentId,
        sessionId = sessionId,
        placement = placement,
        keys = keys,
    )

    internal companion object {
        /** The longest id that CTA-5004 allows. */
        const val MAX_ID: Int = 64
    }
}

/** Where a request carries the values of [CmcdConfig]. */
public enum class CmcdPlacement {
    /** [Query] in a browser, where a header of its own costs a question to the server first, and [Headers] elsewhere. */
    Automatic,

    /** In the four headers `CMCD-Object`, `CMCD-Request`, `CMCD-Session` and `CMCD-Status`. */
    Headers,

    /** In the parameter `CMCD` of the address. A signature that covers the whole query does not allow it. */
    Query,
}

/** One value of CTA-5004. [wireName] is the name it has in a request. */
public enum class CmcdKey(public val wireName: String) {
    /** The bit rate of the requested segment, in kbit/s. */
    BitRate("br"),

    /** How much is buffered, in milliseconds. */
    BufferLength("bl"),

    /** That playback stopped for data since the last request. */
    BufferStarvation("bs"),

    /** The content id. */
    ContentId("cid"),

    /** The length of the requested segment, in milliseconds. */
    ObjectDuration("d"),

    /** How long until the buffer is empty at the present speed, in milliseconds. */
    Deadline("dl"),

    /** The throughput that the player measured, in kbit/s. */
    MeasuredThroughput("mtp"),

    /** The segment that will be asked for next, relative to this one. */
    NextObject("nor"),

    /** The bytes that will be asked for next. */
    NextRange("nrr"),

    /** Whether it is a manifest, sound, picture, text, a key or an initialization. */
    ObjectType("ot"),

    /** The playback speed, when it is not 1. */
    PlaybackRate("pr"),

    /** HLS, DASH, Smooth Streaming or another one. */
    StreamingFormat("sf"),

    /** The session id. */
    SessionId("sid"),

    /** Live or on demand. */
    StreamType("st"),

    /** That the player waits for the data, at the start, after a seek or in a stall. */
    Startup("su"),

    /** The highest bit rate that the stream offers, in kbit/s. */
    TopBitRate("tb"),
}
