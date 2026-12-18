@file:OptIn(RawRingApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioOutputDevice
import io.github.yuroyami.kiteplayer.AudioOutputMode
import io.github.yuroyami.kiteplayer.spi.AudioFormat
import io.github.yuroyami.kiteplayer.spi.AudioSinkEvent
import io.github.yuroyami.kiteplayer.spi.RawRingApi
import io.github.yuroyami.kiteplayer.spi.SampleFormat
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The Apple sink reports spatial audio when the route places surround around the listener (#1012).
 * The route here is a fake, because this Mac has no AirPods; the open output is this Mac's own.
 */
class CoreAudioSinkSpatialTest {

    @Test
    fun onlySurroundOnASpatialRouteIsReportedAsSpatialized() {
        val state = assertNotNull(spatialOutputState(channels = 6, sampleRate = 48_000, spatialRoute = true))
        assertTrue(state.spatialized)
        assertEquals(AudioOutputMode.Pcm, state.mode)
        assertEquals(6, state.channels)
        assertEquals(48_000, state.sampleRate)
        assertNull(spatialOutputState(channels = 2, sampleRate = 48_000, spatialRoute = true), "stereo is not handed over")
        assertNull(spatialOutputState(channels = 6, sampleRate = 48_000, spatialRoute = false), "a plain route folds as before")
    }

    @Test
    fun aStereoOutputOnASpatialRouteStaysPlainAndAsksForNoNewOutput() = runBlocking {
        val devices = FakeSpatial(spatial = true)
        val sink = CoreAudioSink(
            policy = AppleAudioSessionPolicy.ApplicationManaged,
            leaseManager = sharedAppleAudioSessionLeaseManager,
            outputDevices = devices,
        )
        sink.openWithRing(AudioFormat(sampleRate = 48_000, channels = 2, sampleFormat = SampleFormat.F32)) { it.sampleRate / 4 }
        try {
            assertNull(sink.outputState, "two channels are never reported as spatialized")
            devices.spatial = false
            devices.fire()
            val asked = withTimeoutOrNull(300.milliseconds) {
                sink.events.filterIsInstance<AudioSinkEvent.FormatChangeRequested>().first()
            }
            assertNull(asked, "spatial audio changes nothing for a stereo output")
        } finally {
            sink.close()
        }
        assertNull(sink.outputState, "a closed sink reports nothing")
    }

    private class FakeSpatial(var spatial: Boolean) : AppleOutputDevices {
        var listener: (() -> Unit)? = null

        override fun watchDefaultOutput(onChange: (detail: String) -> Unit): AutoCloseable? = null
        override fun watchDevice(device: UInt, onLost: (detail: String) -> Unit): AutoCloseable? = null
        override fun devices(): List<AudioOutputDevice> = emptyList()
        override fun deviceFor(id: String): UInt? = null
        override fun spatialAudio(device: UInt): Boolean = spatial

        override fun watchRoute(device: UInt, onChange: () -> Unit): AutoCloseable {
            listener = onChange
            return AutoCloseable { listener = null }
        }

        fun fire() {
            (listener ?: error("nothing is watching the route"))()
        }
    }
}
