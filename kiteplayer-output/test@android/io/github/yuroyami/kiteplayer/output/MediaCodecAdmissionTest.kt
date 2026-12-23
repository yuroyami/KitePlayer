package io.github.yuroyami.kiteplayer.output

import android.media.MediaFormat
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which ordinary files the view's own MediaCodec decoder takes. */
class MediaCodecAdmissionTest {

    /** An untagged file keeps this library's guess, which Android's own default does not share (#1401). */
    @Test
    fun anUntaggedStreamNamesTheGuessedStandard() {
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, mediaCodecColorHints(ColorSpaceInfo.guessFor(3840, 2160)).standard)
        assertEquals(MediaFormat.COLOR_STANDARD_BT709, mediaCodecColorHints(ColorSpaceInfo.guessFor(1920, 1080)).standard)
        assertTrue(
            mediaCodecColorHints(ColorSpaceInfo.guessFor(960, 540)).standard in
                setOf(MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC),
        )
        assertNull(mediaCodecColorHints(ColorSpaceInfo.guessFor(3840, 2160)).range, "a guessed range is not sent")
    }
}
