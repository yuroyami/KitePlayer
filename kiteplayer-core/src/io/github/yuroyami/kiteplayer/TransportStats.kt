package io.github.yuroyami.kiteplayer

import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO

/**
 * How good the link of a live stream is, as the reader of the stream counts it (#1372).
 * [PlaybackStats.transport] has it for an SRT stream. The counts start when the stream opens.
 */
public class TransportStats(
    /** Packets that arrived, repeated ones included. */
    public val receivedPackets: Long = 0,
    /** Packets among them that the sender had to send again. */
    public val retransmittedPackets: Long = 0,
    /** Packets that were missing when a later one arrived. */
    public val lostPackets: Long = 0,
    /** Lost packets that came back in time. */
    public val recoveredPackets: Long = 0,
    /** Lost packets that did not come back in time. The stream played on without them. */
    public val skippedPackets: Long = 0,
    /** How long a packet takes to the sender and back, smoothed over the last answers. */
    public val roundTrip: Duration = ZERO,
    /** How long the reader waits for a lost packet, as both sides agreed at the connection. */
    public val latency: Duration = ZERO,
) {
    /** [roundTrip] in milliseconds. For Java, which cannot read a [Duration]. */
    public val roundTripMillis: Long get() = roundTrip.inWholeMilliseconds

    /** [latency] in milliseconds. For Java, which cannot read a [Duration]. */
    public val latencyMillis: Long get() = latency.inWholeMilliseconds

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TransportStats) return false
        return receivedPackets == other.receivedPackets &&
            retransmittedPackets == other.retransmittedPackets &&
            lostPackets == other.lostPackets &&
            recoveredPackets == other.recoveredPackets &&
            skippedPackets == other.skippedPackets &&
            roundTrip == other.roundTrip &&
            latency == other.latency
    }

    override fun hashCode(): Int {
        var result = receivedPackets.hashCode()
        result = 31 * result + retransmittedPackets.hashCode()
        result = 31 * result + lostPackets.hashCode()
        result = 31 * result + recoveredPackets.hashCode()
        result = 31 * result + skippedPackets.hashCode()
        result = 31 * result + roundTrip.hashCode()
        result = 31 * result + latency.hashCode()
        return result
    }

    override fun toString(): String =
        "TransportStats(receivedPackets=$receivedPackets, retransmittedPackets=$retransmittedPackets, " +
            "lostPackets=$lostPackets, recoveredPackets=$recoveredPackets, skippedPackets=$skippedPackets, " +
            "roundTrip=$roundTrip, latency=$latency)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        receivedPackets: Long = this.receivedPackets,
        retransmittedPackets: Long = this.retransmittedPackets,
        lostPackets: Long = this.lostPackets,
        recoveredPackets: Long = this.recoveredPackets,
        skippedPackets: Long = this.skippedPackets,
        roundTrip: Duration = this.roundTrip,
        latency: Duration = this.latency,
    ): TransportStats = TransportStats(
        receivedPackets = receivedPackets,
        retransmittedPackets = retransmittedPackets,
        lostPackets = lostPackets,
        recoveredPackets = recoveredPackets,
        skippedPackets = skippedPackets,
        roundTrip = roundTrip,
        latency = latency,
    )
}
