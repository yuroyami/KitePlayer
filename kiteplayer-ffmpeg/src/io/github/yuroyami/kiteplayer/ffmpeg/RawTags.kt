package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.TagDecoder
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update

/**
 * Keeps the tags of one input that are not UTF-8 (#1822). Such a tag becomes one character for each of its bytes, the form
 * that FFmpeg gives an ID3 text in, so the source can read all of them together once it has them.
 */
internal class RawTags : TagDecoder {
    private val texts = atomic(emptySet<String>())

    /** Whether no tag of the input had other bytes than UTF-8 so far. */
    val isEmpty: Boolean get() = texts.value.isEmpty()

    /** Whether [text] stands for the bytes of a tag. */
    operator fun contains(text: String): Boolean = text in texts.value

    override fun decode(key: String, bytes: ByteArray): String {
        val text = CharArray(bytes.size) { (bytes[it].toInt() and 0xFF).toChar() }.concatToString()
        texts.update { it + text }
        return text
    }
}
