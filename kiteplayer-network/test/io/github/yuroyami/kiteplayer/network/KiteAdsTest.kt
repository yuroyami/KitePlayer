package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.InterstitialEnd
import io.github.yuroyami.kiteplayer.InterstitialPlayback
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlayerEvent
import io.github.yuroyami.kiteplayer.PlayerSnapshot
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The answers of ad servers become breaks, and what plays of them is told to the servers (#1593). */
class KiteAdsTest {

    /** Ad servers by their address. [told] holds each call, with the start of the address left out. */
    private class Servers : AdServer {
        val answers = HashMap<String, String>()
        val silent = HashSet<String>()
        val asked = ArrayList<String>()
        val told = ArrayList<String>()

        override suspend fun read(uri: String, headers: Map<String, String>): String {
            asked += uri
            if (uri in silent) throw AdServerSilent("nothing came")
            return answers[uri] ?: throw IllegalStateException("404")
        }

        override suspend fun report(call: AdCall) {
            told += call.uri.removePrefix("https://t.test/")
        }

        fun take(): List<String> = told.toList().also { told.clear() }
    }

    private val servers = Servers()
    private fun options(at: Duration = Duration.ZERO, filmLength: Duration? = null, maxWrappers: Int = 5) =
        AdOptions(at = at, filmLength = filmLength, maxWrappers = maxWrappers, reporter = servers)

    private suspend fun read(xml: String, options: AdOptions = options()) = AdReader(options, servers).read(xml, "https://ads.test/tag/")
    private suspend fun load(uri: String, options: AdOptions = options()) = AdReader(options, servers).load(uri)

    private fun vast(vararg ads: String, version: String = "4.2") = "<?xml version=\"1.0\"?><VAST version=\"$version\">${ads.joinToString("")}</VAST>"
    private fun file(name: String, height: Int = 720, bitrate: Int = 2_000, type: String = "video/mp4", more: String = "") =
        "<MediaFile type=\"$type\" height=\"$height\" width=\"1280\" bitrate=\"$bitrate\" delivery=\"progressive\" $more><![CDATA[ https://m.test/$name ]]></MediaFile>"

    private fun inLine(
        id: String, files: String = file("$id.mp4"), sequence: Int? = null, skip: String? = null, duration: String = "00:00:10", tracking: String = "",
    ) = """
        <Ad id="$id" ${sequence?.let { "sequence=\"$it\"" }.orEmpty()}><InLine><AdSystem>test</AdSystem><AdTitle>Ad $id</AdTitle>
        <Error>https://t.test/$id/error/[ERRORCODE]</Error><Impression><![CDATA[https://t.test/$id/impression]]></Impression><Creatives><Creative>
        <Linear ${skip?.let { "skipoffset=\"$it\"" }.orEmpty()}><Duration>$duration</Duration><TrackingEvents>
        ${listOf("start", "firstQuartile", "midpoint", "thirdQuartile", "complete", "skip", "pause", "resume", "mute", "unmute").joinToString("") { "<Tracking event=\"$it\">https://t.test/$id/$it</Tracking>" }}
        $tracking</TrackingEvents><MediaFiles>$files</MediaFiles>
        <VideoClicks><ClickThrough>https://shop.test/$id</ClickThrough><ClickTracking>https://t.test/$id/click</ClickTracking></VideoClicks>
        </Linear></Creative></Creatives></InLine></Ad>
    """

    private fun wrapper(uri: String, name: String, more: String = "", sequence: Int? = null) = """
        <Ad id="$name" ${sequence?.let { "sequence=\"$it\"" }.orEmpty()}><Wrapper $more><VASTAdTagURI><![CDATA[$uri]]></VASTAdTagURI>
        <Error>https://t.test/$name/error/[ERRORCODE]</Error><Impression>https://t.test/$name/impression</Impression><Creatives><Creative><Linear>
        <TrackingEvents><Tracking event="start">https://t.test/$name/start</Tracking><Tracking event="progress" offset="50%">https://t.test/$name/half</Tracking></TrackingEvents>
        <VideoClicks><ClickTracking>https://t.test/$name/click</ClickTracking></VideoClicks></Linear></Creative></Creatives></Wrapper></Ad>
    """

    private fun AdSchedule.ids() = breaks.map { each -> each.ads.map { it.id } }
    private fun AdSchedule.uris() = breaks.flatMap { it.ads }.map { it.media.uri.removePrefix("https://m.test/") }

    @Test
    fun anAdGivesItsFileItsSkipTimeAndItsLink() = runTest {
        val ads = read(vast(inLine("a", skip = "00:00:05"), inLine("spare")), options(at = 20.minutes))
        val only = ads.breaks.single()
        val ad = only.ads.single()
        assertEquals(listOf<String?>("a", "Ad a", "test", "https://shop.test/a"), listOf(ad.id, ad.title, ad.system, ad.link))
        assertEquals(10.seconds, ad.duration)
        assertEquals(5.seconds, ad.skipAfter)
        assertEquals(20.minutes, only.interstitial.at)
        assertEquals(listOf(MediaItem("https://m.test/a.mp4")), only.interstitial.assets.map { it.copy(id = null) })
        assertEquals(listOf(5.seconds), only.interstitial.assetSkipAfter)
        assertEquals(listOf<String?>("https://shop.test/a"), only.interstitial.links)
        assertTrue(only.interstitial.once)
        assertEquals(ads.interstitials, ads.addTo(MediaItem("film")).interstitials)
        assertEquals(emptyList(), servers.take())
    }

    @Test
    fun theBestFileWithinTheLimitsPlays() = runTest {
        val steps = file("240", 240, 300) + file("2160", 2160, 16_000) + file("1080", 1080, 6_000) + file("720", 720, 2_000)
        suspend fun picked(files: String, options: AdOptions = options()) = read(vast(inLine("a", files)), options).uris().singleOrNull()
        assertEquals("1080", picked(steps))
        assertEquals("2160", picked(steps, options().copy(maxVideoHeight = null)))
        assertEquals("720", picked(steps, options().copy(maxBitrate = 3_000_000)))
        assertEquals("240", picked(steps, options().copy(maxBitrate = 1_000)), "with no file within the limits the smallest one plays")
        assertEquals("live.m3u8", picked(steps + file("live.m3u8", type = "application/x-mpegURL")))
        assertEquals("720", picked(file("unit.js", 1080, type = "application/javascript", more = "apiFramework=\"VPAID\"") + file("720")))
        assertEquals("720", picked(file("720", more = "apiFramework=\"VAST\"")))
        assertNull(picked(file("unit.js", type = "application/javascript", more = "apiFramework=\"VPAID\"")))
        assertEquals(listOf("a/error/403"), servers.take())
    }

    /** Each server on the way wants the calls of the ad too. */
    @Test
    fun wrappersAddTheirCallsToTheAdBehindThem() = runTest {
        servers.answers["https://ads.test/one"] = vast(wrapper("two?x=1", "w1"))
        servers.answers["https://ads.test/two?x=1"] = vast(wrapper("https://other.test/three", "w2"))
        servers.answers["https://other.test/three"] = vast(inLine("a"))
        val ad = load("https://ads.test/one").breaks.single().ads.single()
        fun uris(event: AdEvent) = ad.tracking.filter { it.event == event }.map { it.uri.removePrefix("https://t.test/") }
        assertEquals(listOf("a/impression", "w2/impression", "w1/impression"), uris(AdEvent.Impression))
        assertEquals(listOf("a/start", "w2/start", "w1/start"), uris(AdEvent.Start))
        assertEquals(listOf("a/click", "w2/click", "w1/click"), uris(AdEvent.Click))
        assertEquals(listOf<Duration?>(5.seconds, 5.seconds), ad.tracking.filter { it.event == AdEvent.Progress }.map { it.offset })
    }

    @Test
    fun wrappersThatGoOnForEverEnd() = runTest {
        servers.answers["https://ads.test/loop"] = vast(wrapper("https://ads.test/loop", "w"))
        val ads = load("https://ads.test/loop", options(maxWrappers = 2))
        assertEquals(emptyList(), ads.breaks)
        assertEquals(listOf(302), ads.failures.map { it.code })
        assertEquals(3, servers.asked.size)
        assertEquals(List(3) { "w/error/302" }, servers.take())
        servers.answers["https://ads.test/one"] = vast(wrapper("https://ads.test/two", "w", "followAdditionalWrappers=\"false\""))
        servers.answers["https://ads.test/two"] = vast(wrapper("https://ads.test/three", "x"))
        assertEquals(listOf(302), load("https://ads.test/one").failures.map { it.code })
    }

    @Test
    fun aPodPlaysInOrderAndASpareAdStandsInForAFailedOne() = runTest {
        servers.answers["https://ads.test/empty"] = "<VAST version=\"3.0\"><Error>https://t.test/empty/[ERRORCODE]</Error></VAST>"
        val none = file("x.js", type = "application/javascript")
        val ads = read(vast(inLine("three", sequence = 3), inLine("spare"), wrapper("https://ads.test/empty", "w", sequence = 2), inLine("one", sequence = 1, skip = "50%"), inLine("four", none, sequence = 4)))
        assertEquals(listOf(listOf<String?>("one", "spare", "three")), ads.ids())
        assertEquals(listOf(5.seconds, Duration.INFINITE, Duration.INFINITE), ads.interstitials.single().assetSkipAfter)
        assertEquals(listOf(303, 403), ads.failures.map { it.code })
        assertEquals(listOf("empty/303", "w/error/303", "four/error/403"), servers.take())
        val refused = read(vast(wrapper("https://ads.test/empty", "w", "fallbackOnNoAd=\"false\""), inLine("spare")))
        assertEquals(emptyList(), refused.breaks, "the wrapper wants no other ad in its place")
    }

    /** A wrapper that allows one ad takes the first without a place in a pod. */
    @Test
    fun aWrapperTakesAPodOnlyWhenItAllowsOne() = runTest {
        servers.answers["https://ads.test/pod"] = vast(inLine("one", sequence = 1), inLine("two", sequence = 2), inLine("single"))
        assertEquals(listOf(listOf<String?>("single")), read(vast(wrapper("https://ads.test/pod", "w"))).ids())
        assertEquals(listOf(listOf<String?>("one", "two")), read(vast(wrapper("https://ads.test/pod", "w", "allowMultipleAds=\"true\""))).ids())
    }

    @Test
    fun aBrokenAnswerSaysWhyAndGivesNoAd() = runTest {
        servers.silent += "https://ads.test/silent"
        suspend fun codeOf(xml: String) = read(xml).also { assertEquals(emptyList(), it.breaks) }.failures.single().code
        assertEquals(100, codeOf("<VAST version=\"3.0\"><Ad>"))
        assertEquals(100, codeOf(""))
        assertEquals(101, codeOf("<html><body>Sign in</body></html>"))
        assertEquals(102, codeOf("<VideoAdServingTemplate/>"))
        assertEquals(102, codeOf("<VAST version=\"9.0\"/>"))
        assertEquals(303, codeOf("<VAST version=\"3.0\"/>"))
        assertEquals(101, codeOf(vast("<Ad id=\"x\"/>")))
        assertEquals(201, codeOf(vast("<Ad><InLine><Creatives><Creative><NonLinearAds/></Creative></Creatives></InLine></Ad>")))
        assertEquals(300, codeOf(vast("<Ad><Wrapper><VASTAdTagURI>file:///etc/passwd</VASTAdTagURI></Wrapper></Ad>")))
        assertEquals(301, codeOf(vast(wrapper("https://ads.test/silent", "w"))))
        assertEquals(301, codeOf(vast(wrapper("https://ads.test/gone", "w"))))
        assertEquals(301, load("https://ads.test/silent").failures.single().code)
        assertFalse(servers.asked.any { it.startsWith("file") })
    }

    @Test
    fun aVmapAnswerGivesTheBreaksOfTheFilm() = runTest {
        servers.answers["https://ads.test/mid"] = vast(inLine("mid1", sequence = 1), inLine("mid2", sequence = 2))
        fun place(offset: String, source: String, more: String = "") =
            "<vmap:AdBreak timeOffset=\"$offset\" breakId=\"$offset\" $more><vmap:AdSource allowMultipleAds=\"true\">$source</vmap:AdSource>" +
                "<vmap:TrackingEvents><vmap:Tracking event=\"breakStart\">https://t.test/start/$offset</vmap:Tracking><vmap:Tracking event=\"error\">https://t.test/broken/[ERRORCODE]</vmap:Tracking></vmap:TrackingEvents></vmap:AdBreak>"
        fun data(ad: String) = "<vmap:VASTAdData>${vast(inLine(ad))}</vmap:VASTAdData>"
        val vmap = "<vmap:VMAP xmlns:vmap=\"http://www.iab.net/videosuite/vmap\" version=\"1.0\">" +
            place("end", data("post")) + place("start", data("pre"), "breakType=\"linear\"") +
            place("00:10:00.500", "<vmap:AdTagURI templateType=\"vast3\"><![CDATA[https://ads.test/mid]]></vmap:AdTagURI>", "breakType=\"linear,nonlinear\"") +
            place("50%", data("half")) + place("00:05:00", data("overlay"), "breakType=\"nonlinear\"") + place("#2", data("second")) +
            place("00:15:00", "<vmap:AdTagURI>https://ads.test/gone</vmap:AdTagURI>") + "</vmap:VMAP>"
        val ads = read(vmap, options(filmLength = 60.minutes))
        assertEquals(listOf(Duration.ZERO, 10.minutes + 500.milliseconds, 30.minutes, Duration.INFINITE), ads.interstitials.map { it.at })
        assertEquals(listOf(listOf<String?>("pre"), listOf("mid1", "mid2"), listOf("half"), listOf("post")), ads.ids())
        assertEquals(listOf<Pair<Int, String?>>(101 to "#2", 301 to "00:15:00"), ads.failures.map { it.code to it.breakId })
        assertEquals(setOf("broken/101", "broken/301"), servers.take().toSet())
        assertEquals(3, read(vmap).breaks.size, "half of a film of an unknown length is no place")
    }

    @Test
    fun aBreakThatRepeatsComesBackUntilTheEndOfTheFilm() = runTest {
        val vmap = "<VMAP><AdBreak timeOffset=\"00:10:00\" repeatAfter=\"00:20:00\"><AdSource><VASTAdData>${vast(inLine("a"))}</VASTAdData></AdSource></AdBreak></VMAP>"
        assertEquals(listOf(10.minutes, 30.minutes, 50.minutes), read(vmap, options(filmLength = 60.minutes)).interstitials.map { it.at })
        assertEquals(listOf(10.minutes), read(vmap).interstitials.map { it.at })
    }

    // What plays, told to the servers.

    /** The player, as far as the ads see it. */
    private inner class Player(val scope: TestScope, val ads: AdSchedule) {
        val events = Channel<PlayerEvent>(Channel.UNLIMITED)
        val playing = MutableStateFlow<InterstitialPlayback?>(null)
        val state = MutableStateFlow(PlayerSnapshot(status = PlaybackStatus.Playing))
        val job = scope.launch { ads.track(events.receiveAsFlow(), playing, state) }

        fun playback(place: Int, index: Int, position: Duration = Duration.ZERO): InterstitialPlayback {
            val asked = ads.interstitials[place]
            return InterstitialPlayback(null, asked.assets[index].uri, index, asked.assets.size, 10.seconds, position, true, asked)
        }

        fun event(event: PlayerEvent) {
            val _ = events.trySend(event)
            scope.runCurrent()
        }

        fun start(place: Int, index: Int) = event(PlayerEvent.InterstitialStarted(playback(place, index)))
        fun end(place: Int, index: Int, at: Duration, reason: InterstitialEnd) = event(PlayerEvent.InterstitialEnded(playback(place, index, at), reason))
        fun reach(place: Int, index: Int, position: Duration) {
            playing.value = playback(place, index, position)
            scope.runCurrent()
        }

        fun set(status: PlaybackStatus, muted: Boolean = false) {
            state.value = PlayerSnapshot(status = status, muted = muted)
            scope.runCurrent()
        }
    }

    @Test
    fun everyStepOfAnAdIsToldOnce() = runTest {
        val progress = "<Tracking event=\"progress\" offset=\"00:00:03\">https://t.test/a/three</Tracking>"
        val player = Player(this, read(vast(inLine("a", tracking = progress))))
        player.start(0, 0)
        assertEquals(emptyList(), servers.take(), "nothing of the ad showed yet")
        player.reach(0, 0, 200.milliseconds)
        player.reach(0, 0, 400.milliseconds)
        assertEquals(listOf("a/impression", "a/start"), servers.take())
        player.set(PlaybackStatus.Paused)
        player.set(PlaybackStatus.Playing, muted = true)
        player.set(PlaybackStatus.Playing)
        assertEquals(listOf("a/pause", "a/resume", "a/mute", "a/unmute"), servers.take())
        for (percent in listOf(25, 50, 75, 100)) player.event(PlayerEvent.InterstitialProgressed(player.playback(0, 0, percent.milliseconds * 100), percent))
        player.end(0, 0, 10.seconds, InterstitialEnd.Finished)
        assertEquals(listOf("a/firstQuartile", "a/three", "a/midpoint", "a/thirdQuartile", "a/complete"), servers.take())
        player.set(PlaybackStatus.Paused)
        assertEquals(emptyList(), servers.take(), "the film paused and not the ad")
        player.job.cancel()
    }

    @Test
    fun aSkippedAdAndABrokenOneAreToldAsSuch() = runTest {
        val player = Player(this, read(vast(inLine("a", sequence = 1), inLine("b", sequence = 2))))
        player.start(0, 0)
        player.reach(0, 0, 1.seconds)
        player.end(0, 0, 1.seconds, InterstitialEnd.Skipped)
        assertEquals(listOf("a/impression", "a/start", "a/skip"), servers.take())
        player.start(0, 1)
        player.end(0, 1, Duration.ZERO, InterstitialEnd.Failed)
        assertEquals(listOf("b/error/405"), servers.take())
        player.job.cancel()
    }

    @Test
    fun aBreakIsToldFromItsFirstAdToItsLast() = runTest {
        val tracking = "<TrackingEvents><Tracking event=\"breakStart\">https://t.test/break/start</Tracking><Tracking event=\"breakEnd\">https://t.test/break/end</Tracking></TrackingEvents>"
        val pod = vast(inLine("a", sequence = 1), inLine("b", sequence = 2))
        val player = Player(this, read("<VMAP><AdBreak timeOffset=\"start\"><AdSource><VASTAdData>$pod</VASTAdData></AdSource>$tracking</AdBreak></VMAP>"))
        for (index in 0..1) {
            player.start(0, index)
            player.reach(0, index, 1.seconds)
            player.end(0, index, 1.seconds, InterstitialEnd.Skipped)
        }
        assertEquals(listOf("break/start", "a/impression", "a/start", "a/skip", "b/impression", "b/start", "b/skip", "break/end"), servers.take())
        player.start(0, 0)
        player.end(0, 0, Duration.ZERO, InterstitialEnd.Stopped)
        assertEquals(listOf("break/start", "break/end"), servers.take())
        player.job.cancel()
    }

    @Test
    fun aClickIsToldWhenTheAppSaysSo() = runTest {
        val ads = read(vast(inLine("a")))
        val playback = InterstitialPlayback(null, "x", 0, 1, null, 1.seconds, true, ads.interstitials.single())
        assertEquals("a", assertNotNull(ads.adOf(playback)).id)
        ads.reportClick(playback)
        assertEquals(listOf("a/click"), servers.take())
        ads.reportClick(playback.copy(interstitial = null))
        assertEquals(emptyList(), servers.take())
    }

    @Test
    fun thePlaceholdersOfAnAddressAreFilledIn() {
        assertEquals("https://t.test/?e=405&p=00%3A01%3A05.250&x=[OTHER]", filledIn("https://t.test/?e=[ERRORCODE]&p=[ADPLAYHEAD]&x=[OTHER]", played = 65_250.milliseconds, error = 405))
        assertEquals("https://t.test/?a=https%3A%2F%2Fm.test%2Fa", filledIn("https://t.test/?a=%5BASSETURI%5D", asset = "https://m.test/a"))
        val head = "https://t.test/?m=[MEDIAPLAYHEAD]"
        assertEquals("https://t.test/?m=00%3A20%3A00.000", filledIn(head, played = 5.seconds, place = 20.minutes), "the place in the film and not in the ad")
        assertEquals(head, filledIn(head, played = 5.seconds))
        assertTrue(Regex("https://t\\.test/\\d{8}").matches(filledIn("https://t.test/[CACHEBUSTING]")))
    }

    // Servers that hold the film up.

    @Test
    fun anAnswerThatNamesItselfIsNotAskedForWithoutEnd() = runTest {
        val self = "https://ads.test/self"
        servers.answers[self] = vast(*Array(50) { wrapper(self, "w$it") })
        assertEquals(emptyList(), load(self).breaks)
        assertEquals(100, servers.asked.size)
        assertEquals(200, servers.told.size)
    }

    /** Servers that take [answer] for each answer. */
    private inner class Slow(val answer: Duration) : AdServer {
        override suspend fun read(uri: String, headers: Map<String, String>): String {
            delay(answer)
            return servers.read(uri, headers)
        }

        override suspend fun report(call: AdCall) = servers.report(call)
    }

    @Test
    fun aSlowLoadEndsWithTheAdsThatCame() = runTest {
        val breaks = (0 until 40).joinToString("") {
            "<AdBreak timeOffset=\"00:${it.toString().padStart(2, '0')}:30\"><AdSource><AdTagURI>https://ads.test/$it</AdTagURI></AdSource></AdBreak>"
        }
        servers.answers["https://ads.test/film"] = "<VMAP>$breaks</VMAP>"
        for (each in 0 until 40) servers.answers["https://ads.test/$each"] = vast(inLine("ad$each"))
        val options = options(filmLength = 60.minutes).copy(loadTimeout = 10.seconds)
        val ads = AdReader(options, Slow(4.seconds), testScheduler.timeSource).load("https://ads.test/film")
        assertEquals(10_000L, testScheduler.currentTime)
        assertEquals("ad0", ads.breaks.first().ads.single().id)
        assertTrue(ads.breaks.size in 1..39, "${ads.breaks.size}")
        assertEquals(40, ads.breaks.size + ads.failures.size)
    }

    @Test
    fun aFilmHasALimitOfBreaks() = runTest {
        val vmap = "<VMAP>${"<AdBreak timeOffset=\"start\" repeatAfter=\"00:00:01\"><AdSource><VASTAdData>${vast(inLine("a"))}</VASTAdData></AdSource></AdBreak>".repeat(3)}" +
            "<AdBreak timeOffset=\"00:10:00.500\" repeatAfter=\"00:00:01\"><AdSource><VASTAdData>${vast(inLine("b"))}</VASTAdData></AdSource></AdBreak></VMAP>"
        assertEquals(200, read(vmap, options(filmLength = 60.minutes)).breaks.size)
    }

    @Test
    fun aReporterIsAskedForOneCallAtATime() = runTest {
        var open = 0
        var most = 0
        val reporter = AdReporter {
            most = maxOf(most, ++open)
            delay(10.milliseconds)
            open--
        }
        val breaks = (0 until 8).joinToString("") { "<AdBreak timeOffset=\"00:0$it:30\"><AdSource><VASTAdData><VAST version=\"4.0\"><Error>https://t.test/$it</Error></VAST></VASTAdData></AdSource></AdBreak>" }
        assertEquals(8, read("<VMAP>$breaks</VMAP>", options().copy(reporter = reporter)).failures.size)
        assertEquals(1, most)
    }

    @Test
    fun theSameFileInTwoSchedulesIsTwoAds() = runTest {
        val first = read(vast(inLine("a")))
        val second = read(vast(inLine("a")))
        val playback = InterstitialPlayback(null, "x", 0, 1, null, 1.seconds, true, first.interstitials.single())
        assertNotNull(first.adOf(playback))
        assertNull(second.adOf(playback))
    }

    @Test
    fun aProgressCallAtTheEndIsMade() = runTest {
        val progress = "<Tracking event=\"progress\" offset=\"100%\">https://t.test/a/all</Tracking><Tracking event=\"progress\" offset=\"00:00:11\">https://t.test/a/never</Tracking>"
        val player = Player(this, read(vast(inLine("a", tracking = progress))))
        player.start(0, 0)
        player.event(PlayerEvent.InterstitialProgressed(player.playback(0, 0, 9_984.milliseconds), 100))
        assertEquals(listOf("a/impression", "a/start", "a/all", "a/complete"), servers.take())
        player.job.cancel()
    }

    @Test
    fun aPlayerThatClosesOrStartsMutedTellsNothingFalse() = runTest {
        val player = Player(this, read(vast(inLine("a"))))
        player.set(PlaybackStatus.Playing, muted = true)
        player.start(0, 0)
        player.reach(0, 0, 1.seconds)
        assertEquals(listOf("a/impression", "a/start"), servers.take())
        player.set(PlaybackStatus.Paused, muted = true)
        player.set(PlaybackStatus.Buffering, muted = true)
        assertEquals(listOf("a/pause"), servers.take())
        player.set(PlaybackStatus.Idle, muted = true)
        assertEquals(emptyList(), servers.take())
        player.job.cancel()
    }
}
