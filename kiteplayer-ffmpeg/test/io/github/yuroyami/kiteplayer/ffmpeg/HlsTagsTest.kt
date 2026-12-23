package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.TimedMetadata
import io.github.yuroyami.kiteplayer.network.readDatedPlaylist
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Where the ID3 tags of HLS segments land on the stream's timeline (#1416). */
class HlsTagsTest {
    private val tags = HlsTags()

    private fun read(name: String, first: Int, names: List<String>, range: Boolean = false) {
        val text = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:$first\n" + names.joinToString("") { one ->
            "#EXTINF:4,\n" + (if (range) "#EXT-X-BYTERANGE:100\n" else "") + one + "\n"
        }
        tags.read("$BASE$name", checkNotNull(readDatedPlaylist(text, "$BASE$name")))
    }

    private fun tag(vararg bytes: Byte) = TimedMetadata(Duration.ZERO, null, bytes)

    @Test
    fun aTagOfALiveStreamGoesInItsOwnSegment() {
        read("a.m3u8", 7, listOf("7.m4s", "8.m4s"))
        read("a.m3u8", 8, listOf("8.m4s", "9.m4s"))
        tags.found("${BASE}9.m4s", 0L, 500_000L, tag(1))
        assertEquals(listOf(8_500.milliseconds), tags.take().map { it.position })
        assertEquals(emptyList(), tags.take())
        // Segments 10 and 11 were never listed.
        read("a.m3u8", 12, listOf("12.m4s"))
        tags.found("${BASE}12.m4s", 0L, 0L, tag(2))
        assertEquals(listOf(20.seconds), tags.take().map { it.position })
    }

    @Test
    fun aTagInThePicturesAndTheSoundsSegmentsComesOnce() {
        read("v.m3u8", 0, listOf("v0.m4s"))
        read("s.m3u8", 0, listOf("s0.m4s"))
        tags.found("${BASE}v0.m4s", 0L, 1_000_000L, tag(1))
        tags.found("${BASE}s0.m4s", 0L, 1_021_000L, tag(1))
        tags.found("${BASE}s0.m4s", 0L, 1_021_000L, tag(2))
        assertEquals(listOf(1.seconds, 1_021.milliseconds), tags.take().map { it.position })
    }

    @Test
    fun aByteRangeIsASegmentOfItsOwn() {
        read("r.m3u8", 0, listOf("all.mp4", "all.mp4", "all.mp4"), range = true)
        tags.found("${BASE}all.mp4", 200L, 0L, tag(1))
        tags.found("${BASE}all.mp4", 0L, 5_000_000L, tag(2))
        assertEquals(listOf(8.seconds, 5.seconds), tags.take().map { it.position })
    }

    private companion object {
        const val BASE = "https://cdn.test/"
    }
}
