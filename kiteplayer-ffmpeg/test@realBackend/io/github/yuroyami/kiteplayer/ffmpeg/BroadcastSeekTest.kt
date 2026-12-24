package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.HwdecPolicy
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.TrackKind
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A seek in a transport or a program stream reaches the picture of its target (#1795). With B-frames
 * the first picture of such a file decodes before the content starts, which once made a seek between
 * the start and the second keyframe land on the second one.
 */
class BroadcastSeekTest {

    @Test
    fun aSeekReachesThePictureOfItsTarget() = runBlocking {
        val mediaDir = formatMatrixMediaDir() ?: return@runBlocking
        val wrong = mutableListOf<String>()
        for ((clip, last) in listOf("ts-gop10.ts" to 19, "ts-gop2.ts" to 5, "ps-gop2.mpg" to 5, "ts-one-key.ts" to 3)) {
            for (second in listOf(0, 1, 5, 8, last).distinct().filter { it <= last }) {
                val target = second * 1_000_000L
                val shown = firstPictureFrom("$mediaDir/$clip", target)
                if (shown == null || shown > target + ONE_PICTURE_US) {
                    wrong += "$clip at $second s: ${shown?.let { "${it / 1000} ms" } ?: "no picture"}"
                }
            }
        }
        assertEquals(emptyList(), wrong, "seeks that showed a later picture")
    }

    /** The time of the first picture that shows at or after [target], after a seek there. */
    private suspend fun firstPictureFrom(path: String, target: Long): Long? {
        val source = openSource(MediaItem(path))
        try {
            val video = source.streams.first { it.kind == TrackKind.Video }
            source.selectStreams(setOf(video.index))
            source.seekToKeyframe(Pts(target))
            val decoder = checkNotNull(source.videoDecoderFactories().firstNotNullOfOrNull { it.create(video, HwdecPolicy.Off) })
            try {
                var found: Long? = null
                fun take(frame: VideoFrame) = frame.use { if (found == null && it.pts.micros >= target) found = it.pts.micros }
                while (found == null) {
                    val packet = source.readPacket()
                    try {
                        while (!decoder.send(packet)) take(checkNotNull(decoder.receive()))
                        while (true) take(decoder.receive() ?: break)
                    } finally {
                        packet?.close()
                    }
                    if (packet == null) break
                }
                return found
            } finally {
                decoder.close()
            }
        } finally {
            source.close()
        }
    }

    private companion object {
        /** One picture of the clips at 25 a second, and the few milliseconds the first one stands after the sound. */
        const val ONE_PICTURE_US = 41_000L
    }
}
