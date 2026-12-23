@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.AttachableRenderer
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoRenderer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An overlay that ends around the very moment a renderer swap gives up leaves no lock taken (#1247). */
class RendererSwapDeadlineTest {

    @Test
    fun anOverlayThatEndsAtTheDeadlineLeavesTheRendererUsable() = runTest {
        for (offset in -1L..1L) {
            val attached = AttachableRenderer()
            attached.delegate = object : VideoRenderer by RecordingRenderer() {
                override suspend fun setOverlay(overlay: SubtitleOverlay?) =
                    if (overlay == null) Unit else delay(2.seconds + offset.milliseconds)
            }
            val overlay = SubtitleOverlay(images = emptyList(), viewportWidth = 640, viewportHeight = 360, contentHash = 1L)
            val upload = launch { attached.setOverlay(overlay) }
            yield()
            val _ = attached.swap(RecordingRenderer(), 2.seconds)
            upload.join()
            assertNotNull(withTimeoutOrNull(10.seconds) { attached.setOverlay(null) }, "the lock stayed taken at $offset ms")
        }
    }
}
