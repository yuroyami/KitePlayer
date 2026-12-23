package io.github.yuroyami.kiteplayer.view

import android.graphics.SurfaceTexture
import android.view.Surface
import io.github.yuroyami.kiteplayer.DisplayRateMatch
import io.github.yuroyami.kiteplayer.spi.HwSurfaceKind
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.RendererEvent
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.test.Test
import kotlin.test.assertEquals

/** A player set on a view that is on screen already opens with the display's facts known (#1418). */
class RendererPreparationTest {

    private class Recorded(private val calls: MutableList<String>) : AndroidPlayerViewRenderer {
        override val presentedFrames: Long get() = 0
        override val supersededFrames: Long get() = 0
        override val failedFrames: Long get() = 0
        override val events: Flow<RendererEvent> = emptyFlow()
        override fun supportedHardwareSurfaces(): Set<HwSurfaceKind> = emptySet()
        override fun supports(format: PlayerPixelFormat): Boolean = true
        override suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean = false
        override fun vsyncIntervalNanos(): Long? = null
        override fun setViewport(width: Int, height: Int, scale: Float) = Unit
        override suspend fun setOverlay(overlay: SubtitleOverlay?) = Unit
        override fun close() = Unit
        override fun setSurface(surface: Surface?) {
            calls += if (surface == null) "no surface" else "surface"
        }
        override fun setDisplayRateMatch(match: DisplayRateMatch) {
            calls += "match $match"
        }
        override fun setDisplayRefreshRate(hz: Float) {
            calls += "refresh $hz"
        }
        override fun setDisplayHdr(types: IntArray, headroom: Float) {
            calls += "hdr ${types.toList()} $headroom"
        }
    }

    @Test
    fun aRendererKnowsItsDisplayBeforeItIsHandedToAPlayer() {
        val calls = mutableListOf<String>()
        Recorded(calls).prepareForAttach(
            object : Surface(null as SurfaceTexture?) {},
            120f,
            DisplayHdrFacts(intArrayOf(2, 3), 4f),
            DisplayRateMatch.Always,
        )
        assertEquals(listOf("match Always", "surface", "refresh 120.0", "hdr [2, 3] 4.0"), calls)
    }

    /** A view outside a window has no display, and says so rather than standard range for ever. */
    @Test
    fun aViewWithNoDisplaySaysNothingAboutHdr() {
        val calls = mutableListOf<String>()
        Recorded(calls).prepareForAttach(null, 0f, null, DisplayRateMatch.Seamless)
        assertEquals(listOf("match Seamless", "no surface", "refresh 0.0"), calls)
    }
}
