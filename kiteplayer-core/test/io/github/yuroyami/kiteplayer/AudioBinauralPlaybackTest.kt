package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.MixLayout
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioRenderCallback
import io.github.yuroyami.kiteplayer.spi.AudioSink
import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A stereo device that says whether the system spatialises what it plays (#1008). */
private class HeadphoneSink(private val spatialized: Boolean) : AudioSink {
    private val stereo = AudioFormat(48_000, 2, SampleFormat.F32)
    override suspend fun open(request: AudioFormat, render: AudioRenderCallback): AudioFormat = stereo
    override suspend fun start() = Unit
    override suspend fun stop() = Unit
    override suspend fun drain() = Unit
    override suspend fun setPaused(paused: Boolean): Boolean = true
    override val deviceBufferFrames: Int = 512
    override fun latencyNanos(): Long = 0
    override val latencyQuality: LatencyQuality = LatencyQuality.Estimated
    override val events: Flow<AudioSinkEvent> = emptyFlow()
    override val outputState: AudioOutputState get() = AudioOutputState(AudioOutputMode.Pcm, 2, 48_000, spatialized = spatialized)
    override fun close() = Unit
}

/** The binaural downmix runs only where it is asked for and the system does not place the sound itself (#1013). */
class AudioBinauralPlaybackTest {
    private val surround = AudioFormat(48_000, 6, SampleFormat.F32, channelLayoutMask = MixLayout.Surround51.mask)

    private suspend fun folds(binaural: Boolean, spatialized: Boolean): Boolean {
        val audio = AudioPlayback(HeadphoneSink(spatialized), TestClock())
        audio.binauralDownmix = binaural
        audio.open(surround)
        audio.submitDecoded(pts(0), FloatArray(480 * 6), 480, surround)
        return audio.binauralActive.also { audio.close() }
    }

    @Test
    fun aSurroundSourceOnHeadphonesFoldsBinaurallyWhenAskedFor() = runTest {
        assertTrue(folds(binaural = true, spatialized = false))
        assertFalse(folds(binaural = false, spatialized = false), "the binaural downmix ran while off")
    }

    @Test
    fun aSystemThatSpatialisesKeepsThePlainDownmix() = runTest {
        assertFalse(folds(binaural = true, spatialized = true), "the sound was placed twice")
    }
}
