package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.AudioTap
import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.SampleFormat

/**
 * Hands [seconds] of the drum loop to the tap the way the player does: stereo blocks of 1024
 * frames in one reused array, each stamped with the time it plays at. The feed's own tests in
 * kiteplayer-analysis have the same helper.
 */
internal fun AudioTap.hear(
    fromMicros: Long,
    seconds: Float,
    sampleRate: Int = 44_100,
    generation: Generation? = null,
    afterBlock: () -> Unit = {},
) {
    val mono = SyntheticSong.drumLoop(seconds, sampleRate = sampleRate)
    val format = AudioFormat(sampleRate, 2, SampleFormat.F32)
    val block = FloatArray(BLOCK_FRAMES * 2)
    var start = 0
    while (start < mono.size) {
        val frames = minOf(BLOCK_FRAMES, mono.size - start)
        for (i in 0 until frames) {
            block[2 * i] = mono[start + i]
            block[2 * i + 1] = mono[start + i]
        }
        val pts = Pts(fromMicros + start * 1_000_000L / sampleRate)
        if (generation == null) onAudio(pts, block, frames, format) else onAudio(generation, pts, block, frames, format)
        afterBlock()
        start += frames
    }
}

private const val BLOCK_FRAMES = 1024
