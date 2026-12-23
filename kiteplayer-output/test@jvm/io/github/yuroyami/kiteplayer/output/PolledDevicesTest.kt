package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioOutputDevice
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A device menu hears of a device that comes and goes, and of nothing else (#1182). */
class PolledDevicesTest {
    @Test
    fun onlyAChangedListIsGivenOn() = runTest {
        val speakers = AudioOutputDevice("speakers", "Speakers", isDefault = true)
        val headphones = AudioOutputDevice("headphones", "Headphones", isDefault = false)
        val answers = listOf(listOf(speakers), listOf(speakers), listOf(speakers, headphones), listOf(speakers, headphones), listOf(speakers))
        var asked = 0
        val heard = polledDevices({ answers[asked++] }, every = 2.seconds, on = StandardTestDispatcher(testScheduler)).take(3).toList()
        assertEquals(listOf(answers[0], answers[2], answers[4]), heard)
        assertEquals(5, asked)
        assertEquals(8_000L, testScheduler.currentTime, "five questions, two seconds apart")
    }
}
