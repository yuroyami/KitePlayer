package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.MediaIo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A live manifest's clock and Location, a template's endNumber, and what a track is called (#404). */
class DashLiveAndNamesTest {

    private fun parse(xml: String, policy: DashUrlPolicy = DashUrlPolicy.Default) =
        DashManifestParser.parse(xml, "https://cdn.test/live/movie.mpd", policy)

    @Test
    fun theManifestsLocationAndClocksAreRead() {
        val manifest = parse(
            """<MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z">
                <Location>../moved/movie.mpd</Location>
                <UTCTiming schemeIdUri="urn:mpeg:dash:utc:http-xsdate:2014" value="https://time.test/now"/>
                <UTCTiming schemeIdUri="urn:mpeg:dash:utc:direct:2014" value="2026-10-03T10:00:00Z"/>
                <Period/>
            </MPD>""",
        )
        assertEquals("https://cdn.test/moved/movie.mpd", manifest.location)
        assertEquals(
            listOf(
                DashUtcTiming("urn:mpeg:dash:utc:http-xsdate:2014", "https://time.test/now"),
                DashUtcTiming("urn:mpeg:dash:utc:direct:2014", "2026-10-03T10:00:00Z"),
            ),
            manifest.utcTimings,
        )
        val elsewhere = parse(
            """<MPD type="dynamic"><Location>https://other.test/movie.mpd</Location><Period/></MPD>""",
            DashUrlPolicy.SameOrigin,
        )
        assertNull(elsewhere.location, "a Location the policy refuses is not taken, and the manifest still parses")
    }

    @Test
    fun aSetsLabelRolesProtectionAndChannelsAreRead() {
        val set = parse(
            """<MPD type="static" mediaPresentationDuration="PT4S"><Period>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
                    <Label> Director's commentary </Label>
                    <Role schemeIdUri="urn:mpeg:dash:role:2011" value="commentary"/>
                    <Role schemeIdUri="urn:example:roles" value="ignored"/>
                    <AudioChannelConfiguration schemeIdUri="urn:mpeg:dash:23003:3:audio_channel_configuration:2011" value="2"/>
                    <Representation id="stereo" bandwidth="96000"/>
                    <Representation id="surround" bandwidth="384000">
                        <AudioChannelConfiguration schemeIdUri="urn:mpeg:mpegB:cicp:ChannelConfiguration" value="6"/>
                        <ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"/>
                    </Representation>
                </AdaptationSet>
            </Period></MPD>""",
        ).periods.single().adaptationSets.single()
        assertEquals("Director's commentary", set.label)
        assertEquals(listOf("commentary"), set.roles, "only the DASH role scheme names a role")
        assertEquals(listOf("urn:mpeg:dash:mp4protection:2011"), set.contentProtectionSchemes, "a representation's protection counts for its set")
        assertEquals(listOf(2, 6), set.representations.map { it.audioChannels }, "a representation's own configuration wins over its set's")
    }

    @Test
    fun eachChannelSchemeCountsItsOwnWay() {
        fun count(scheme: String, value: String) = DashManifestParser.channelCount(
            io.github.yuroyami.kiteplayer.network.xml.XmlMini.parse("""<AudioChannelConfiguration schemeIdUri="$scheme" value="$value"/>"""),
        )
        assertEquals(8, count("urn:mpeg:mpegB:cicp:ChannelConfiguration", "7"), "CICP 7 is 7.1")
        assertEquals(6, count("tag:dolby.com,2014:dash:audio_channel_configuration:2011", "F801"), "L C R Ls Rs and LFE")
        assertEquals(2, count("urn:dolby:dash:audio_channel_configuration:2011", "A000"), "L and R")
        assertEquals(8, count("urn:dolby:dash:audio_channel_configuration:2011", "FA01"), "L C R Ls Rs, Lrs and Rrs as one bit, and LFE")
        assertNull(count("urn:example:channels", "2"))
        assertNull(count("urn:mpeg:mpegB:cicp:ChannelConfiguration", "8"), "CICP 8 names no fixed layout")
    }

    private fun template(attributes: String, timeline: String = "") = parse(
        """<MPD type="static" mediaPresentationDuration="PT20S"><Period>
            <AdaptationSet contentType="video" mimeType="video/mp4">
                <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" timescale="1000" startNumber="5" $attributes>$timeline</SegmentTemplate>
                <Representation id="v" bandwidth="1"/>
            </AdaptationSet>
        </Period></MPD>""",
    )

    private fun numbers(manifest: DashManifest): List<Long> {
        val period = manifest.periods.single()
        val rep = period.adaptationSets.single().representations.single()
        val timed = assertNotNull(DashManifestParser.timedPlan(manifest, period, rep, DashUrlPolicy.Default, null)).segments.map { it.number }
        val streamed = DashManifestParser.segmentPlan(manifest, period, rep).mediaUrls.map { it.substringAfterLast("v-").substringBefore('.').toLong() }
        assertEquals(timed, streamed, "both plans stop at the same segment")
        return timed
    }

    @Test
    fun aTemplateStopsAtItsEndNumber() {
        assertEquals((5L..9L).toList(), numbers(template("""duration="2000"""")).take(5), "without it the duration counts ten")
        assertEquals((5L..8L).toList(), numbers(template("""duration="2000" endNumber="8"""")))
        assertEquals((5L..14L).toList(), numbers(template("""duration="2000" endNumber="30"""")), "the duration still ends it first")
        assertEquals((5L..6L).toList(), numbers(template("endNumber=\"6\"", """<SegmentTimeline><S t="0" d="2000" r="9"/></SegmentTimeline>""")))
    }

    @Test
    fun anEndNumberCountsTheSegmentsWhenNothingElseDoes() {
        val manifest = parse(
            """<MPD type="static"><Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                    <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" timescale="1000" duration="2000" endNumber="3"/>
                    <Representation id="v" bandwidth="1"/>
                </AdaptationSet>
            </Period></MPD>""",
        )
        assertEquals(listOf(1L, 2L, 3L), numbers(manifest))
    }

    @Test
    fun theClockFollowsTheFirstTimingThatAnswers() = runTest {
        val device = 1_000_000_000_000L
        val asked = mutableListOf<String>()
        val clock = DashLiveClock(
            listOf(
                DashUtcTiming("urn:mpeg:dash:utc:ntp:2014", "time.test"),
                DashUtcTiming("urn:mpeg:dash:utc:http-xsdate:2014", "https://down.test/now https://time.test/now"),
                DashUtcTiming("urn:mpeg:dash:utc:direct:2014", "1970-01-01T00:00:00Z"),
            ),
            deviceMicros = { device },
            fetchText = { url ->
                asked += url
                if ("down" in url) error("no answer")
                // A minute ahead of the device.
                "1970-01-12T13:47:40Z"
            },
            fetchDate = { error("not asked") },
        )
        assertEquals(device + 60_000_000L, clock.nowMicros())
        assertEquals(listOf("https://down.test/now", "https://time.test/now"), asked, "an address that does not answer gives way to the next")
        clock.nowMicros()
        assertEquals(2, asked.size, "the difference is read once")
    }

    @Test
    fun theHeadSchemeReadsTheDateHeaderAndNothingFallsBackToTheDevice() = runTest {
        val head = DashLiveClock(
            listOf(DashUtcTiming("urn:mpeg:dash:utc:http-head:2014", "https://time.test/")),
            deviceMicros = { 0L },
            fetchText = { error("not asked") },
            fetchDate = { "Thu, 01 Jan 1970 00:01:00 GMT" },
        )
        assertEquals(60_000_000L, head.nowMicros())
        val none = DashLiveClock(emptyList(), { 42L }, { error("not asked") }, { error("not asked") })
        assertEquals(42L, none.nowMicros())
        assertEquals(784_111_777_000_000L, DashLiveClock.parseHttpDateMicros("Sun, 06 Nov 1994 08:49:37 GMT"))
    }

    /** A clock that nothing answered asks again later rather than keeping the device's time (#749). */
    @Test
    fun aClockThatNothingAnsweredAsksAgainLater() = runTest {
        var device = 0L
        var asks = 0
        var answering = false
        val clock = DashLiveClock(
            listOf(DashUtcTiming("urn:mpeg:dash:utc:http-xsdate:2014", "https://time.test/now")),
            deviceMicros = { device },
            fetchText = {
                asks++
                if (!answering) error("timed out")
                // Forty seconds ahead of the device, which runs slow.
                "1970-01-01T00:01:40Z"
            },
            fetchDate = { error("not asked") },
        )
        device = 60_000_000L
        assertEquals(60_000_000L, clock.nowMicros(), "the device's clock stands while nothing answers")
        assertEquals(60_000_000L, clock.nowMicros(), "and the clock does not ask again at once")
        assertEquals(1, asks)
        answering = true
        device = 65_000_000L
        assertEquals(65_000_000L + 40_000_000L - 5_000_000L, clock.nowMicros(), "five seconds on it asks again")
        assertEquals(2, asks)
        device = 70_000_000L
        clock.nowMicros()
        assertEquals(2, asks, "an answer is kept")
    }

    /**
     * The clock measures again every five minutes, so a device clock that the system sets during a
     * long session does not move the window for good, and a measurement that fails keeps the last
     * one (#966).
     */
    @Test
    fun theClockMeasuresAgainAndKeepsTheLastAnswerWhenNoneComes() = runTest {
        var device = 0L
        var server: String? = "1970-01-01T00:01:00Z"
        var asks = 0
        val clock = DashLiveClock(
            listOf(DashUtcTiming("urn:mpeg:dash:utc:http-xsdate:2014", "https://time.test/now")),
            deviceMicros = { device },
            fetchText = { asks++; server ?: error("timed out") },
            fetchDate = { error("not asked") },
        )
        assertEquals(60_000_000L, clock.nowMicros(), "a minute ahead of the device")
        // The system sets the device ten seconds on, while the packager's time moved one second.
        device = 11_000_000L
        assertEquals(71_000_000L, clock.nowMicros(), "inside five minutes the first difference stands")
        assertEquals(1, asks)
        device = DashLiveClock.RESYNC_MICROS + 1_000_000L
        // The device has drifted ten seconds slow against the packager since the first measurement.
        server = "1970-01-01T00:06:11Z"
        assertEquals(371_000_000L, clock.nowMicros(), "five minutes on it measures again, and follows the drift")
        assertEquals(2, asks)
        device += DashLiveClock.RESYNC_MICROS
        server = null
        assertEquals(device + 70_000_000L, clock.nowMicros(), "a measurement that fails keeps the last one")
        assertEquals(3, asks)
    }

    /** A `direct` time was right only when the manifest was made, so it is read once and counted on from (#1179). */
    @Test
    fun aDirectTimeIsReadOnceForEachManifest() = runTest {
        var device = 1_000_000_000L
        val clock = DashLiveClock(
            listOf(DashUtcTiming("urn:mpeg:dash:utc:direct:2014", "1970-01-01T00:16:40Z")),
            deviceMicros = { device },
            fetchText = { error("not asked") },
            fetchDate = { error("not asked") },
        )
        assertEquals(1_000_000_000L, clock.nowMicros())
        device += DashLiveClock.RESYNC_MICROS + 1_000_000L
        assertEquals(device, clock.nowMicros(), "the live edge went back")
        clock.update(listOf(DashUtcTiming("urn:mpeg:dash:utc:direct:2014", "1970-01-01T00:16:50Z")))
        assertEquals(1_010_000_000L, clock.nowMicros(), "a refreshed manifest's own time is taken")
    }

    /** A device clock that the system sets back or forward does not move the window, measured or not (#1179). */
    @Test
    fun aDeviceClockThatIsSetDoesNotMoveTheWindow() = runTest {
        var device = 100_000_000_000L
        var elapsed = 0L
        var answering = true
        fun pass(seconds: Long) {
            device += seconds * 1_000_000L
            elapsed += seconds * 1_000_000L
        }
        val start = device
        val clock = DashLiveClock(
            listOf(DashUtcTiming("urn:mpeg:dash:utc:http-iso:2014", "https://time.test/now")),
            deviceMicros = { device },
            fetchText = { if (answering) DashHls.dateTime(start + elapsed) else error("timed out") },
            fetchDate = { error("not asked") },
            elapsedMicros = { elapsed },
        )
        assertEquals(start, clock.nowMicros())
        pass(600)
        assertEquals(start + elapsed, clock.nowMicros())
        device -= 3_600_000_000L
        pass(1)
        assertEquals(start + elapsed, clock.nowMicros(), "the window went back with the device's clock")
        answering = false
        device -= 3_600_000_000L
        pass(600)
        assertEquals(start + elapsed, clock.nowMicros(), "with no answer the time counts on from the last one")
    }

    /** A device that slept counts less elapsed time than passed, and its clock knows better (#1179). */
    @Test
    fun aDeviceThatSleptMovesTheWindowOn() = runTest {
        var device = 1_000_000_000L
        var elapsed = 0L
        val clock = DashLiveClock(
            listOf(DashUtcTiming("urn:mpeg:dash:utc:direct:2014", "1970-01-01T00:16:40Z")),
            deviceMicros = { device },
            fetchText = { error("not asked") },
            fetchDate = { error("not asked") },
            elapsedMicros = { elapsed },
        )
        clock.nowMicros()
        device += 3_600_000_000L
        elapsed += 1_000_000L
        assertEquals(device, clock.nowMicros())
    }

    /** A refreshed manifest's clocks are followed: one that names a source the first did not (#966). */
    @Test
    fun aRefreshedManifestsClocksAreFollowed() = runTest {
        var asks = 0
        val clock = DashLiveClock(
            emptyList(),
            deviceMicros = { 5_000_000L },
            fetchText = { asks++; "1970-01-01T00:00:35Z" },
            fetchDate = { error("not asked") },
        )
        assertEquals(5_000_000L, clock.nowMicros(), "no clock named: the device's")
        clock.update(listOf(DashUtcTiming("urn:mpeg:dash:utc:http-iso:2014", "https://time.test/now")))
        assertEquals(35_000_000L, clock.nowMicros(), "the refreshed manifest's clock answers at once")
        assertEquals(1, asks)
    }

    /**
     * When no clock answers, the `Date` of the manifest's own response gives the time to the second,
     * and a device within that second keeps its own finer time (#966).
     */
    @Test
    fun theManifestsDateStandsInWhenNoClockAnswers() = runTest {
        var device = 0L
        val clock = DashLiveClock(
            listOf(DashUtcTiming("urn:mpeg:dash:utc:http-xsdate:2014", "https://time.test/now")),
            deviceMicros = { device },
            fetchText = { error("timed out") },
            fetchDate = { error("not asked") },
            manifestDate = { "Thu, 01 Jan 1970 00:00:30 GMT" },
        )
        assertEquals(30_000_000L, clock.nowMicros(), "thirty seconds ahead, from the manifest's Date")
        val close = DashLiveClock(
            emptyList(),
            deviceMicros = { 29_600_000L },
            fetchText = { error("not asked") },
            fetchDate = { error("not asked") },
            manifestDate = { "Thu, 01 Jan 1970 00:00:30 GMT" },
        )
        assertEquals(29_600_000L, close.nowMicros(), "a device within the Date's second keeps its own time")
    }

    private val live = """
        <MPD type="dynamic" availabilityStartTime="1970-01-01T00:01:00Z" minimumUpdatePeriod="PT2S" timeShiftBufferDepth="PT10S">
            <Location>https://cdn.test/live/next.mpd</Location>
            <UTCTiming schemeIdUri="urn:mpeg:dash:utc:direct:2014" value="1970-01-01T00:02:01Z"/>
            <Period start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                    <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" initialization="v-init.mp4" startNumber="1" timescale="1000" duration="2000"/>
                    <Representation id="v" bandwidth="800000"/>
                </AdaptationSet>
            </Period>
        </MPD>
    """.trimIndent()

    @Test
    fun aLiveWindowFollowsTheManifestsClockAndARefreshItsLocation() = runTest {
        // The device thinks the presentation, which became available at one minute, has not begun.
        var device = 60_000_000L
        val fetched = mutableListOf<String>()
        val first = parse(live)
        val presentation = DashHls.presentation(first.periods.single(), live = true)
        val io = DashHlsMediaIo(
            presentation, first, "https://cdn.test/live/movie.mpd", DashUrlPolicy.Default, { BytesMediaIo(ByteArray(0)) },
            { url ->
                fetched += url
                parse(live.replace("next.mpd", "after.mpd"))
            },
            { device },
        )
        val address = presentation.tracks.single().address
        val playlist = io.openRelated(address)!!.readAll().decodeToString()
        // By the manifest's clock it is 61 s in: the newest whole segment ends at 60 s.
        assertTrue("v-30.m4s" in playlist && "v-31.m4s" !in playlist, playlist)
        device += 2_000_000L
        io.openRelated(address)!!.readAll()
        device += 2_000_000L
        io.openRelated(address)!!.readAll()
        assertEquals(listOf("https://cdn.test/live/next.mpd", "https://cdn.test/live/after.mpd"), fetched)
    }

    private val named = """
        <MPD type="static" mediaPresentationDuration="PT4S"><Period>
            <AdaptationSet contentType="video" mimeType="video/mp4">
                <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" timescale="1000" duration="2000"/>
                <Representation id="v" bandwidth="500000"/>
            </AdaptationSet>
            <AdaptationSet contentType="video" mimeType="video/mp4">
                <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
                <SegmentTemplate media="drm-${'$'}Number${'$'}.m4s" timescale="1000" duration="2000"/>
                <Representation id="drm" bandwidth="900000"/>
            </AdaptationSet>
            <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
                <Role schemeIdUri="urn:mpeg:dash:role:2011" value="description"/>
                <SegmentTemplate media="ad-${'$'}Number${'$'}.m4s" timescale="1000" duration="2000"/>
                <Representation id="ad" bandwidth="64000"/>
            </AdaptationSet>
            <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
                <Label>English "5.1"</Label>
                <Role schemeIdUri="urn:mpeg:dash:role:2011" value="main"/>
                <AudioChannelConfiguration schemeIdUri="urn:mpeg:dash:23003:3:audio_channel_configuration:2011" value="6"/>
                <SegmentTemplate media="a-${'$'}Number${'$'}.m4s" timescale="1000" duration="2000"/>
                <Representation id="a" bandwidth="384000"/>
            </AdaptationSet>
            <AdaptationSet contentType="text" mimeType="text/vtt" lang="fr">
                <Role schemeIdUri="urn:mpeg:dash:role:2011" value="forced-subtitle"/>
                <Representation id="forced" bandwidth="1"><BaseURL>forced.vtt</BaseURL></Representation>
            </AdaptationSet>
            <AdaptationSet contentType="text" mimeType="text/vtt" lang="fr">
                <Role schemeIdUri="urn:mpeg:dash:role:2011" value="caption"/>
                <Representation id="sdh" bandwidth="1"><BaseURL>sdh.vtt</BaseURL></Representation>
            </AdaptationSet>
        </Period></MPD>
    """.trimIndent()

    @Test
    fun renditionsCarryTheirSetsNamesRolesAndChannels() {
        val presentation = DashHls.presentation(parse(named).periods.single())
        val media = presentation.master.lines().filter { it.startsWith("#EXT-X-MEDIA:") }
        val (description, main) = media.filter { "TYPE=AUDIO" in it }
        assertTrue("NAME=\"en description\"" in description && "DEFAULT=NO" in description, description)
        assertTrue("CHARACTERISTICS=\"public.accessibility.describes-video\"" in description, description)
        assertTrue("NAME=\"English '5.1'\"" in main, "the label names it, its quotes made safe: $main")
        assertTrue("DEFAULT=YES" in main && "CHANNELS=\"6\"" in main, "the main set is the default and states its channels: $main")
        val (forced, sdh) = media.filter { "TYPE=SUBTITLES" in it }
        assertTrue("FORCED=YES" in forced && "NAME=\"fr forced\"" in forced, forced)
        assertFalse("FORCED" in sdh, sdh)
        assertTrue("NAME=\"fr captions\"" in sdh, sdh)
        assertTrue("CHARACTERISTICS=\"public.accessibility.describes-music-and-sound\"" in sdh, sdh)
    }

    @Test
    fun withNoMainSetTheDefaultSoundIsNotADescription() {
        val unmarked = named.replace("""<Role schemeIdUri="urn:mpeg:dash:role:2011" value="main"/>""", "")
        val audio = DashHls.presentation(parse(unmarked).periods.single()).master.lines().filter { "TYPE=AUDIO" in it }
        assertEquals(listOf("DEFAULT=NO", "DEFAULT=YES"), audio.map { line -> line.split(',').single { it.startsWith("DEFAULT=") } })
    }

    @Test
    fun namesThatWouldRepeatAreCounted() {
        val twice = named.replace("<Label>English \"5.1\"</Label>", "").replace("""value="main"""", """value="description"""")
        val audio = DashHls.presentation(parse(twice).periods.single()).master.lines().filter { "TYPE=AUDIO" in it }
        assertEquals(listOf("en description 1", "en description 2"), audio.map { it.substringAfter("NAME=\"").substringBefore('"') })
    }

    @Test
    fun anEncryptedSetIsLeftOutAndTheOthersKeepTheirPlaces() {
        val presentation = DashHls.presentation(parse(named).periods.single())
        val video = presentation.tracks.filter { it.role == DashHlsRole.Video }
        assertEquals(listOf("v"), video.map { it.representation.id }, "the encrypted variant is not offered")
        assertEquals(listOf(2, 3), presentation.tracks.filter { it.role == DashHlsRole.Audio }.map { it.setIndex })
        assertFalse("drm-" in presentation.master)
        val onlyEncrypted = parse(named.replace("""<Representation id="v" bandwidth="500000"/>""", """<ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011"/><Representation id="v" bandwidth="500000"/>"""))
        val period = onlyEncrypted.periods.single()
        assertTrue(DashHls.carries(period), "clear sound is still there to carry")
    }

    private fun livePlan(template: String, now: Long, attributes: String = "", start: String = "1970-01-01T00:00:00Z"): List<DashTimedSegment> {
        val manifest = parse(
            """<MPD type="dynamic" availabilityStartTime="$start" $attributes><Period start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                    <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" startNumber="0" $template
                    <Representation id="v" bandwidth="1"/>
                </AdaptationSet></Period></MPD>""",
        )
        val period = manifest.periods.single()
        val representation = period.adaptationSets.single().representations.single()
        return assertNotNull(DashManifestParser.timedPlan(manifest, period, representation, DashUrlPolicy.Default, now)).segments
    }

    /** A segment length that is no whole number of microseconds adds no error for each segment since 1970 (#1135). */
    @Test
    fun theLiveEdgeIsCountedInTheManifestsOwnUnits() {
        val now = 1_797_897_600_000_000L
        for ((duration, timescale) in listOf(96_256L to 48_000L, 300_300L to 90_000L)) {
            val segments = livePlan("""timescale="$timescale" duration="$duration"/>""", now, """timeShiftBufferDepth="PT60S"""")
            val ended = now / 1_000_000 * timescale / duration
            assertEquals(ended - 1, segments.last().number, "segments of $duration that do not exist yet are listed")
            assertTrue(segments.last().let { it.startMicros + it.durationMicros } in now - 4_000_000..now)
            assertEquals(segments.map { it.startMicros + it.durationMicros }.dropLast(1), segments.map { it.startMicros }.drop(1), "one begins where the last ends")
        }
    }

    /** A live stream that names no time shift buffer keeps what it published, and lists it from its start (#1189). */
    @Test
    fun aLiveStreamWithoutAStatedBufferIsListedFromItsStart() {
        val templates = listOf(
            """timescale="1" duration="2"/>""",
            """timescale="1"><SegmentTimeline><S t="0" d="2" r="-1"/></SegmentTimeline></SegmentTemplate>""",
        )
        for (template in templates) {
            assertEquals(300, livePlan(template, 600_000_000L).size)
            assertEquals(5, livePlan(template, 600_000_000L, """timeShiftBufferDepth="PT10S"""").size, "a stated buffer still counts")
            val month = 30 * 86_400_000_000L
            val listed = livePlan(template, month)
            assertEquals(month / 2_000_000 - 1, listed.last().number, "the newest segment of a stream that ran for a month")
            assertEquals(43_200, listed.size, "a day of it can be rewound")
        }
        val fast = livePlan(templates[1].replace("d=\"2\"", "d=\"1\"").replace("timescale=\"1\"", "timescale=\"4\""), 30 * 86_400_000_000L)
        assertEquals(99_999, fast.size, "a timeline past the plan's limit keeps the segments nearest the edge")
        assertEquals(30 * 86_400L * 4 - 1, fast.last().number)
    }

    /** With one segment in hand the next is listed too late, so a short delay is lengthened to two (#1298). */
    @Test
    fun aShortSuggestedDelayStillStartsTwoSegmentsBehind() {
        val plan = DashTimedPlan(null, null, livePlan("""timescale="1" duration="4"/>""", 60_000_000L))
        fun tag(delay: Long) = DashHls.mediaPlaylist(plan, live = true, startBehindLiveMicros = delay).lines().single { it.startsWith("#EXT-X-START") }
        assertEquals("#EXT-X-START:TIME-OFFSET=-8.000000", tag(4_000_000L))
        assertEquals("#EXT-X-START:TIME-OFFSET=-12.000000", tag(12_000_000L))
    }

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
    private class BytesMediaIo(private val bytes: ByteArray) : MediaIo {
        private var position = 0
        override val size: Long get() = bytes.size.toLong()
        override val seekable: Boolean get() = true

        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position >= bytes.size) return -1
            val count = minOf(length, bytes.size - position)
            bytes.copyInto(into, offset, position, position + count)
            position += count
            return count
        }

        override suspend fun seek(position: Long) {
            this.position = position.toInt()
        }

        override fun close() {}
    }
}
