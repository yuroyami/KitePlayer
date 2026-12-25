package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem

/** The files of [dir] as an HLS server gives them, with [texts] in place of the files of those names. */
internal open class HlsFolder(private val dir: String) {
    val texts = HashMap<String, String>()

    /** Changes the bytes of the file with that name before they are served. */
    var edit: (name: String, bytes: ByteArray) -> ByteArray = { _, bytes -> bytes }

    fun item(name: String) = MediaItem("$BASE$name", io = { checkNotNull(reader("$BASE$name")) { "there is no $name in $dir" } })

    private fun reader(address: String): MediaIo? {
        val name = address.removePrefix(BASE)
        return Answer(address, edit(name, texts[name]?.encodeToByteArray() ?: readTestFile("$dir/$name") ?: return null))
    }

    private inner class Answer(override val location: String, private val bytes: ByteArray) : MediaIo {
        private var position = 0
        override val size: Long get() = bytes.size.toLong()
        override val seekable: Boolean get() = true
        override val contentType: String? get() = if (location.endsWith(".m3u8")) "application/vnd.apple.mpegurl" else null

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

        override suspend fun openRelated(uri: String): MediaIo? = reader(uri)
        override fun close() = Unit
    }

    private companion object {
        const val BASE = "https://cdn.test/hls/"
    }
}
