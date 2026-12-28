package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.DeinterlacePolicy
import io.github.yuroyami.kiteplayer.spi.FieldOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DeinterlaceFilterTest {

    @Test
    fun autoDeinterlacesOnlyAStreamTheContainerCallsInterlaced() {
        val filter = "bwdif=mode=send_frame:parity=auto:deint=interlaced"
        assertEquals(filter, deinterlaceFilter(DeinterlacePolicy.Auto, FieldOrder.TopFirst, "h264"))
        assertEquals(filter, deinterlaceFilter(DeinterlacePolicy.Auto, FieldOrder.BottomFirst, "h264"))
        assertNull(deinterlaceFilter(DeinterlacePolicy.Auto, FieldOrder.Progressive, "dvvideo"))
        assertNull(deinterlaceFilter(DeinterlacePolicy.Auto, FieldOrder.Unknown, "h264"), "an unknown order is no reason to leave the hardware")
        assertEquals(filter, deinterlaceFilter(DeinterlacePolicy.Auto, FieldOrder.Unknown, "dvvideo"))
        assertEquals(filter, deinterlaceFilter(DeinterlacePolicy.Auto, FieldOrder.Unknown, "mpeg4"))
    }

    @Test
    fun alwaysDeinterlacesEveryFrameOfEveryStream() {
        for (order in FieldOrder.entries) {
            assertEquals("bwdif=mode=send_frame:parity=auto:deint=all", deinterlaceFilter(DeinterlacePolicy.Always, order, "h264"), "$order")
        }
    }

    @Test
    fun offNeverDeinterlaces() {
        for (order in FieldOrder.entries) assertNull(deinterlaceFilter(DeinterlacePolicy.Off, order, "mpeg4"), "$order")
    }
}
