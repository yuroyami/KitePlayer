package io.github.yuroyami.kiteplayer.ffmpeg

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A MicroDVD file names its frame rate in more ways than one, and FFmpeg reads them all (#1384). The
 * reader said that such a file named none, and the engine then moved every line to the video's rate.
 */
class MicroDvdRateLineTest {

    private val parser = KiteFFmpegMediaBackend().subtitleFileParser()

    private fun read(rateLines: String) = runBlocking {
        val text = "$rateLines\n{250}{300}First\n{500}{550}Second\n{750}{800}Third\n"
        assertNotNull(parser.parseOther(text.encodeToByteArray(), text, "/films/film.sub"), rateLines)
    }

    @Test
    fun everyRateLineThatFfmpegReadsCountsAsNamed() {
        for (line in listOf("{1}{1}25.000", "{0}{0}25.000", "{1}{1}25.000 fps", "{1}{1}25.000fps", "{DEFAULT}{}{C:\$0000FF}\n{1}{1}25.000")) {
            val reading = read(line)
            assertEquals("microdvd", reading.format, line)
            assertEquals(10_000_000L, reading.cues.first { it.startMicros > 1_000_000L }.startMicros, line)
            assertNull(reading.assumedFrameRate, "$line names its rate, and the reader says that it assumed one")
        }
    }

    /** A file at the rate that FFmpeg assumes looks like one that names none, so its text decides. */
    @Test
    fun aFileThatNamesTheAssumedRateCountsAsNamed() {
        assertNull(read("{1}{1}23.976").assumedFrameRate)
        assertNull(read("{0}{0}23.976 fps").assumedFrameRate)
        assertEquals(24_000.0 / 1_001.0, read("{10}{20}Zeroth").assumedFrameRate)
        assertEquals(24_000.0 / 1_001.0, read("{1}{1}Zeroth").assumedFrameRate, "words are no rate")
    }
}
