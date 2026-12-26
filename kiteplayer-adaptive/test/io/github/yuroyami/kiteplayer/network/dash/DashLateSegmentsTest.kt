package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.spi.ResourceGone
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A live stream whose segments come later than its manifest says (#1895). They are two seconds long, number
 * zero starts at 1970, and the clock is virtual and starts at 100.1 s, when number 49 is the newest.
 */
@OptIn(KitePlayerInternalApi::class, ExperimentalCoroutinesApi::class)
class DashLateSegmentsTest {

    private val base = "https://example.test/live/manifest.mpd"
    private val asked = mutableListOf<Int>()

    private fun set() = """<AdaptationSet id="1" mimeType="video/mp4"><SegmentTemplate initialization="i.mp4" media="v-${'$'}Number$.m4s" """ +
        """startNumber="0" timescale="1" duration="2"/><Representation id="v" bandwidth="1000"/></AdaptationSet>"""

    private fun TestScope.reader(late: Double, missing: Set<Int> = emptySet()): DashHlsMediaIo {
        val text = """<MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT500S" timeShiftBufferDepth="PT20S">""" +
            """<Period id="p" start="PT0S">${set()}</Period></MPD>"""
        val manifest = DashManifestParser.parse(text, base)
        fun now() = 100_100_000L + currentTime * 1_000
        return DashHlsMediaIo(
            DashHls.presentation(manifest.periods.first(), live = true), manifest, base, DashUrlPolicy.Default,
            { url ->
                val number = url.substringAfterLast('-').substringBefore('.').toInt()
                asked += number
                if (number in missing || now() < (number + 1) * 2_000_000L + (late * 1_000_000).toLong()) throw Exception("404", ResourceGone())
                BytesIo(ByteArray(0))
            },
            { manifest }, ::now,
        )
    }

    private suspend fun DashHlsMediaIo.last(): Int {
        val playlist = assertNotNull(openRelated("https://${DashHls.HOST}/0-0.m3u8"))
        val bytes = ByteArray(1 shl 16)
        val text = bytes.decodeToString(0, playlist.read(bytes, 0, bytes.size))
        return text.lines().last { it.endsWith(".m4s") }.substringAfterLast('-').removeSuffix(".m4s").toInt()
    }

    private suspend fun DashHlsMediaIo.segment(number: Int): MediaIo? = openRelated("https://example.test/live/v-$number.m4s")

    @Test
    fun aSegmentThatIsNotThereYetIsAskedForAgain() = runTest {
        for (late in listOf(0.5, 1.5, 3.0, 5.0, 7.0)) {
            val from = currentTime
            val io = reader(late)
            val newest = io.last()
            assertNotNull(io.segment(newest), "$late s late")
            assertTrue(currentTime - from <= late * 1_000 + 400, "$late s late took ${currentTime - from} ms")
        }
    }

    @Test
    fun aStreamThatIsAlwaysLateIsListedLater() = runTest {
        val io = reader(1.5)
        val first = io.last()
        assertEquals(49, first)
        io.segment(first)
        testScheduler.advanceTimeBy(400)
        assertEquals(50, io.last(), "one late segment changes nothing")
        io.segment(50)
        asked.clear()
        // Number 51 ends at 104 s.
        testScheduler.advanceTimeBy(104_500 - 100_100 - currentTime)
        assertEquals(50, io.last())
        testScheduler.advanceTimeBy(1_500)
        assertEquals(51, io.last())
        io.segment(51)
        assertEquals(listOf(51), asked, "it is there when it is listed")
    }

    @Test
    fun aSegmentThatNeverComesIsGivenUpOnceTheNextIsThere() = runTest {
        val io = reader(0.0, missing = setOf(49))
        io.last()
        assertFailsWith<Exception> { io.segment(49) }
        assertTrue(currentTime in 1_900..2_800, "after $currentTime ms")
    }

    @Test
    fun anOldSegmentThatIsMissingCostsNoTime() = runTest {
        val io = reader(0.0, missing = setOf(45))
        io.last()
        assertFailsWith<Exception> { io.segment(45) }
        assertEquals(0L, currentTime)
    }
}
