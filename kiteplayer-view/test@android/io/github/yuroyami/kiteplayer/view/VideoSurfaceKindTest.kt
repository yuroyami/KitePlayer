package io.github.yuroyami.kiteplayer.view

import io.github.yuroyami.kiteplayer.DisplayRateMatch
import kotlin.test.Test
import kotlin.test.assertEquals

/** How a view picks what it shows its picture in, and what a texture gives up (#1445). */
class VideoSurfaceKindTest {

    @Test
    fun aLayoutNamesTheKindAndEverythingElseIsTheDefault() {
        assertEquals(VideoSurfaceKind.Texture, surfaceKindOf("texture"))
        assertEquals(VideoSurfaceKind.Texture, surfaceKindOf("Texture"))
        assertEquals(VideoSurfaceKind.Overlay, surfaceKindOf("overlay"))
        assertEquals(VideoSurfaceKind.Overlay, surfaceKindOf("something"))
        assertEquals(VideoSurfaceKind.Overlay, surfaceKindOf(null as String?))
    }

    @Test
    fun aTextureNeverAsksTheDisplayForARate() {
        for (asked in DisplayRateMatch.entries) {
            assertEquals(DisplayRateMatch.Off, rateMatchFor(VideoSurfaceKind.Texture, asked))
            assertEquals(asked, rateMatchFor(VideoSurfaceKind.Overlay, asked))
        }
    }
}
