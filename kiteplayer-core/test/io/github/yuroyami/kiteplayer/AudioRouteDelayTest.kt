@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/** The output that plays, and a sound delay for each output (#1753). */
class AudioRouteDelayTest {
    private val phone = AudioRoute("Speaker:Phone", "Phone", AudioRouteKind.Speaker)
    private val wireless = AudioRoute("Bluetooth:Box", "Box", AudioRouteKind.Bluetooth)

    private suspend fun CoreHarness.moveTo(route: AudioRoute) {
        sink.route = route
        run(300.milliseconds)
    }

    @Test
    fun aChangeOfTheOutputBringsItsDelayBack() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = KitePlayer(harness.core)
        harness.sink.route = wireless
        harness.openWithRenderer()
        player.setAudioDelays(emptyMap())
        player.play()
        harness.run(300.milliseconds)
        assertEquals(wireless, player.state.value.audioRoute)
        player.setAudioDelay((-200).milliseconds)

        harness.moveTo(phone)
        assertEquals(phone, player.state.value.audioRoute)
        assertEquals(Duration.ZERO, player.state.value.audioDelay, "the phone's own speaker is in time")
        player.setAudioDelay(20.milliseconds)
        harness.moveTo(wireless)
        assertEquals((-200).milliseconds, player.state.value.audioDelay)
        harness.moveTo(phone)
        assertEquals(20.milliseconds, player.state.value.audioDelay)
        val kept = mapOf(wireless.id to (-200).milliseconds, phone.id to 20.milliseconds)
        assertEquals(kept, player.state.value.audioDelays)
        assertEquals(mapOf(wireless.id to -200L, phone.id to 20L), player.state.value.audioDelaysMillis)

        player.setAudioDelays(null)
        harness.moveTo(wireless)
        assertEquals(20.milliseconds, player.state.value.audioDelay, "one delay counts for every output again")
        assertNull(player.state.value.audioDelays)
        assertEquals(emptyList(), player.warningHistory())
        harness.close()
    }

    @Test
    fun thePictureMovesWithTheOutput() = runTest {
        suspend fun shown(delays: Map<String, Duration>): Long {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
            val player = KitePlayer(harness.core)
            harness.sink.route = phone
            harness.openWithRenderer()
            player.setAudioDelays(delays)
            player.play()
            harness.run(1_000.milliseconds)
            harness.moveTo(wireless)
            harness.run(1_000.milliseconds)
            return harness.renderer!!.timestamps.last().micros.also { harness.close() }
        }
        val held = shown(emptyMap()) - shown(mapOf(wireless.id to (-200).milliseconds))
        assertEquals(200_000.0, held.toDouble(), 50_000.0, "the picture was held by $held us")
    }

    @Test
    fun theAppStoresTheDelaysAndGivesThemBack() = runTest {
        val first = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val player = KitePlayer(first.core)
        first.sink.route = wireless
        first.openWithRenderer()
        player.setAudioDelay((-150).milliseconds)
        player.setAudioDelays(mapOf("" to 5.milliseconds))
        first.run(100.milliseconds)
        assertEquals((-150).milliseconds, player.state.value.audioDelay, "the delay that was set stays with the output that plays")
        val memento = PlayerMemento.fromProperties(player.memento().asProperties())
        assertEquals(mapOf("" to 5.milliseconds, wireless.id to (-150).milliseconds), memento.audioDelays)
        assertFailsWith<IllegalArgumentException> { player.setAudioDelays(mapOf("x" to 2.hours)) }
        first.close()

        val second = CoreHarness(this, script = MediaScript(durationUs = 30_000_000))
        val back = KitePlayer(second.core)
        second.attachRenderer()
        second.sink.route = phone
        back.restore(memento)
        second.run(300.milliseconds)
        assertEquals(5.milliseconds, back.state.value.audioDelay, "an output with no delay of its own")
        second.moveTo(wireless)
        assertEquals((-150).milliseconds, back.state.value.audioDelay)
        second.close()
    }
}
