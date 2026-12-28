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
private class HeadphoneSink(private val spatialized: Boolean, override var playsOnHeadphones: Boolean? = null) : AudioSink {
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

    /** What the right ear hears of a level that is only on the left, after the crossfeed settled. */
    private suspend fun crossed(
        onlyOnHeadphones: Boolean,
        onHeadphones: Boolean?,
        spatialized: Boolean = false,
        binaural: Boolean = false,
        source: AudioFormat = AudioFormat(48_000, 2, SampleFormat.F32),
    ): Boolean {
        val audio = AudioPlayback(HeadphoneSink(spatialized, onHeadphones), TestClock())
        audio.binauralDownmix = binaural
        audio.setCrossfeed(1f, onlyOnHeadphones)
        audio.open(source)
        audio.submitDecoded(pts(0), FloatArray(480 * source.channels), 480, source)
        return (audio.crossfeedActive).also { audio.close() }
    }

    @Test
    fun theCrossfeedFollowsTheHeadphonesAndNeverPlacesASoundTwice() = runTest {
        for (device in listOf(true, false, null)) assertTrue(crossed(onlyOnHeadphones = false, onHeadphones = device))
        assertTrue(crossed(onlyOnHeadphones = true, onHeadphones = true))
        assertFalse(crossed(onlyOnHeadphones = true, onHeadphones = false), "speakers stay as they are")
        assertFalse(crossed(onlyOnHeadphones = true, onHeadphones = null), "an unknown output stays as it is")
        assertFalse(crossed(onlyOnHeadphones = false, onHeadphones = true, spatialized = true), "the system places the sound")
        assertFalse(crossed(onlyOnHeadphones = false, onHeadphones = true, binaural = true, source = surround), "the binaural downmix places the sound")
        assertTrue(crossed(onlyOnHeadphones = false, onHeadphones = true, binaural = true), "stereo has no binaural downmix")
    }

    @Test
    fun aSystemThatSpatialisesKeepsThePlainDownmix() = runTest {
        assertFalse(folds(binaural = true, spatialized = true), "the sound was placed twice")
    }
}
