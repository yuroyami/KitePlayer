@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.ViewerPresses
import io.github.yuroyami.kiteplayer.internal.viewerMayLeave
import io.github.yuroyami.kiteplayer.internal.viewerMaySeek
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A course that must be watched in full (#1810). */
class ViewerRulesTest {

    private val course = ViewerRules(ViewerSeeking.UpToFurthest, fasterSpeed = false)

    private suspend fun TestScope.opened(rules: ViewerRules, others: List<MediaItem> = emptyList(), start: Int = 0): Pair<CoreHarness, KitePlayer> {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, hasVideo = false))
        harness.core.openQueue(listOf(MediaItem("scripted://course", viewerRules = rules)) + others, start)
        return harness to KitePlayer(harness.core)
    }

    private fun assertNear(expected: Duration, actual: Duration, what: String = "") =
        assertTrue((actual - expected).absoluteValue < 300.milliseconds, "$what: $actual is not near $expected")

    @Test
    fun aViewerGoesNoFurtherThanTheFurthestPlaceSeen() = runTest {
        val (harness, player) = opened(course)
        val viewer = ViewerPresses(player)
        player.play()
        harness.run(10.seconds)
        player.pause()
        harness.run(500.milliseconds)
        val seen = player.progress.value.furthest
        assertNear(player.position(), seen, "the furthest place")
        viewer.requestSeek(50.seconds)
        harness.run(1.seconds)
        assertNear(seen, player.position(), "a jump ahead")
        viewer.requestSeekBy((-6).seconds)
        harness.run(1.seconds)
        assertNear(seen - 6.seconds, player.position(), "a step back")
        assertEquals(seen, player.progress.value.furthest, "going back forgot what was seen")
        viewer.requestSeekBy(2.seconds)
        harness.run(1.seconds)
        assertNear(seen - 4.seconds, player.position(), "a step inside the part that was seen")
        viewer.seek(20.seconds)
        harness.run(1.seconds)
        assertNear(seen, player.position(), "a jump past the furthest place")
        player.setFurthestPosition(30.seconds)
        harness.run(300.milliseconds)
        viewer.seek(28.seconds)
        harness.run(1.seconds)
        assertNear(28.seconds, player.position(), "a place that another device saw")
        player.seek(45.seconds)
        harness.run(1.seconds)
        assertNear(45.seconds, player.position(), "a call of the app")
        assertNear(45.seconds, player.progress.value.furthest, "the place where the app's call landed")
        player.closeAndAwait()
    }

    @Test
    fun nowhereAllowsNoJumpAndTheAppStillJumps() = runTest {
        val (harness, player) = opened(ViewerRules(ViewerSeeking.Nowhere))
        val viewer = ViewerPresses(player)
        player.play()
        harness.run(10.seconds)
        player.pause()
        harness.run(300.milliseconds)
        val at = player.position()
        assertFalse(viewerMaySeek(player.state.value))
        viewer.requestSeek(1.seconds)
        viewer.requestSeekBy((-5).seconds)
        viewer.seek(2.seconds)
        viewer.previousOrRestart()
        harness.run(1.seconds)
        assertEquals(at, player.position())
        player.seek(3.seconds)
        harness.run(500.milliseconds)
        assertNear(3.seconds, player.position())
        player.closeAndAwait()
    }

    @Test
    fun theNextItemWaitsUntilTheCourseWasSeen() = runTest {
        val (harness, player) = opened(course, listOf(MediaItem("scripted://second", viewerRules = course)))
        val viewer = ViewerPresses(player)
        player.play()
        harness.run(5.seconds)
        viewer.next()
        harness.run(500.milliseconds)
        assertEquals(0, player.state.value.queueIndex, "the viewer left a course that was not seen")
        player.setFurthestPosition(60.seconds)
        harness.run(300.milliseconds)
        assertTrue(viewerMayLeave(player.state.value, player.progress.value))
        viewer.next()
        harness.run(2.seconds)
        assertEquals(1, player.state.value.queueIndex)
        assertTrue(player.progress.value.furthest < 5.seconds, "the second item took the place of the first")
        player.previous()
        harness.run(1.seconds)
        assertEquals(60.seconds, player.progress.value.furthest, "the first item lost its place")
        player.closeAndAwait()
    }

    @Test
    fun aFasterSpeedOfTheViewerEndsWhereItIsForbidden() = runTest {
        for (byViewer in listOf(true, false)) {
            val (harness, player) = opened(ViewerRules(), listOf(MediaItem("scripted://second", viewerRules = course)))
            val viewer = ViewerPresses(player)
            if (byViewer) viewer.setSpeed(2.0) else player.setSpeed(2.0)
            player.play()
            harness.run(1.seconds)
            assertEquals(2.0, player.state.value.speed)
            player.next()
            harness.run(1.seconds)
            assertEquals(if (byViewer) 1.0 else 2.0, player.state.value.speed, "by the viewer: $byViewer")
            viewer.setSpeed(1.5)
            harness.run(300.milliseconds)
            assertEquals(1.0, player.state.value.speed)
            viewer.setSpeed(0.75)
            harness.run(300.milliseconds)
            assertEquals(0.75, player.state.value.speed)
            player.closeAndAwait()
        }
    }

    /** A finger that rested on the picture gives the app its speed back (review of #1621). */
    @Test
    fun aSpeedOfTheAppStaysAfterTheViewerHeldThePicture() = runTest {
        val (harness, player) = opened(ViewerRules(), listOf(MediaItem("scripted://second", viewerRules = course)))
        val viewer = ViewerPresses(player)
        player.setSpeed(1.5)
        player.play()
        harness.run(1.seconds)
        viewer.setSpeed(2.0)
        harness.run(300.milliseconds)
        viewer.setSpeed(1.5)
        harness.run(300.milliseconds)
        player.next()
        harness.run(1.seconds)
        assertEquals(1.5, player.state.value.speed)
        player.closeAndAwait()
    }

    @Test
    fun aMementoKeepsTheFurthestPlaces() = runTest {
        val second = MediaItem("scripted://second", viewerRules = course)
        val (harness, player) = opened(course, listOf(second))
        player.setFurthestPosition(40.seconds)
        player.setFurthestPosition(12.seconds, queueIndex = 1)
        harness.run(300.milliseconds)
        val memento = PlayerMemento.fromProperties(player.memento().asProperties())
        assertEquals(listOf(40.seconds, 12.seconds), memento.furthestPositions)
        assertEquals(course, memento.queue.last().viewerRules)
        player.closeAndAwait()

        val other = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, hasVideo = false))
        val back = KitePlayer(other.core)
        back.restore(memento)
        other.run(500.milliseconds)
        assertEquals(40.seconds, back.progress.value.furthest)
        assertFailsWith<IllegalArgumentException> { back.restore(memento.copy(furthestPositions = listOf(1.seconds))) }
        assertFailsWith<IllegalArgumentException> { back.setFurthestPosition((-1).seconds) }
        back.closeAndAwait()
    }
}
