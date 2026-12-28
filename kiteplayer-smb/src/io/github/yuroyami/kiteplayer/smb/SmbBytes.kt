package io.github.yuroyami.kiteplayer.smb

/** A growing little-endian byte buffer, for building SMB and NTLM messages. */
internal class LeWriter(capacity: Int = 128) {
    private var bytes = ByteArray(capacity)
    var size: Int = 0
        private set

    private fun room(more: Int) {
        if (size + more <= bytes.size) return
        bytes = bytes.copyOf(maxOf(bytes.size * 2, size + more))
    }

    fun u8(value: Int): LeWriter = apply {
        room(1)
        bytes[size++] = value.toByte()
    }

    fun u16(value: Int): LeWriter = apply {
        room(2)
        bytes[size++] = value.toByte()
        bytes[size++] = (value ushr 8).toByte()
    }

    fun u32(value: Int): LeWriter = apply {
        room(4)
        for (i in 0 until 4) bytes[size++] = (value ushr (8 * i)).toByte()
    }

    fun u64(value: Long): LeWriter = apply {
        room(8)
        for (i in 0 until 8) bytes[size++] = (value ushr (8 * i)).toByte()
    }

    fun bytes(value: ByteArray): LeWriter = apply {
        room(value.size)
        value.copyInto(bytes, size)
        size += value.size
    }

    fun zeros(count: Int): LeWriter = apply {
        room(count)
        size += count
    }

    /** Pads with zeros until [size] is a multiple of [alignment]. */
    fun align(alignment: Int): LeWriter = apply { while (size % alignment != 0) u8(0) }

    fun putU16(at: Int, value: Int) {
        bytes[at] = value.toByte()
        bytes[at + 1] = (value ushr 8).toByte()
    }

    fun putU32(at: Int, value: Int) {
        for (i in 0 until 4) bytes[at + i] = (value ushr (8 * i)).toByte()
    }

    fun toByteArray(): ByteArray = bytes.copyOf(size)
}

internal fun ByteArray.u8(at: Int): Int = this[at].toInt() and 0xFF

internal fun ByteArray.u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)

internal fun ByteArray.u32(at: Int): Int = u16(at) or (u16(at + 2) shl 16)

internal fun ByteArray.u64(at: Int): Long = (u32(at).toLong() and 0xFFFFFFFFL) or (u32(at + 4).toLong() shl 32)

internal fun ByteArray.putU32(at: Int, value: Int) {
    for (i in 0 until 4) this[at + i] = (value ushr (8 * i)).toByte()
}

internal fun ByteArray.putU64(at: Int, value: Long) {
    for (i in 0 until 8) this[at + i] = (value ushr (8 * i)).toByte()
}

/** Compares [expected] with the bytes of [actual] from [at] in a time that does not depend on where they differ. */
internal fun sameBytes(expected: ByteArray, actual: ByteArray, at: Int): Boolean {
    if (at < 0 || at + expected.size > actual.size) return false
    var difference = 0
    for (i in expected.indices) difference = difference or (expected[i].toInt() xor actual[at + i].toInt())
    return difference and 0xFF == 0
}

/** The text of [size] bytes from [from] on, in UTF-16LE. */
internal fun ByteArray.utf16le(from: Int, size: Int): String = CharArray(size / 2) { u16(from + 2 * it).toChar() }.concatToString()

/** UTF-16LE, the encoding of every name in SMB and NTLM. */
internal fun String.utf16le(): ByteArray {
    val out = ByteArray(length * 2)
    for (i in indices) {
        val c = this[i].code
        out[2 * i] = c.toByte()
        out[2 * i + 1] = (c ushr 8).toByte()
    }
    return out
}
