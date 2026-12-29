package io.github.yuroyami.kiteplayer.network.dash

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Periods whose content a manifest names by address (#1584). */
class DashRemotePeriodsTest {
    private val url = "https://cdn.test/vod/movie.mpd"
    private val asked = mutableListOf<String>()

    private fun set(name: String) =
        """<AdaptationSet contentType="video" mimeType="video/mp4"><Representation id="$name" bandwidth="1" codecs="avc1.42c01e">
        <SegmentTemplate timescale="1" duration="2" startNumber="1" initialization="$name-i.mp4" media="$name-${'$'}Number${'$'}.m4s"/></Representation></AdaptationSet>"""

    private fun slot(actuate: String?, attributes: String = """start="PT10S" duration="PT5S"""", href: String = "https://ads.test/slot.xml", inside: String = "") =
        """<Period $attributes xlink:href="$href"${actuate?.let { " xlink:actuate=\"$it\"" } ?: ""}>$inside</Period>"""

    private fun film(slot: String, type: String = """type="static" mediaPresentationDuration="PT35S"""") = DashManifestParser.parse(
        """<MPD $type xmlns:xlink="http://www.w3.org/1999/xlink"><Period id="one" start="PT0S">${set("film")}</Period>$slot<Period id="two" start="PT15S">${set("film")}</Period></MPD>""",
        url,
    )

    private val twoAds = """<?xml version="1.0"?>
        <Period duration="PT3S">${set("a")}</Period>
        <Period duration="PT4S"><BaseURL>https://media.ads.test/b/</BaseURL>${set("b")}</Period>"""

    private fun loader(name: String, answer: suspend () -> String) = DashRemotePeriods(
        DashUrlPolicy.Default, RemoteAnswers.of("$url?$name"), { address, _, _ -> asked += address; answer().encodeToByteArray() },
    )

    private fun DashManifest.places() = withoutEmptyPeriods().periodTimings().map { it.startMicros / 1_000_000 to it.durationMicros?.div(1_000_000) }

    @Test
    fun aSlotOfTheManifestTakesEveryPeriodOfTheAnswerAndTheRestMoves() = runTest {
        val loaded = loader("onLoad") { twoAds }.load(film(slot("onLoad")))
        assertEquals(listOf(0L to 10L, 10L to 3L, 13L to 4L, 17L to 20L), loaded.places())
        assertEquals(37_000_000L, loaded.durationMicros)
        assertEquals("https://media.ads.test/b/", loaded.periods[2].adaptationSets.single().representations.single().baseUrl)
        assertEquals("https://cdn.test/vod/movie.mpd", loaded.periods[1].baseUrl, "a relative address belongs to the manifest")
    }

    @Test
    fun aSlotThatGivesNothingLeavesNoGap() = runTest {
        val answers = mapOf<String, suspend () -> String>(
            "empty" to { "" },
            "error" to { error("404") },
            "broken" to { "<Period" },
            "late" to { awaitCancellation() },
        )
        for ((name, answer) in answers) {
            val loaded = loader(name, answer).load(film(slot("onLoad")))
            assertEquals(listOf(0L to 10L, 10L to 20L), loaded.places(), name)
            assertEquals(30_000_000L, loaded.durationMicros, name)
        }
        asked.clear()
        val zero = film(slot(null, href = "urn:mpeg:dash:resolve-to-zero:2013"))
        assertEquals(listOf(0L to 10L, 10L to 20L), loader("zero") { twoAds }.load(zero).places())
        assertEquals(emptyList(), asked)
    }

    @Test
    fun whatTheManifestHoldsForTheSlotStandsIn() = runTest {
        val loaded = loader("fallback") { "" }.load(film(slot("onLoad", inside = set("own"))))
        assertEquals(listOf("one", null, "two"), loaded.periods.map { it.id })
        assertEquals(listOf(0L to 10L, 10L to 5L, 15L to 20L), loaded.places())
    }

    @Test
    fun aSlotOnRequestWaitsInAPartOfItsOwn() = runTest {
        val loader = loader("onRequest") { twoAds }
        val loaded = loader.load(film(slot(null))).withoutEmptyPeriods()
        assertEquals(emptyList(), asked)
        assertEquals(listOf(0L to 10L, 10L to 5L, 15L to 20L), loaded.places())
        assertTrue(DashHls.carries(loaded))
        val runs = DashRuns.plan(loaded) { _, _, _ -> null }
        assertEquals(listOf("p0", "p10000000", "p15000000"), runs.map { it.key })
        // The slot's own time stands, so the second ad is cut.
        val content = loader.contentOf(loaded, runs[1].timings.single())
        assertEquals(listOf(10_000_000L to 3_000_000L, 13_000_000L to 2_000_000L), content.map { it.startMicros to it.durationMicros })
    }

    @Test
    fun anAnswerIsAskedForOnceByEveryOpenOfTheStream() = runTest {
        repeat(3) { loader("once") { twoAds }.load(film(slot("onLoad"))) }
        repeat(3) { loader("onceBroken") { error("500") }.load(film(slot("onLoad"))) }
        assertEquals(2, asked.size)
    }

    @Test
    fun aFilmThatMayAskNothingLeavesItsSlotsOut() = runTest {
        val offline = DashRemotePeriods(DashUrlPolicy.Default, RemoteAnswers.of("$url?offline"), null)
        for (actuate in listOf("onLoad", null)) assertEquals(listOf(0L to 10L, 10L to 20L), offline.load(film(slot(actuate))).places())
    }

    @Test
    fun aLiveSlotLoadsShortlyBeforeItBeginsAndMovesNothing() = runTest {
        val live = film(slot("onRequest", attributes = """start="PT20S" duration="PT5S"""").replace("PT15S", "PT25S"), """type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" timeShiftBufferDepth="PT30S"""")
        val loader = loader("live") { twoAds }
        for (now in listOf(null, 9_000_000L, 56_000_000L)) assertEquals(2, loader.load(live, now).withoutEmptyPeriods().periods.size, "at $now")
        assertEquals(emptyList(), asked)
        val loaded = loader.load(live, 11_000_000L)
        assertEquals(listOf(0L, 20L, 23L, 15L), loaded.periods.map { it.startMicros!! / 1_000_000 })
        assertEquals(live, loaded.unloaded)
        // Everybody watches the ad after its time of day, and a slot in the past stays with its content too.
        for (now in listOf(26_000_000L, 56_000_000L)) assertEquals(loaded, loader.load(live, now), "at $now")
        assertEquals(1, asked.size)
    }

    @Test
    fun aLiveSlotThatCanStillBeSoughtToLoadsLate() = runTest {
        val live = film(slot("onRequest", attributes = """start="PT20S" duration="PT5S"""").replace("PT15S", "PT25S"), """type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" timeShiftBufferDepth="PT30S"""")
        assertEquals(4, loader("past") { twoAds }.load(live, 40_000_000L).periods.size)
    }

    @Test
    fun aLiveSlotWhoseAddressIsSignedAnewIsLoadedOnce() = runTest {
        val loader = loader("signed") { twoAds }
        fun live(token: Int) = film(slot(null, """id="ad" start="PT10S" duration="PT5S"""", href = "https://ads.test/slot.xml?t=$token"), """type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z"""")
        val first = loader.load(live(1), 0L).periods
        assertEquals(first, loader.load(live(2), 0L).periods)
        assertEquals(1, asked.size)
    }

    @Test
    fun aLiveSlotWithNoStartOfItsOwnMovesNothingAndWaits() = runTest {
        fun live(slot: String) = DashManifestParser.parse(
            """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:xlink="http://www.w3.org/1999/xlink" type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z">
                <Period start="PT0S" duration="PT60S">${set("a")}</Period>$slot<Period duration="PT20S">${set("b")}</Period></MPD>""", url, DashUrlPolicy.Default,
        )
        val manifest = live(slot("onRequest", """duration="PT5S""""))
        val loader = loader("startless") { throw IllegalStateException("no ad") }
        assertEquals(listOf(0L to 60L, 65L to 20L), loader.load(manifest, 0L).places())
        assertEquals(emptyList(), asked)
        assertEquals(listOf(0L to 60L, 65L to 20L), loader.load(manifest, 55_000_000L).places())
    }

    @Test
    fun aManifestCannotAskForThousands() = runTest {
        val slots = (0 until 500).joinToString("") { slot("onLoad", """start="PT${10 + it}S" duration="PT1S"""", href = "https://ads.test/$it.xml") }
        var running = 0
        var most = 0
        val loader = loader("many") {
            most = maxOf(most, ++running)
            kotlinx.coroutines.delay(10)
            running--
            twoAds
        }
        val _ = loader.load(film(slots))
        assertEquals(MAX_REMOTE_PERIODS, asked.size)
        assertTrue(most <= 8, "$most at a time")
    }
}
