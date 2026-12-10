package io.github.yuroyami.kiteplayer.nfs

/** Writes XDR (RFC 4506): big-endian words, and opaque data padded to a multiple of four. */
internal class XdrWriter(capacity: Int = 128) {
    private var bytes = ByteArray(capacity)
    var size: Int = 0
        private set

    fun u32(value: Int): XdrWriter {
        room(4)
        bytes[size] = (value ushr 24).toByte()
        bytes[size + 1] = (value ushr 16).toByte()
        bytes[size + 2] = (value ushr 8).toByte()
        bytes[size + 3] = value.toByte()
        size += 4
        return this
    }

    fun u64(value: Long): XdrWriter = u32((value ushr 32).toInt()).u32(value.toInt())

    fun bool(value: Boolean): XdrWriter = u32(if (value) 1 else 0)

    /** Variable-length opaque data: its length, the bytes and the padding. */
    fun opaque(value: ByteArray): XdrWriter {
        u32(value.size)
        room(value.size + 3)
        value.copyInto(bytes, size)
        size += value.size
        while (size % 4 != 0) bytes[size++] = 0
        return this
    }

    fun string(value: String): XdrWriter = opaque(value.encodeToByteArray())

    fun toByteArray(): ByteArray = bytes.copyOf(size)

    private fun room(more: Int) {
        if (size + more > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + more))
    }
}

/** Reads XDR from [bytes], from [position] on. A read past the end is a protocol error. */
internal class XdrReader(private val bytes: ByteArray, var position: Int = 0, private val end: Int = bytes.size) {
    val remaining: Int get() = end - position

    fun u32(): Int {
        need(4)
        val value = ((bytes[position].toInt() and 0xFF) shl 24) or
            ((bytes[position + 1].toInt() and 0xFF) shl 16) or
            ((bytes[position + 2].toInt() and 0xFF) shl 8) or
            (bytes[position + 3].toInt() and 0xFF)
        position += 4
        return value
    }

    fun u64(): Long = (u32().toLong() shl 32) or (u32().toLong() and 0xFFFFFFFFL)

    fun bool(): Boolean = u32() != 0

    /** Variable-length opaque data, at most [limit] bytes long. */
    fun opaque(limit: Int = Int.MAX_VALUE): ByteArray {
        val length = u32()
        if (length < 0 || length > limit) throw NfsProtocolException("the server sent an item of $length bytes, where at most $limit fit")
        need(length)
        val value = bytes.copyOfRange(position, position + length)
        position += (length + 3) and 3.inv()
        return value
    }

    /** Opaque data copied straight into [into] at [at], at most [limit] bytes. Answers its length. */
    fun opaqueInto(into: ByteArray, at: Int, limit: Int): Int {
        val length = u32()
        if (length < 0 || length > limit) throw NfsProtocolException("the server sent $length bytes, where at most $limit were asked")
        need(length)
        bytes.copyInto(into, at, position, position + length)
        position += (length + 3) and 3.inv()
        return length
    }

    fun string(): String = opaque(MAX_STRING).decodeToString()

    fun skip(count: Int) {
        need(count)
        position += count
    }

    private fun need(count: Int) {
        if (count < 0 || position + count > end) throw NfsProtocolException("the server's reply ended early")
    }

    private companion object {
        const val MAX_STRING = 4096
    }
}
