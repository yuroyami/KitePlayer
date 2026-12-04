package io.github.yuroyami.kiteplayer

/**
 * One programme of the media: tracks that play together, such as one channel of a DVB recording or
 * an IPTV multiplex, which carries several channels in one transport stream (#505).
 *
 * [Tracks.programs] lists them and [Tracks.selectedProgram] names the one the player picks its
 * tracks from. [KitePlayer.selectProgram] switches to another, and [DemuxPolicy.program] names one
 * before the open.
 */
public class MediaProgram(
    /**
     * The programme number the container states, which in a transport stream is the service id
     * that the broadcaster's guide names the channel by. No other programme of the media has it.
     */
    public val number: Int,
    /** The tracks of this programme, in the order the container lists them. */
    public val tracks: List<TrackId>,
    /** The channel's name, or null when the container names none. */
    public val name: String? = null,
    /** Who provides the channel, or null when the container says nothing. */
    public val provider: String? = null,
    /** Every tag the container gives the programme. */
    public val metadata: Map<String, String> = emptyMap(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaProgram) return false
        return number == other.number &&
            tracks == other.tracks &&
            name == other.name &&
            provider == other.provider &&
            metadata == other.metadata
    }

    override fun hashCode(): Int {
        var result = number.hashCode()
        result = 31 * result + tracks.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + provider.hashCode()
        result = 31 * result + metadata.hashCode()
        return result
    }

    override fun toString(): String =
        "MediaProgram(number=$number, tracks=$tracks, name=$name, provider=$provider, " +
            "metadata=$metadata)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        number: Int = this.number,
        tracks: List<TrackId> = this.tracks,
        name: String? = this.name,
        provider: String? = this.provider,
        metadata: Map<String, String> = this.metadata,
    ): MediaProgram = MediaProgram(
        number = number,
        tracks = tracks,
        name = name,
        provider = provider,
        metadata = metadata,
    )
}
