package io.github.yuroyami.kiteplayer.output

import android.graphics.SurfaceTexture
import android.view.Surface
import io.github.yuroyami.kiteplayer.PictureCrop
import io.github.yuroyami.kiteplayer.VideoSize
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What the GL route of the view does when the view's Surface or the picture changes (#1417). */
class SurfaceHandoverTest {

    private fun surface(): Surface = object : Surface(null as SurfaceTexture?) {}

    @Test
    fun aSurfaceThatChangedDuringAStuckDrawIsTakenByTheNextDraw() {
        val letGo = AtomicInteger()
        val handover = SurfaceHandover(timeoutMillis = 50, letGo = { letGo.incrementAndGet() })
        val first = surface()
        val second = surface()
        assertTrue(handover.switchTo(first))
        val drawing = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val stuck = thread {
            handover.draw {
                drawing.countDown()
                finish.await(10, TimeUnit.SECONDS)
            }
        }
        assertTrue(drawing.await(5, TimeUnit.SECONDS))
        assertFalse(handover.switchTo(second), "the draw still holds the first Surface")
        finish.countDown()
        stuck.join()
        val before = letGo.get()
        assertSame(second, handover.draw { it })
        assertEquals(before + 1, letGo.get(), "the old window goes before the new Surface is used")
        assertSame(second, handover.draw { it })
        assertEquals(before + 1, letGo.get())
    }

    @Test
    fun aSurfaceThatGoesIsLetGoAtOnce() {
        val letGo = AtomicInteger()
        val handover = SurfaceHandover(timeoutMillis = 1_000, letGo = { letGo.incrementAndGet() })
        handover.switchTo(surface())
        letGo.set(0)
        assertTrue(handover.switchTo(null))
        assertEquals(1, letGo.get())
        assertEquals(null, handover.draw { it })
    }

    /** A broadcast that changes from 4:3 to 16:9 under the flash guard. */
    @Test
    fun aNewPictureSizeOfTheGlRouteReachesTheView() {
        val heard = mutableListOf<Triple<VideoSize, Int, PictureCrop?>>()
        val view = MediaCodecSurfaceTarget(geometryConsumer = { size, turn, crop -> heard += Triple(size, turn, crop) })
        val texture = MediaCodecSurfaceTarget()
        var turn = 90
        texture.reportGeometryOnto(view) { turn }
        texture.publishGeometry(VideoSize(720, 576), 0)
        turn = 0
        texture.publishGeometry(VideoSize(1920, 1080), 0, PictureCrop(bottom = 8))
        assertEquals(
            listOf(Triple(VideoSize(720, 576), 90, null), Triple(VideoSize(1920, 1080), 0, PictureCrop(bottom = 8))),
            heard,
        )
    }
}
