package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.dsl.audioFilters
import io.github.yuroyami.kiteffmpeg.dsl.videoFilters
import io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi
import io.github.yuroyami.kiteplayer.MediaItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The typed routes onto `MediaItem.videoFilter` and `audioFilter`: the DSL compiles, the item carries the string. */
@OptIn(KitePlayerLowLevelApi::class)
class TypedFiltersTest {

    @Test
    fun aTypedChainLandsOnTheItemAsTheStringTheGoldenPins() {
        val item = MediaItem("clip.mp4").withVideoFilter(videoFilters { scale(1280, 720) })
        assertEquals("scale=1280:720", item.videoFilter)
    }

    @Test
    fun stepsJoinTheWayTheGraphBuilderReadsThem() {
        val item = MediaItem("clip.mp4").withVideoFilter(
            videoFilters {
                scale(1280, 720)
                crop(640, 360)
            },
        )
        assertEquals("scale=1280:720,crop=640:360", item.videoFilter)
    }

    @Test
    fun everythingElseOnTheItemIsLeftAlone() {
        val original = MediaItem("clip.mp4", headers = mapOf("Authorization" to "Bearer x"), formatHint = "mp4")
        val filtered = original.withVideoFilter(videoFilters { scale(-1, 480) })
        assertEquals(original.copy(videoFilter = "scale=-1:480"), filtered)
    }

    @Test
    fun anAudioChainLandsOnTheItemAndLeavesTheRestAlone() {
        val original = MediaItem("clip.mp4").withVideoFilter(videoFilters { scale(1280, 720) })
        val filtered = original.withAudioFilter(
            audioFilters {
                volume(0.5)
                atempo(1.25)
            },
        )
        assertEquals(original.copy(audioFilter = "volume=0.5,atempo=1.25"), filtered)
    }

    @Test
    fun aChainOfTheOtherKindIsRefusedByName() {
        val item = MediaItem("clip.mp4")
        val sound = assertFailsWith<IllegalArgumentException> { item.withVideoFilter(audioFilters { volume(0.5) }) }
        assertTrue("withAudioFilter" in sound.message.orEmpty(), "${sound.message}")
        val picture = assertFailsWith<IllegalArgumentException> { item.withAudioFilter(videoFilters { scale(1280, 720) }) }
        assertTrue("withVideoFilter" in picture.message.orEmpty(), "${picture.message}")
        assertEquals("hflip", item.withVideoFilter(videoFilters { raw("hflip") }).videoFilter)
        assertEquals("anull", item.withAudioFilter(audioFilters { raw("anull") }).audioFilter)
    }
}
