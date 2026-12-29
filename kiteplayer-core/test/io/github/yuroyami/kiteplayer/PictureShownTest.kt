package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

/** Whether the open item has shown a picture, which a poster waits for (#1728). */
class PictureShownTest {
    @Test
    fun eachItemStartsWithoutAPictureAndGetsOne() = runTest(timeout = 30.seconds) {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 3_000_000))
        harness.attachRenderer()
        val seen = mutableListOf<Boolean>()
        val watch = launch { harness.core.pictureShown.collect { seen += it } }
        harness.run(10.milliseconds)
        harness.core.openQueue(listOf(MediaItem("scripted://one"), MediaItem("scripted://two")), 0)
        harness.core.play()
        harness.run(500.milliseconds)
        assertEquals(listOf(false, true), seen)
        harness.core.queueNext()
        harness.run(500.milliseconds)
        assertEquals(listOf(false, true, false, true), seen)
        harness.core.stop()
        harness.run(100.milliseconds)
        assertFalse(harness.core.pictureShown.value)
        watch.cancel()
        harness.close()
    }

    @Test
    fun soundAloneAndAFailedOpenShowNone() = runTest(timeout = 30.seconds) {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 3_000_000, hasVideo = false))
        harness.core.open(MediaItem("scripted://song"))
        harness.core.play()
        harness.run(500.milliseconds)
        assertFalse(harness.core.pictureShown.value)
        harness.core.stop()
        harness.backend.openFailureFor = { IllegalStateException("broken") }
        val _ = assertFailsWith<PlaybackException> { harness.core.open(MediaItem("scripted://broken")) }
        assertFalse(harness.core.pictureShown.value)
        harness.close()
    }

    @Test
    fun aFilmThatRepeatsKeepsItsPicture() = runTest(timeout = 30.seconds) {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 1_000_000))
        harness.attachRenderer()
        harness.core.open(MediaItem("scripted://one"))
        harness.core.play()
        harness.run(300.milliseconds)
        assertTrue(harness.core.pictureShown.value)
        harness.core.seek(io.github.yuroyami.kiteplayer.Pts(0), io.github.yuroyami.kiteplayer.SeekMode.Precise)
        harness.run(200.milliseconds)
        assertTrue(harness.core.pictureShown.value)
        harness.close()
    }
}
