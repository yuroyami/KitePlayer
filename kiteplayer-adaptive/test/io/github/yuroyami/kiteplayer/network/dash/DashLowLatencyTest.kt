package io.github.yuroyami.kiteplayer.network.dash

import kotlin.time.Duration.Companion.seconds
import io.github.yuroyami.kiteplayer.spi.LiveLimits
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.network.StandInLatency
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A live manifest that offers its segments before they are complete, and states the delay it wants
 * (#1406). The segments are four seconds long, number zero starts at 1970, and the clock is virtual.
 */
@OptIn(KitePlayerInternalApi::class, ExperimentalCoroutinesApi::class)
class DashLowLatencyTest {

    private val base = "https://example.test/live/manifest.mpd"

    private val target = """<ServiceDescription id="0"><Latency target="3000" min="2000" max="6000"/></ServiceDescription>"""
    private val whileWritten = """availabilityTimeOffset="3.5" availabilityTimeComplete="false""""

    private fun template(attributes: String, timeline: String? = null) =
        """<SegmentTemplate initialization="i-${'$'}RepresentationID$.mp4" media="${'$'}RepresentationID$-${'$'}Number$.m4s" startNumber="0" """ +
            """timescale="1" $attributes """ + (timeline?.let { "><SegmentTimeline>$it</SegmentTimeline></SegmentTemplate>" } ?: """duration="4"/>""")

    private fun mpd(
        template: String,
        service: String = "",
        baseUrl: String = "",
        attributes: String = "",
        representations: String = """<Representation id="v" bandwidth="1000"/>""",
        periodBase: String = "",
    ) = """<MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT500S" timeShiftBufferDepth="PT20S" $attributes>""" +
        "$service$baseUrl<Period id=\"p\" start=\"PT0S\">$periodBase" +
        """<AdaptationSet id="1" mimeType="video/mp4">$template$representations</AdaptationSet></Period></MPD>"""

    private fun representation(text: String) = DashManifestParser.parse(text, base).periods.single().adaptationSets.single().representations.single()

    private class Answers(val asked: MutableList<Pair<String, Long>> = mutableListOf())

    private fun TestScope.reader(text: String, startSeconds: Double, answers: Answers = Answers(), streams: Boolean = true, refuse: Int = 0): DashHlsMediaIo {
        val manifest = DashManifestParser.parse(text, base)
        var refusals = refuse
        fun now() = (startSeconds * 1_000_000).toLong() + currentTime * 1_000
        return DashHlsMediaIo(
            DashHls.presentation(manifest.periods.first(), live = true), manifest, base, DashUrlPolicy.Default,
            { url -> answers.asked += "whole ${url.substringAfterLast('/')}" to now(); BytesIo(ByteArray(0)) },
            { manifest }, ::now,
            openArriving = if (!streams) null else { url ->
                answers.asked += "arriving ${url.substringAfterLast('/')}" to now()
                if (refusals-- > 0) throw IllegalStateException("404")
                BytesIo(ByteArray(0))
            },
        )
    }

    private suspend fun DashHlsMediaIo.playlist(): String = assertNotNull(openRelated("https://${DashHls.HOST}/0-0.m3u8")).text()

    private suspend fun MediaIo.readAll(): ByteArray {
        var out = ByteArray(0)
        val buffer = ByteArray(4096)
        while (true) {
            val count = read(buffer, 0, buffer.size)
            if (count < 0) break
            out += buffer.copyOf(count)
        }
        return out
    }

    /** Bytes in memory, as a segment reader serves them. */
    private suspend fun MediaIo.text(): String = readAll().decodeToString()

    private fun numbers(playlist: String) =
        playlist.lines().filter { it.endsWith(".m4s") }.map { it.substringAfterLast('-').removeSuffix(".m4s").toInt() }

    private fun start(playlist: String): Double? =
        playlist.lines().firstOrNull { it.startsWith("#EXT-X-START:") }?.substringAfter("OFFSET=")?.toDouble()

    @Test
    fun theThreeStatementsAreRead() {
        val text = mpd(template(whileWritten), target)
        assertEquals(3_000_000L, DashManifestParser.parse(text, base).latencyTargetMicros)
        assertEquals(3_500_000L, representation(text).availableEarlyMicros)
        assertTrue(representation(text).arrivesWhileWritten)
        val plain = mpd(template(""))
        assertNull(DashManifestParser.parse(plain, base).latencyTargetMicros)
        assertEquals(0L, representation(plain).availableEarlyMicros)
        assertFalse(representation(plain).arrivesWhileWritten)
    }

    /** #1582. */
    @Test
    fun theRangeAndTheSpeedsAreRead() = runTest {
        fun limits(description: String) = DashManifestParser.parse(mpd(template(whileWritten), description), base).run { latencyTargetMicros to latencyLimits }
        fun service(inside: String) = "<ServiceDescription>$inside</ServiceDescription>"
        val whole = service("""<Latency target="3000" min="2000" max="6000"/><PlaybackRate min="0.96" max="1.04"/>""")
        val wanted = LiveLimits(2.seconds, 6.seconds, 0.96, 1.04)
        assertEquals(3_000_000L to wanted, limits(whole))
        assertEquals(4_000_000L to LiveLimits(2.seconds, 6.seconds), limits(service("""<Latency min="2000" max="6000"/>""")))
        assertEquals(3_000_000L to LiveLimits(maxSpeed = 1.2), limits(service("""<Latency target="3000" min="4000" max="2000"/><PlaybackRate max="1.2" min="x"/>""")))
        assertEquals(3_000_000L to null, limits(service("""<Latency target="3000"/>""")))
        // One for another player comes first, one for everybody after it, and the one for low latency last.
        val other = service("""<Scope schemeIdUri="urn:example:tv"/><Latency target="9000"/>""")
        val low = service("""<Scope schemeIdUri="urn:dvb:dash:lowlatency:scope:2019"/><Latency target="2500"/>""")
        assertEquals(3_000_000L to wanted, limits(other + whole))
        assertEquals(2_500_000L to null, limits(other + whole + low))
        assertEquals(null to null, limits(other))
        val said = assertNotNull(StandInLatency.of(reader(mpd(template(whileWritten), whole), 100.6).playlist()))
        assertEquals(wanted, said.limits)
    }

    @Test
    fun eachLevelOfBaseUrlAddsItsOffset() {
        val text = mpd(
            template("""availabilityTimeOffset="1""""),
            baseUrl = """<BaseURL availabilityTimeOffset="1.5" availabilityTimeComplete="false">a/</BaseURL>""",
            periodBase = """<BaseURL availabilityTimeOffset="0.5">b/</BaseURL>""",
        )
        assertEquals(3_000_000L, representation(text).availableEarlyMicros)
        assertTrue(representation(text).arrivesWhileWritten)
    }

    @Test
    fun aNearerTemplateReplacesTheOffsetAndAnInfiniteOneIsKept() {
        val own = """<Representation id="v" bandwidth="1000"><SegmentTemplate availabilityTimeOffset="INF"/></Representation>"""
        assertEquals(DashManifestParser.WHOLE_AHEAD_MICROS, representation(mpd(template(whileWritten), representations = own)).availableEarlyMicros)
        for (bad in listOf("-2", "soon", "NaN")) {
            assertEquals(0L, representation(mpd(template("""availabilityTimeOffset="$bad""""))).availableEarlyMicros, bad)
        }
    }

    @Test
    fun aCopyKeepsWhatTheManifestSaid() {
        val manifest = DashManifestParser.parse(mpd(template(whileWritten), target), base)
        assertEquals(3_000_000L, manifest.copy(baseUrl = "x").latencyTargetMicros)
        val copy = manifest.periods.single().adaptationSets.single().representations.single().copy(bandwidth = 5)
        assertEquals(3_500_000L, copy.availableEarlyMicros)
        assertTrue(copy.arrivesWhileWritten)
    }

    /** At 100.6 s segment 25, from 100 s to 104 s, can be asked for since 100.5 s, and 26 is listed to be waited for. */
    @Test
    fun aSegmentIsListedAsEarlyAsTheManifestSays() = runTest {
        val playlist = reader(mpd(template(whileWritten), target), 100.6).playlist()
        assertEquals(26, numbers(playlist).last())
        // The list ends 7.4 s past the clock, so three seconds behind the clock is 10.4 s from its end.
        assertEquals(-10.4, assertNotNull(start(playlist)), 0.001)
        val latency = assertNotNull(StandInLatency.of(playlist))
        assertEquals(3_000_000L, latency.holdMicros)
        assertEquals(7_400_000L, latency.aheadMicros)
        assertTrue(latency.arriving)
    }

    @Test
    fun aSegmentIsNotOfferedBeforeItsOffset() = runTest {
        // 100.4 s: segment 25 opens at 100.5 s, so it is the one to wait for, and 26 is not listed.
        assertEquals(25, numbers(reader(mpd(template(whileWritten), target), 100.4).playlist()).last())
    }

    @Test
    fun aRepeatingTimelineIsListedAsTheDurationIs() = runTest {
        val timeline = """<S t="0" d="4" r="-1"/>"""
        assertEquals(26, numbers(reader(mpd(template(whileWritten, timeline), target), 100.6).playlist()).last())
        assertEquals(25, numbers(reader(mpd(template(whileWritten, timeline), target), 100.4).playlist()).last())
    }

    /** A timeline that names each segment says nothing of the next one, so two segments stay in hand (#1298). */
    @Test
    fun aTimelineThatNamesEachSegmentKeepsTwoOfThemInHand() = runTest {
        val playlist = reader(mpd(template(whileWritten, """<S t="80" d="4" r="5"/>"""), target), 100.6).playlist()
        assertEquals(5, numbers(playlist).last())
        assertEquals(8_000_000L, assertNotNull(StandInLatency.of(playlist)).holdMicros)
        // Segment five ends at 104 s, 3.4 s past the clock.
        assertEquals(-11.4, assertNotNull(start(playlist)), 0.001)
    }

    @Test
    fun aSegmentListedAheadIsAskedForAtItsTime() = runTest {
        val answers = Answers()
        val io = reader(mpd(template(whileWritten), target), 100.6, answers)
        io.playlist()
        assertNotNull(io.openRelated("https://example.test/live/v-26.m4s"))
        val (address, at) = answers.asked.single()
        assertEquals("arriving v-26.m4s", address)
        assertTrue(at in 104_500_000L..104_620_000L, "asked at $at")
    }

    @Test
    fun anInfiniteOffsetStillWaitsForTheSegmentToBegin() = runTest {
        val answers = Answers()
        val io = reader(mpd(template("""availabilityTimeOffset="INF" availabilityTimeComplete="false""""), target), 100.6, answers)
        assertEquals(26, numbers(io.playlist()).last())
        assertNotNull(io.openRelated("https://example.test/live/v-26.m4s"))
        assertTrue(answers.asked.single().second in 104_000_000L..104_120_000L, "asked at ${answers.asked}")
    }

    /** A complete segment opens as any other does, so its bytes measure the network. */
    @Test
    fun aCompleteSegmentIsReadAsAnyOther() = runTest {
        val answers = Answers()
        val io = reader(mpd(template(whileWritten), target), 100.6, answers)
        io.playlist()
        assertNotNull(io.openRelated("https://example.test/live/v-24.m4s"))
        assertNotNull(io.openRelated("https://example.test/live/v-25.m4s"))
        assertEquals(listOf("whole v-24.m4s", "arriving v-25.m4s"), answers.asked.map { it.first })
        assertEquals(0L, currentTime)
    }

    @Test
    fun aServerWhoseClockIsBehindIsAskedAgain() = runTest {
        val answers = Answers()
        val io = reader(mpd(template(whileWritten), target), 100.6, answers, refuse = 2)
        io.playlist()
        assertNotNull(io.openRelated("https://example.test/live/v-25.m4s"))
        assertEquals(3, answers.asked.size)
        val gone = reader(mpd(template(whileWritten), target), 100.6, refuse = 100)
        gone.playlist()
        assertFailsWith<IllegalStateException> { gone.openRelated("https://example.test/live/v-25.m4s") }
    }

    /** A synchronous request gives nothing before the response is whole, so such a segment waits for its end. */
    @Test
    fun aTransportThatReadsWholeResponsesWaitsForTheEnd() = runTest {
        val playlist = reader(mpd(template(whileWritten), target), 100.6, streams = false).playlist()
        assertEquals(24, numbers(playlist).last())
        val latency = assertNotNull(StandInLatency.of(playlist))
        assertFalse(latency.arriving)
        assertEquals(8_000_000L, latency.holdMicros)
        // The list ends 0.6 s before the clock, and eight seconds behind the clock is 7.4 s from its end.
        assertEquals(-7.4, assertNotNull(start(playlist)), 0.001)
    }

    @Test
    fun aWholeSegmentThatIsReadyEarlyIsListedOnEveryTransport() = runTest {
        val whole = mpd(template("""availabilityTimeOffset="3.5""""))
        for (streams in listOf(true, false)) {
            val answers = Answers()
            val io = reader(whole, 100.6, answers, streams)
            val playlist = io.playlist()
            assertEquals(25, numbers(playlist).last())
            assertNull(start(playlist))
            assertNull(assertNotNull(StandInLatency.of(playlist)).holdMicros)
            assertNotNull(io.openRelated("https://example.test/live/v-25.m4s"))
            assertEquals("whole v-25.m4s", answers.asked.single().first)
        }
        // However early, nothing that has not begun is listed.
        assertEquals(25, numbers(reader(mpd(template("""availabilityTimeOffset="INF"""")), 100.6).playlist()).last())
    }

    @Test
    fun aManifestWithNoneOfTheThreePlaysAsBefore() = runTest {
        val plain = reader(mpd(template("")), 100.6).playlist()
        assertEquals(24, numbers(plain).last())
        assertNull(start(plain))
        assertNull(StandInLatency.of(plain))
        val suggested = reader(mpd(template(""), attributes = """suggestedPresentationDelay="PT12S""""), 100.6).playlist()
        assertEquals(-12.0, assertNotNull(start(suggested)), 0.001)
        assertNull(StandInLatency.of(suggested))
    }

    /** Periods joined onto one timeline are read whole before they are served, so theirs are listed at their end. */
    @Test
    fun joinedPeriodsListAWrittenSegmentAtItsEnd() = runTest {
        val set = """<AdaptationSet id="1" mimeType="video/mp4">${template(whileWritten)}<Representation id="v" bandwidth="1000"/></AdaptationSet>"""
        val text = """<MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT500S" timeShiftBufferDepth="PT20S">""" +
            """$target<Period id="a" start="PT0S">$set</Period><Period id="b" start="PT92S">$set</Period></MPD>"""
        val playlist = reader(text, 100.6).playlist()
        val listed = playlist.lines().filter { it.startsWith("https://") && !it.endsWith("init") }
        assertTrue(listed.last().endsWith("/1"), playlist)
        assertEquals(8_000_000L, assertNotNull(StandInLatency.of(playlist)).holdMicros)
    }
}
