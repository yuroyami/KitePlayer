package io.github.yuroyami.kiteplayer.srt

/** Reads a big-endian 32-bit word at [at]. */
internal fun ByteArray.word(at: Int): Int =
    (this[at].toInt() and 0xFF shl 24) or (this[at + 1].toInt() and 0xFF shl 16) or
        (this[at + 2].toInt() and 0xFF shl 8) or (this[at + 3].toInt() and 0xFF)

/** Writes [value] as a big-endian 32-bit word at [at]. */
internal fun ByteArray.putWord(at: Int, value: Int) {
    this[at] = (value ushr 24).toByte()
    this[at + 1] = (value ushr 16).toByte()
    this[at + 2] = (value ushr 8).toByte()
    this[at + 3] = value.toByte()
}

/**
 * The wire format of SRT, as libsrt writes it. Every packet starts with a 16-byte header of four
 * words. The first bit of word 0 tells a control packet from a data packet.
 */
internal object Srt {
    const val HEADER = 16

    // Control types, in bits 30 to 16 of word 0.
    const val HANDSHAKE = 0
    const val KEEPALIVE = 1
    const val ACK = 2
    const val NAK = 3
    const val SHUTDOWN = 5
    const val ACKACK = 6
    const val DROPREQ = 7
    const val PEERERROR = 8
    const val EXTENDED = 0x7FFF

    // Subtypes of an extended control packet.
    const val EXT_KMREQ = 3
    const val EXT_KMRSP = 4

    // Handshake types, in word 5 of the handshake body.
    const val HS_INDUCTION = 1
    const val HS_CONCLUSION = -1
    const val HS_REJECT_BASE = 1000
    const val REJECT_UNKNOWN = 1000
    const val REJECT_BADSECRET = 1010
    const val REJECT_UNSECURE = 1011

    // Handshake extension types, and the matching flags of the extension field.
    const val EXT_HSREQ = 1
    const val EXT_HSRSP = 2
    const val EXT_KM_REQUEST = 3
    const val EXT_KM_RESPONSE = 4
    const val EXT_SID = 5
    const val FLAG_HS = 1
    const val FLAG_KM = 2
    const val FLAG_CONFIG = 4

    const val MAGIC = 0x4A17
    const val HANDSHAKE_BODY = 48
    const val MTU = 1500
    const val FLOW_WINDOW = 8192

    /** The SRT version this receiver reports: 1.5.0. */
    const val VERSION = 0x010500

    /** TSBPD both ways, encryption, too-late drop, periodic NAK and the retransmit flag. */
    const val SRT_FLAGS = 0x3F

    const val SEQ_MASK = 0x7FFFFFFF
    private const val SEQ_HALF = 0x40000000

    fun isControl(packet: ByteArray): Boolean = packet[0].toInt() and 0x80 != 0
    fun controlType(packet: ByteArray): Int = packet.word(0) ushr 16 and 0x7FFF
    fun controlSubtype(packet: ByteArray): Int = packet.word(0) and 0xFFFF
    fun typeInfo(packet: ByteArray): Int = packet.word(4)
    fun sequence(packet: ByteArray): Int = packet.word(0) and SEQ_MASK
    fun destination(packet: ByteArray): Int = packet.word(12)

    /** The key that encrypted a data packet: 0 for none, 1 for the even key, 2 for the odd key. */
    fun keyFlags(packet: ByteArray): Int = packet.word(4) ushr 27 and 3

    /** Whether the sender marked a data packet as sent again. */
    fun retransmitted(packet: ByteArray): Boolean = packet.word(4) ushr 26 and 1 != 0

    /** How far [a] is past [b] on the 31-bit sequence circle: negative when [a] comes first. */
    fun seqDiff(a: Int, b: Int): Int {
        val d = (a - b) and SEQ_MASK
        return if (d >= SEQ_HALF) d - (SEQ_MASK + 1) else d
    }

    fun seqNext(a: Int, step: Int = 1): Int = (a + step) and SEQ_MASK

    /** A control packet with [body] after the header. */
    fun control(type: Int, subtype: Int, info: Int, timestamp: Int, destination: Int, body: ByteArray = ByteArray(0)): ByteArray {
        val packet = ByteArray(HEADER + body.size)
        packet.putWord(0, (1 shl 31) or (type shl 16) or (subtype and 0xFFFF))
        packet.putWord(4, info)
        packet.putWord(8, timestamp)
        packet.putWord(12, destination)
        body.copyInto(packet, HEADER)
        return packet
    }

    /**
     * A NAK body: each lost sequence alone, or a run as its first number with the top bit set,
     * then its last number. At most [maxWords] words, which keeps the packet inside one datagram.
     */
    fun lossReport(lost: List<Int>, maxWords: Int = 360): ByteArray {
        val words = ArrayList<Int>()
        var i = 0
        while (i < lost.size && words.size + 2 <= maxWords) {
            var end = i
            while (end + 1 < lost.size && lost[end + 1] == seqNext(lost[end])) end++
            if (end == i) {
                words += lost[i]
            } else {
                words += lost[i] or (1 shl 31)
                words += lost[end]
            }
            i = end + 1
        }
        val body = ByteArray(words.size * 4)
        words.forEachIndexed { index, word -> body.putWord(index * 4, word) }
        return body
    }
}

/** The 48-byte body of a handshake, followed by its extensions. */
internal class Handshake(
    val version: Int,
    val encryption: Int,
    val extension: Int,
    val initialSequence: Int,
    val type: Int,
    val socketId: Int,
    val cookie: Int,
    val extensions: List<Pair<Int, ByteArray>> = emptyList(),
) {
    fun encode(): ByteArray {
        val size = Srt.HANDSHAKE_BODY + extensions.sumOf { 4 + it.second.size }
        val body = ByteArray(size)
        body.putWord(0, version)
        body.putWord(4, (encryption shl 16) or (extension and 0xFFFF))
        body.putWord(8, initialSequence)
        body.putWord(12, Srt.MTU)
        body.putWord(16, Srt.FLOW_WINDOW)
        body.putWord(20, type)
        body.putWord(24, socketId)
        body.putWord(28, cookie)
        // Bytes 32 to 47 hold the peer address, which libsrt does not need from a receiver.
        var at = Srt.HANDSHAKE_BODY
        for ((type, content) in extensions) {
            require(content.size % 4 == 0) { "A handshake extension is a whole number of words" }
            body.putWord(at, (type shl 16) or (content.size / 4))
            content.copyInto(body, at + 4)
            at += 4 + content.size
        }
        return body
    }

    fun extension(type: Int): ByteArray? = extensions.firstOrNull { it.first == type }?.second

    companion object {
        /** Reads the handshake of [packet], or null when it is too short to be one. */
        fun decode(packet: ByteArray, length: Int): Handshake? {
            if (length < Srt.HEADER + Srt.HANDSHAKE_BODY) return null
            val at = Srt.HEADER
            val extensions = ArrayList<Pair<Int, ByteArray>>()
            var next = at + Srt.HANDSHAKE_BODY
            while (next + 4 <= length) {
                val header = packet.word(next)
                val words = header and 0xFFFF
                val end = next + 4 + words * 4
                if (end > length) break
                extensions += (header ushr 16) to packet.copyOfRange(next + 4, end)
                next = end
            }
            return Handshake(
                version = packet.word(at),
                encryption = packet.word(at + 4) ushr 16,
                extension = packet.word(at + 4) and 0xFFFF,
                initialSequence = packet.word(at + 8),
                type = packet.word(at + 20),
                socketId = packet.word(at + 24),
                cookie = packet.word(at + 28),
                extensions = extensions,
            )
        }

        /** The SRT options extension: version, flags, then the receive latency over the send latency, in ms. */
        fun srtOptions(receiveLatencyMs: Int, sendLatencyMs: Int): ByteArray = ByteArray(12).also {
            it.putWord(0, Srt.VERSION)
            it.putWord(4, Srt.SRT_FLAGS)
            it.putWord(8, (receiveLatencyMs.coerceIn(0, 0xFFFF) shl 16) or sendLatencyMs.coerceIn(0, 0xFFFF))
        }

        /**
         * The stream id extension. libsrt reverses the bytes of each 4-byte word of this text and
         * pads it with zeros to a whole word.
         */
        fun streamIdExtension(text: String): ByteArray {
            val bytes = text.encodeToByteArray()
            val out = ByteArray((bytes.size + 3) / 4 * 4)
            for (i in bytes.indices) out[i / 4 * 4 + (3 - i % 4)] = bytes[i]
            return out
        }

        fun streamIdText(extension: ByteArray): String {
            val bytes = ByteArray(extension.size)
            for (i in extension.indices) bytes[i] = extension[i / 4 * 4 + (3 - i % 4)]
            var end = bytes.size
            while (end > 0 && bytes[end - 1] == 0.toByte()) end--
            return bytes.decodeToString(0, end)
        }
    }
}
