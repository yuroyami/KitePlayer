package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.MediaIo

/** Bytes in memory, seekable, as a segment reader serves them. */
internal class BytesIo(private val bytes: ByteArray, override val location: String? = null, override val contentType: String? = null) : MediaIo {
    private var position = 0
    override val size: Long get() = bytes.size.toLong()
    override val seekable: Boolean get() = true

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (position >= bytes.size) return -1
        val count = minOf(length, bytes.size - position)
        bytes.copyInto(into, offset, position, position + count)
        position += count
        return count
    }

    override suspend fun seek(position: Long) {
        this.position = position.toInt()
    }

    override fun close() {}
}

/** Everything this reader gives, as text. */
internal suspend fun MediaIo.text(): String = readAllBounded(this, 64L shl 20, "a test file").decodeToString()
