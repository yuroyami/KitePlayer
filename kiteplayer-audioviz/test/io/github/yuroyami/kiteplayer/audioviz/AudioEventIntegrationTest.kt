package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.Generation
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioDetection
import io.github.yuroyami.kiteplayer.audioviz.readings.AudioDetections
import io.github.yuroyami.kiteplayer.audioviz.readings.SpectrumFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.time.Duration

class AudioEventIntegrationTest {
    init { useSkiaGraphics() }

    private fun frame(at: Long, complete: Long = at, events: Array<AudioDetection> = emptyArray(),
        generation: Generation = Generation.Initial, revision: Long = 0L): SpectrumFrame = SpectrumFrame(
        at, FloatArray(4), FloatArray(4), FloatArray(4), 0.5f, 0f, 0f, 0f, 0f, 0f,
        generation = generation, analysisRevision = revision,
        detections = AudioDetections(at + 30_000L, complete, events),
    )

    private fun hit(at: Long) = AudioDetection(AudioEventKind.LowTransient, at, at + 20_000L, 0.3f, 0.8f, 0.2f)

    @Test
    fun aLongHostSuspensionDiscardsPastBurstsEvenAtSlowPlaybackRates() {
        val worker = ManualVizDispatcher()
        val feed = AudioVizFeed(worker)
        var at = 0L
        try {
            val view = AudioVizState(feed) { VizClockReading(at, 0.5) }
            view.displayDelay = Duration.ZERO
            feed.timeline.push(frame(0L))
            view.nextFrame(0L)
            feed.timeline.push(frame(100_000L, events = arrayOf(hit(50_000L), hit(100_000L))))
            feed.timeline.push(frame(200_000L, events = arrayOf(hit(200_000L))))
            at = 125_000L
            assertEquals(0, assertNotNull(view.nextFrame(1_000_000_000L).events).size)
            assertEquals(2L, view.catchUpEventDiscards)
            at = 210_000L
            assertEquals(1, assertNotNull(view.nextFrame(1_016_666_667L).events).size)
        } finally {
            feed.close()
            worker.runAll()
        }
    }

    @Test
    fun thePlayerViewDeliversDoubleHitsAndLateConfirmationsOnce() {
        val worker = ManualVizDispatcher()
        val feed = AudioVizFeed(worker)
        var at = 0L
        try {
            val view = AudioVizState(feed) { VizClockReading(at) }
            view.displayDelay = Duration.ZERO
            feed.timeline.push(frame(0L))
            view.nextFrame()
            feed.timeline.push(frame(10_000L, complete = 5_000L))
            at = 10_000L
            assertEquals(0, assertNotNull(view.nextFrame().events).size)
            feed.timeline.push(frame(30_000L, complete = 20_000L,
                events = arrayOf(hit(8_000L), hit(15_000L), hit(20_000L))))
            at = 25_000L
            val received = view.nextFrame()
            val delivery = assertNotNull(received.events)
            assertEquals(3, delivery.size)
            assertEquals(17_000L, delivery[0].lateByMicros)
            assertEquals(0.3f, received.kick)
            assertEquals(0, assertNotNull(view.nextFrame().events).size)
            assertEquals(0f, view.nextFrame().kick)
        } finally {
            feed.close()
            worker.runAll()
        }
    }
}
