package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.isAvailable
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File

/**
 * [seconds] of the sample song [name] from [from] seconds in, as mono at 48 kHz, the shape the
 * synthetic songs have. Real music is uneven where a drum loop repeats itself, and drawings have
 * passed on the loop and failed on a song (#1259).
 */
internal fun sampleSong(name: String, from: Float, seconds: Float): FloatArray = runBlocking {
    val file = sequenceOf("../kiteplayer-sample-shared/media", "kiteplayer-sample-shared/media").map { File(it, name) }.firstOrNull { it.isFile }
    assumeTrue("no $name in the sample media folder", file != null)
    assumeTrue("no desktop player on this host", KitePlayer.isAvailable)
    val out = FloatArray((seconds * 48_000).toInt())
    val player = KitePlayer()
    try {
        var decoded = 0L
        var last = 0f
        player.scanAudio(MediaItem(checkNotNull(file).absolutePath), null) { _, interleaved, frames, format ->
            val ratio = 48_000.0 / format.sampleRate
            for (frame in 0 until frames) {
                var sum = 0f
                for (channel in 0 until format.channels) sum += interleaved[frame * format.channels + channel]
                val now = sum / format.channels
                // Straight lines between the song's own samples are near enough for a picture.
                val at = (decoded - from.toDouble() * format.sampleRate) * ratio
                var index = kotlin.math.ceil(at - ratio).toInt()
                while (index <= at) {
                    if (index in out.indices) out[index] = last + (now - last) * (1.0 - (at - index) / ratio).toFloat()
                    index++
                }
                last = now
                decoded++
            }
        }
        check(decoded > 0) { "$name decoded to nothing" }
    } finally {
        player.closeAndAwait()
    }
    out
}
