package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.network.keepOneHlsVariant
import io.github.yuroyami.kiteplayer.network.hlsCameraAngles
import io.github.yuroyami.kiteplayer.CameraAngle
import io.github.yuroyami.kiteplayer.MediaIo
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A DASH manifest written out as the HLS playlists that stand in for it (#295). */
class DashHlsTest {

    private val separateSets = """
        <MPD type="static" mediaPresentationDuration="PT9S">
            <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4" frameRate="30">
                    <SegmentTemplate media="v-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s"
                                     initialization="v-${'$'}RepresentationID${'$'}-init.mp4" timescale="1000" duration="4000"/>
                    <Representation id="hi" bandwidth="900000" codecs="avc1.64001e" width="640" height="360"/>
                    <Representation id="lo" bandwidth="300000" codecs="avc1.64000d" width="320" height="180"/>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
                    <SegmentTemplate media="a-${'$'}Number${'$'}.m4s" initialization="a-init.mp4" timescale="48000">
                        <SegmentTimeline><S t="0" d="192000" r="1"/><S d="48000"/></SegmentTimeline>
                    </SegmentTemplate>
                    <Representation id="a" bandwidth="96000" codecs="mp4a.40.2"/>
                </AdaptationSet>
                <AdaptationSet contentType="text" mimeType="application/ttml+xml" lang="en">
                    <Representation id="ttml" bandwidth="1000"><BaseURL>subs.ttml</BaseURL></Representation>
                </AdaptationSet>
                <AdaptationSet contentType="text" mimeType="text/vtt" lang="de">
                    <Representation id="vtt" bandwidth="1000"><BaseURL>subs-de.vtt</BaseURL></Representation>
                </AdaptationSet>
            </Period>
        </MPD>
    """.trimIndent()

    private fun parse(xml: String, url: String = "https://cdn.test/vod/movie.mpd", policy: DashUrlPolicy = DashUrlPolicy.Default) =
        DashManifestParser.parse(xml, url, policy)

    /**
     * A set marked with transfer characteristics 16 is PQ and one marked 18 is HLG, at the set or
     * the representation, and the HLS stand-in says so the way an HLS master does (#447).
     */
    @Test
    fun theTransferCharacteristicsPropertyBecomesTheVariantsVideoRange() {
        val xml = """
            <MPD type="static" mediaPresentationDuration="PT8S">
                <Period>
                    <AdaptationSet contentType="video" mimeType="video/mp4">
                        <SegmentTemplate media="sdr-${'$'}Number${'$'}.m4s" initialization="sdr-init.mp4" timescale="1000" duration="4000"/>
                        <Representation id="sdr" bandwidth="6000000" codecs="avc1.640028" width="1920" height="1080"/>
                    </AdaptationSet>
                    <AdaptationSet contentType="video" mimeType="video/mp4">
                        <SupplementalProperty schemeIdUri="urn:mpeg:mpegB:cicp:TransferCharacteristics" value="16"/>
                        <SegmentTemplate media="hdr-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" initialization="hdr-${'$'}RepresentationID${'$'}-init.mp4" timescale="1000" duration="4000"/>
                        <Representation id="pq" bandwidth="8000000" codecs="hvc1.2.4.L150.90" width="1920" height="1080"/>
                        <Representation id="hlg" bandwidth="7000000" codecs="hvc1.2.4.L150.90" width="1920" height="1080">
                            <EssentialProperty schemeIdUri="urn:mpeg:mpegB:cicp:TransferCharacteristics" value="18"/>
                        </Representation>
                        <Representation id="sdr709" bandwidth="5000000" codecs="hvc1.1.6.L150.90" width="1920" height="1080">
                            <SupplementalProperty schemeIdUri="urn:mpeg:mpegB:cicp:TransferCharacteristics" value="1"/>
                        </Representation>
                    </AdaptationSet>
                </Period>
            </MPD>
        """.trimIndent()
        val period = parse(xml).periods.single()
        val ranges = period.adaptationSets.flatMap { it.representations }.associate { it.id to it.videoRange }
        assertEquals(mapOf<String?, String?>("sdr" to null, "pq" to "PQ", "hlg" to "HLG", "sdr709" to null), ranges)
        val variants = DashHls.presentation(period).master.lines().filter { it.startsWith("#EXT-X-STREAM-INF:") }
        assertEquals(1, variants.count { "VIDEO-RANGE=PQ" in it }, variants.joinToString("\n"))
        assertEquals(1, variants.count { "VIDEO-RANGE=HLG" in it }, variants.joinToString("\n"))
        assertEquals(2, variants.count { "VIDEO-RANGE" !in it }, variants.joinToString("\n"))
    }

    /**
     * A trick play set, which holds keyframes for fast forward, is marked by an EssentialProperty this
     * reader does not play, so it is left out rather than offered as the lowest quality (#622). An
     * essential colour description, which the reader does understand, keeps its set.
     */
    @Test
    fun aSetWithAnEssentialPropertyThePlayerDoesNotUnderstandIsLeftOut() {
        val period = parse(
            """
            <MPD type="static" mediaPresentationDuration="PT4S">
                <Period>
                    <AdaptationSet id="1" contentType="video" mimeType="video/mp4" codecs="avc1.64001f">
                        <SegmentTemplate media="v-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" initialization="v-${'$'}RepresentationID${'$'}.mp4" timescale="1" duration="2"/>
                        <EssentialProperty schemeIdUri="urn:mpeg:mpegB:cicp:ColourPrimaries" value="1"/>
                        <Representation id="hi" bandwidth="6000000" width="1920" height="1080"/>
                        <Representation id="lo" bandwidth="400000" width="640" height="360"/>
                        <Representation id="odd" bandwidth="300000" width="320" height="180">
                            <EssentialProperty schemeIdUri="urn:example:unknown" value="1"/>
                        </Representation>
                    </AdaptationSet>
                    <AdaptationSet id="2" contentType="video" mimeType="video/mp4" codecs="avc1.64001f" maxFrameRate="1/2">
                        <EssentialProperty schemeIdUri="http://dashif.org/guidelines/trickmode" value="1"/>
                        <SegmentTemplate media="t-${'$'}Number${'$'}.m4s" initialization="t.mp4" timescale="1" duration="8"/>
                        <Representation id="trick" bandwidth="80000" width="320" height="180"/>
                    </AdaptationSet>
                </Period>
            </MPD>
            """.trimIndent(),
        ).periods.single()
        assertEquals(listOf("1"), period.adaptationSets.map { it.id }, "the trick play set was kept")
        assertEquals(listOf("hi", "lo"), period.adaptationSets.single().representations.map { it.id })
        val variants = DashHls.presentation(period).master.lines().filter { it.startsWith("#EXT-X-STREAM-INF:") }
        assertEquals(2, variants.size, variants.joinToString("\n"))
        assertTrue(variants.none { "BANDWIDTH=80000" in it }, variants.joinToString("\n"))
    }

    /**
     * An audio only Period offers every audio set: the default one by its role carries the variants,
     * and each other set is a rendition beside them (#630). Taking the first set alone, a description
     * listed first was the only sound a listener could hear.
     */
    @Test
    fun anAudioOnlyPeriodOffersEveryAudioSetAndTheMainOneByDefault() {
        val period = parse(
            """
            <MPD type="static" mediaPresentationDuration="PT4S">
                <Period>
                    <AdaptationSet id="desc" contentType="audio" mimeType="audio/mp4" lang="en" codecs="mp4a.40.2">
                        <Role schemeIdUri="urn:mpeg:dash:role:2011" value="description"/>
                        <SegmentTemplate media="d-${'$'}Number${'$'}.m4s" initialization="d.mp4" timescale="1" duration="2"/>
                        <Representation id="d" bandwidth="64000"/>
                    </AdaptationSet>
                    <AdaptationSet id="main" contentType="audio" mimeType="audio/mp4" lang="en" codecs="mp4a.40.2">
                        <Role schemeIdUri="urn:mpeg:dash:role:2011" value="main"/>
                        <SegmentTemplate media="m-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" initialization="m-${'$'}RepresentationID${'$'}.mp4" timescale="1" duration="2"/>
                        <Representation id="m-lo" bandwidth="64000"/>
                        <Representation id="m-hi" bandwidth="128000"/>
                    </AdaptationSet>
                </Period>
            </MPD>
            """.trimIndent(),
        ).periods.single()
        val presentation = DashHls.presentation(period)
        val lines = presentation.master.lines()
        val variants = lines.filter { it.startsWith("#EXT-X-STREAM-INF:") }
        val variantTracks = presentation.tracks.filter { it.role == DashHlsRole.Audio && lines.contains(it.address) }
        assertEquals(setOf("main"), variantTracks.map { it.set.id }.toSet(), "the variants came from the description: ${presentation.master}")
        assertTrue(variants.all { "AUDIO=\"" in it }, presentation.master)
        val renditions = lines.filter { it.startsWith("#EXT-X-MEDIA:TYPE=AUDIO") }
        assertEquals(2, renditions.size, presentation.master)
        val own = renditions.single { "URI=" !in it }
        assertTrue("DEFAULT=YES" in own, "the variants' own sound is the default: $own")
        val description = renditions.single { "URI=" in it }
        assertTrue("DEFAULT=NO" in description && "public.accessibility.describes-video" in description, description)
        val address = description.substringAfter("URI=\"").substringBefore('"')
        assertEquals("desc", presentation.tracks.single { it.address == address }.set.id)
    }

    private fun pictureSet(id: String, bandwidths: List<Int>, inner: String = "") =
        """<AdaptationSet id="$id" contentType="video" mimeType="video/mp4">$inner""" +
            """<SegmentTemplate media="$id-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" initialization="$id.mp4" timescale="1" duration="2"/>""" +
            bandwidths.joinToString("") { """<Representation id="$id$it" bandwidth="$it"/>""" } + "</AdaptationSet>"

    private fun role(value: String) = """<Role schemeIdUri="urn:mpeg:dash:role:2011" value="$value"/>"""

    /** The bandwidths of the variants of the film that a Period of [sets] offers. */
    private fun ladder(vararg sets: String): List<Int> =
        DashHls.presentation(parse("""<MPD type="static" mediaPresentationDuration="PT4S"><Period>${sets.joinToString("")}</Period></MPD>""").periods.single())
            .master.lines().filter { it.startsWith("#EXT-X-STREAM-INF:") && ("X-KITE-ANGLE" !in it || "X-KITE-ANGLE=0" in it) }
            .map { it.substringAfter("BANDWIDTH=").substringBefore(',').toInt() }

    private fun period(vararg sets: String) =
        parse("<MPD type=\"static\" mediaPresentationDuration=\"PT4S\"><Period>${sets.joinToString("")}</Period></MPD>").periods.single()

    /** Each other picture is a camera with its own ladder, and finds itself again in the next Period (#1592). */
    @Test
    fun eachOtherPictureIsACameraWithItsOwnQualities() {
        fun view(value: Int) = "<Viewpoint schemeIdUri=\"urn:mpeg:dash:viewpoint:2011\" value=\"$value\"/>"
        val film = pictureSet("film", listOf(3_000), role("main"))
        val first = period(
            film, pictureSet("goal", listOf(900, 2_000), view(2) + "<Label>Behind the \"goal\"</Label>"),
            pictureSet("bench", listOf(800), role("alternate")), pictureSet("goal2", listOf(1_500), view(2) + "<Label>Behind the \"goal\"</Label>"),
        )
        val presentation = DashHls.presentation(first)
        val master = hlsMasterOf(presentation.master)
        assertEquals(listOf<Int?>(0, 1, 1, 1, 2), master.variants.map { it.angle })
        assertEquals(listOf(3_000L, 900L, 1_500L, 2_000L, 800L), master.variants.map { it.bandwidth })
        assertEquals(
            listOf(CameraAngle(0, null, null, listOf("main")), CameraAngle(1, "Behind the 'goal'"), CameraAngle(2, null, null, listOf("alternate"))),
            hlsCameraAngles(master.variants),
        )
        val goal = presentation.tracks.single { it.representation.bandwidth == 2_000L }
        val second = period(pictureSet("other", listOf(700), view(9)), pictureSet("again", listOf(1_000, 1_900), view(2)), film)
        assertEquals(1 to 1, DashPeriods.match(goal, first, second), "the same camera at the nearest bitrate")
        assertEquals(0 to 0, DashPeriods.match(goal, first, period(film)), "a Period without the camera plays the film")
    }

    private fun hlsMasterOf(text: String) = assertNotNull(keepOneHlsVariant(text, null, null))

    /** Another picture beside the film, such as sign language or a second camera, is no quality of the film (#1164). */
    @Test
    fun aSecondPictureIsNotAQualityOfTheFilm() {
        val film = pictureSet("film", listOf(5_000, 3_000, 1_500), role("main"))
        assertEquals(listOf(1_500, 3_000, 5_000), ladder(film, pictureSet("sign", listOf(1_000), role("sign"))))
        assertEquals(listOf(1_500, 3_000, 5_000), ladder(pictureSet("sign", listOf(1_000), role("sign")), film), "whatever the order")
        val camera = """<Viewpoint schemeIdUri="urn:mpeg:dash:viewpoint:2011" value="%%"/>"""
        assertEquals(
            listOf(3_000),
            ladder(pictureSet("one", listOf(3_000), camera.replace("%%", "1")), pictureSet("two", listOf(1_000), camera.replace("%%", "2"))),
        )
        assertEquals(listOf(1_000), ladder(pictureSet("only", listOf(1_000), role("alternate"))), "a picture with no film beside it plays")
    }

    /** A ladder split over two sets, one per codec or joined by the switching property, stays whole (#1164). */
    @Test
    fun aLadderSplitOverTwoSetsStaysWhole() {
        val joined = """<SupplementalProperty schemeIdUri="urn:mpeg:dash:adaptation-set-switching:2016" value="%%"/>"""
        assertEquals(
            listOf(1_000, 3_000),
            ladder(
                pictureSet("1", listOf(3_000), role("main") + joined.replace("%%", "2")),
                pictureSet("2", listOf(1_000), role("alternate") + joined.replace("%%", "1")),
                pictureSet("3", listOf(500), role("alternate")),
            ),
        )
        assertEquals(listOf(1_000, 3_000), ladder(pictureSet("1", listOf(3_000), role("main")), pictureSet("2", listOf(1_000), role("main"))))
    }

    private val filesOnly = """<MPD type="static" mediaPresentationDuration="PT4S"><Period>
        <AdaptationSet mimeType="video/mp4"><Representation id="v" bandwidth="1000" codecs="avc1.640028">
          <BaseURL>video.mp4</BaseURL></Representation></AdaptationSet>
        <AdaptationSet mimeType="audio/mp4"><Representation id="a" bandwidth="100" codecs="mp4a.40.2">
          <AudioChannelConfiguration schemeIdUri="urn:example:channels" value="surround"/>
          <AudioChannelConfiguration schemeIdUri="urn:mpeg:mpegB:cicp:ChannelConfiguration" value="6"/>
          <BaseURL>audio.mp4</BaseURL></Representation></AdaptationSet>
        </Period></MPD>"""

    /** One file for each representation, with no SegmentBase, plays as one with a SegmentBase does (#1327). */
    @Test
    fun aRepresentationThatIsOnlyAFilePlaysByItsIndex() = runTest {
        val url = "https://cdn.test/vod/movie.mpd"
        val file = isoFile(listOf(100L to 2_000L, 100L to 2_000L)).bytes
        val route = DashDoor.route(url, parse(filesOnly), DashUrlPolicy.Default, Long.MAX_VALUE)
        val reader = route.reader(
            DashTransport(open = { BytesIo(file) }, fetch = { _, _, _ -> error("not asked") }, refetch = { error("not asked") }, bitsPerSecond = { null }),
        )
        val master = reader.text()
        assertTrue("TYPE=AUDIO" in master, master)
        val video = assertNotNull(reader.openRelated(master.lines().first { it.startsWith("https://") })).text()
        assertEquals(2, video.lines().count { it == "https://cdn.test/vod/video.mp4" }, video)
    }

    /** Files with picture and sound together change quality when they have an index, and else the best one plays (#1327). */
    @Test
    fun aLadderOfWholeFilesPlaysByTheirIndexesOrTheBestAlone() = runTest {
        val manifest = parse(
            """<MPD type="static" mediaPresentationDuration="PT4S"><Period><AdaptationSet mimeType="video/mp4">
                <Representation id="low" bandwidth="1000"><BaseURL>low.mp4</BaseURL></Representation>
                <Representation id="high" bandwidth="2000"><BaseURL>high.mp4</BaseURL></Representation>
                </AdaptationSet></Period></MPD>""",
        )
        suspend fun first(file: ByteArray): MediaIo =
            DashDoor.route("https://cdn.test/vod/movie.mpd", manifest, DashUrlPolicy.Default, Long.MAX_VALUE).reader(
                DashTransport(open = { BytesIo(file, it) }, fetch = { _, _, _ -> error("not asked") }, refetch = { error("not asked") }, bitsPerSecond = { null }),
            )
        assertEquals(2, first(isoFile(listOf(100L to 4_000L)).bytes).text().lines().count { it.startsWith("#EXT-X-STREAM-INF") })
        val plain = box("ftyp", ByteArray(8)) + box("mdat", ByteArray(10))
        assertEquals("https://cdn.test/vod/high.mp4", first(plain).location)
    }

    /** The channels come from the first element that states a number (#1327). */
    @Test
    fun theChannelCountComesFromTheFirstElementThatStatesOne() {
        val audio = parse(filesOnly).periods.single().adaptationSets[1]
        assertEquals(6, audio.representations.single().audioChannels)
    }

    /** A size the adaptation set states once holds for each of its representations, as Shaka Packager writes it (#623). */
    @Test
    fun aSizeOnTheAdaptationSetReachesItsRepresentations() {
        val period = parse(
            """
            <MPD type="static" mediaPresentationDuration="PT4S">
                <Period>
                    <AdaptationSet contentType="video" mimeType="video/mp4" codecs="hvc1.2.4.L153.90" width="3840" height="2160">
                        <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" initialization="v-init.mp4" timescale="1" duration="2"/>
                        <Representation id="uhd" bandwidth="16000000"/>
                        <Representation id="own" bandwidth="8000000" width="2560" height="1440"/>
                    </AdaptationSet>
                </Period>
            </MPD>
            """.trimIndent(),
        ).periods.single()
        val sizes = period.adaptationSets.single().representations.associate { it.id to (it.width to it.height) }
        assertEquals(mapOf<String?, Pair<Int?, Int?>>("uhd" to (3840 to 2160), "own" to (2560 to 1440)), sizes)
        val variants = DashHls.presentation(period).master.lines().filter { it.startsWith("#EXT-X-STREAM-INF:") }
        assertTrue(variants.any { "RESOLUTION=3840x2160" in it }, variants.joinToString("\n"))
        assertTrue(variants.any { "RESOLUTION=2560x1440" in it }, "a representation's own size wins: ${variants.joinToString("\n")}")
    }

    /**
     * Each variant pairs with an audio tier (#859). Of three video representations and two audio
     * ones, the lowest picture takes the lowest sound, and the two above it the highest. Each pair
     * has its own group, and a variant's bandwidth counts its own sound.
     */
    @Test
    fun eachVariantPairsWithTheAudioTierOfItsRank() {
        val period = parse(
            """
            <MPD type="static" mediaPresentationDuration="PT4S">
                <Period>
                    <AdaptationSet contentType="video" mimeType="video/mp4" codecs="avc1.64001f">
                        <SegmentTemplate media="v-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" initialization="v-${'$'}RepresentationID${'$'}.mp4" timescale="1" duration="2"/>
                        <Representation id="hd" bandwidth="2000000" width="1280" height="720"/>
                        <Representation id="sd" bandwidth="300000" width="320" height="180"/>
                        <Representation id="md" bandwidth="900000" width="640" height="360"/>
                    </AdaptationSet>
                    <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en" codecs="mp4a.40.2">
                        <SegmentTemplate media="a-${'$'}RepresentationID${'$'}-${'$'}Number${'$'}.m4s" initialization="a-${'$'}RepresentationID${'$'}.mp4" timescale="1" duration="2"/>
                        <Representation id="a-hi" bandwidth="128000"/>
                        <Representation id="a-lo" bandwidth="64000"/>
                    </AdaptationSet>
                </Period>
            </MPD>
            """.trimIndent(),
        ).periods.single()
        val presentation = DashHls.presentation(period)
        val lines = presentation.master.lines()
        val variants = lines.filter { it.startsWith("#EXT-X-STREAM-INF:") }
        assertEquals(
            listOf("BANDWIDTH=364000" to "audio-1", "BANDWIDTH=1028000" to "audio-2", "BANDWIDTH=2128000" to "audio-2"),
            variants.map { it.substringAfter(':').substringBefore(',') to it.substringAfter("AUDIO=\"").substringBefore('"') },
            presentation.master,
        )
        val renditions = lines.filter { it.startsWith("#EXT-X-MEDIA:TYPE=AUDIO") }
        assertEquals(2, renditions.size, presentation.master)
        fun tierOf(group: String): String? {
            val line = renditions.single { "GROUP-ID=\"$group\"" in it }
            assertTrue("NAME=\"en\"" in line && "LANGUAGE=\"en\"" in line, "a tier's counterpart is found by its name and language: $line")
            val address = line.substringAfter("URI=\"").substringBefore('"')
            return presentation.tracks.single { it.address == address }.representation.id
        }
        assertEquals("a-lo", tierOf("audio-1"))
        assertEquals("a-hi", tierOf("audio-2"))
    }

    @Test
    fun separateVideoAndAudioSetsBecomeVariantsAndOneRendition() {
        val period = parse(separateSets).periods.single()
        assertTrue(DashHls.carries(period))
        val presentation = DashHls.presentation(period)
        val lines = presentation.master.lines()
        val variants = lines.filter { it.startsWith("#EXT-X-STREAM-INF:") }
        assertEquals(2, variants.size, presentation.master)
        // Ascending bandwidth, each with the sound it needs counted in.
        assertTrue(variants[0].contains("BANDWIDTH=396000"), variants[0])
        assertTrue(variants[0].contains("CODECS=\"avc1.64000d,mp4a.40.2\""), variants[0])
        assertTrue(variants[0].contains("RESOLUTION=320x180"), variants[0])
        assertTrue(variants[0].contains("FRAME-RATE=30.000"), variants[0])
        assertTrue(variants[1].contains("BANDWIDTH=996000"), variants[1])
        assertTrue(variants.all { "AUDIO=\"audio\"" in it && "SUBTITLES=\"subtitles\"" in it })
        val renditions = lines.filter { it.startsWith("#EXT-X-MEDIA:") }
        assertEquals(3, renditions.size, "one sound, the TTML set and the WebVTT set (#402): ${presentation.master}")
        assertTrue(renditions[0].contains("TYPE=AUDIO") && renditions[0].contains("LANGUAGE=\"en\"") && renditions[0].contains("DEFAULT=YES"))
        assertTrue(renditions[1].contains("TYPE=SUBTITLES") && renditions[1].contains("LANGUAGE=\"en\""))
        assertTrue(renditions[2].contains("TYPE=SUBTITLES") && renditions[2].contains("LANGUAGE=\"de\""))
        // Every address the master names is one the presentation answers.
        val named = lines.filter { it.startsWith("https://") } +
            renditions.map { it.substringAfter("URI=\"").substringBefore('"') }
        assertEquals(5, named.size)
        named.forEach { assertNotNull(presentation.track(it), "$it is not answered") }
        assertTrue(named.all { it.startsWith("https://${DashHls.HOST}/") })
    }

    @Test
    fun aTemplateBecomesAFinishedPlaylistWithItsInitialization() {
        val manifest = parse(separateSets)
        val period = manifest.periods.single()
        val hi = period.adaptationSets[0].representations[0]
        val plan = assertNotNull(DashManifestParser.timedPlan(manifest, period, hi, DashUrlPolicy.Default, null))
        val playlist = DashHls.mediaPlaylist(plan, live = false)
        assertTrue("#EXT-X-MAP:URI=\"https://cdn.test/vod/v-hi-init.mp4\"" in playlist, playlist)
        assertTrue("#EXT-X-TARGETDURATION:4" in playlist, playlist)
        assertTrue("#EXT-X-MEDIA-SEQUENCE:1" in playlist, playlist)
        assertTrue(playlist.trimEnd().endsWith("#EXT-X-ENDLIST"), playlist)
        // 9 s in 4 s segments: three of them, and the last lasts the 1 s that is left, so the
        // playlist is as long as the presentation.
        assertEquals(
            listOf("https://cdn.test/vod/v-hi-1.m4s", "https://cdn.test/vod/v-hi-2.m4s", "https://cdn.test/vod/v-hi-3.m4s"),
            playlist.lines().filter { it.startsWith("https://") },
        )
        assertEquals(listOf("#EXTINF:4.000000,", "#EXTINF:4.000000,", "#EXTINF:1.000000,"), playlist.lines().filter { it.startsWith("#EXTINF") })
    }

    @Test
    fun aTimelineGivesEachSegmentItsOwnLength() {
        val manifest = parse(separateSets)
        val period = manifest.periods.single()
        val audio = period.adaptationSets[1].representations.single()
        val plan = assertNotNull(DashManifestParser.timedPlan(manifest, period, audio, DashUrlPolicy.Default, null))
        assertEquals(listOf(4_000_000L, 4_000_000L, 1_000_000L), plan.segments.map { it.durationMicros })
        assertEquals(listOf(0L, 4_000_000L, 8_000_000L), plan.segments.map { it.startMicros })
        val playlist = DashHls.mediaPlaylist(plan, live = false)
        assertEquals(listOf("#EXTINF:4.000000,", "#EXTINF:4.000000,", "#EXTINF:1.000000,"), playlist.lines().filter { it.startsWith("#EXTINF") })
    }

    @Test
    fun aSegmentListOfByteRangesBecomesByteRanges() {
        val manifest = parse(
            """
            <MPD type="static" mediaPresentationDuration="PT4S">
                <Period>
                    <AdaptationSet contentType="video" mimeType="video/mp4">
                        <Representation id="v" bandwidth="500000">
                            <BaseURL>one.mp4</BaseURL>
                            <SegmentList timescale="1000" duration="2000">
                                <Initialization range="0-999"/>
                                <SegmentURL mediaRange="1000-4999"/>
                                <SegmentURL mediaRange="5000-8999"/>
                            </SegmentList>
                        </Representation>
                    </AdaptationSet>
                </Period>
            </MPD>
            """.trimIndent(),
        )
        val period = manifest.periods.single()
        assertTrue(DashHls.carries(period))
        val plan = assertNotNull(DashManifestParser.timedPlan(manifest, period, period.adaptationSets[0].representations[0], DashUrlPolicy.Default, null))
        val playlist = DashHls.mediaPlaylist(plan, live = false)
        assertTrue("#EXT-X-MAP:URI=\"https://cdn.test/vod/one.mp4\",BYTERANGE=\"1000@0\"" in playlist, playlist)
        assertEquals(listOf("#EXT-X-BYTERANGE:4000@1000", "#EXT-X-BYTERANGE:4000@5000"), playlist.lines().filter { it.startsWith("#EXT-X-BYTERANGE") })
    }

    @Test
    fun webmSegmentsAreCarriedAsFragmentedMp4Is() {
        val period = parse(
            """
            <MPD type="static" mediaPresentationDuration="PT4S">
                <Period>
                    <AdaptationSet contentType="video" mimeType="video/webm">
                        <SegmentTemplate media="v-${'$'}Number${'$'}.webm" initialization="v-init.webm" timescale="1" duration="2"/>
                        <Representation id="v" bandwidth="500000" codecs="vp09.00.11.08" width="320" height="180"/>
                    </AdaptationSet>
                    <AdaptationSet contentType="audio" mimeType="audio/webm">
                        <SegmentTemplate media="a-${'$'}Number${'$'}.webm" initialization="a-init.webm" timescale="1" duration="2"/>
                        <Representation id="a" bandwidth="64000" codecs="opus"/>
                    </AdaptationSet>
                </Period>
            </MPD>
            """.trimIndent(),
        ).periods.single()
        assertTrue(DashHls.carries(period), "WebM rides the HLS path (#401)")
        val presentation = DashHls.presentation(period)
        assertTrue("CODECS=\"vp09.00.11.08,opus\"" in presentation.master, presentation.master)
        assertTrue("#EXT-X-MEDIA:TYPE=AUDIO" in presentation.master, presentation.master)
    }

    @Test
    fun aWebmFileWhoseCuesNameItsClustersBecomesByteRanges() = runTest {
        val file = WebmBytes.file(listOf(0, 2000, 4000), blockBytes = 500, durationMillis = 5000.0)
        val init = file.firstCluster
        for (segmentBase in listOf(
            // As ffmpeg's webm_dash_manifest muxer writes it.
            "<SegmentBase indexRange=\"${file.cues.first}-${file.cues.last}\"><Initialization range=\"0-${init - 1}\"/></SegmentBase>",
            // Nothing given: the start of the file says where the Segment, the scale and the Cues are.
            "<SegmentBase/>",
        )) {
            val manifest = parse(
                """
                <MPD type="static" mediaPresentationDuration="PT5S">
                    <Period>
                        <AdaptationSet contentType="video" mimeType="video/webm" codecs="vp9">
                            <Representation id="v" bandwidth="500000"><BaseURL>single.webm</BaseURL>$segmentBase</Representation>
                        </AdaptationSet>
                    </Period>
                </MPD>
                """.trimIndent(),
            )
            val period = manifest.periods.single()
            assertTrue(DashHls.carries(period), "a single WebM file with an index rides the HLS path")
            val presentation = DashHls.presentation(period)
            val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { url ->
                assertEquals("https://cdn.test/vod/single.webm", url)
                BytesMediaIo(file.bytes)
            }, null, { 0L })
            val playlist = io.openRelated(presentation.tracks.single().address)!!.readAll().decodeToString()
            assertTrue("#EXT-X-MAP:URI=\"https://cdn.test/vod/single.webm\",BYTERANGE=\"$init@0\"" in playlist, playlist)
            assertEquals(
                file.clusters.map { "#EXT-X-BYTERANGE:${it.last - it.first + 1}@${it.first}" },
                playlist.lines().filter { it.startsWith("#EXT-X-BYTERANGE") },
                "each cluster is a segment, and the last ends where the Cues begin",
            )
            assertEquals(listOf("#EXTINF:2.000000,", "#EXTINF:2.000000,", "#EXTINF:1.000000,"), playlist.lines().filter { it.startsWith("#EXTINF") })
        }
    }

    /** FFmpeg asks for a track's initialization at the open and after every seek, and the server once (#1861). */
    @Test
    fun anInitializationIsReadFromTheServerOnce() = runTest {
        for (stated in listOf("initialization=\"v-init.mp4\"", "")) {
            val manifest = parse(
                """
                <MPD type="static" mediaPresentationDuration="PT8S">
                    <Period>
                        <AdaptationSet contentType="video" mimeType="video/mp4">
                            <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" $stated timescale="1" duration="4"/>
                            <Representation id="v" bandwidth="500000"/>
                        </AdaptationSet>
                    </Period>
                </MPD>
                """.trimIndent(),
            )
            val presentation = DashHls.presentation(manifest.periods.single())
            val asked = ArrayList<String>()
            val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { url ->
                asked += url.substringAfterLast('/')
                BytesMediaIo(url.substringAfterLast('/').encodeToByteArray())
            }, null, { 0L })
            val _ = io.openRelated(presentation.tracks.single().address)!!.readAll()
            repeat(3) {
                assertEquals("v-init.mp4", io.openRelated("https://cdn.test/vod/v-init.mp4", 0L, null)!!.readAll().decodeToString())
                val _ = io.openRelated("https://cdn.test/vod/v-1.m4s", 0L, null)
            }
            val times = if (stated.isEmpty()) 3 else 1
            assertEquals(times, asked.count { it == "v-init.mp4" }, "an address no playlist names as one is not kept: $asked")
            assertEquals(3, asked.count { it == "v-1.m4s" }, "$asked")
        }
    }

    /**
     * The header and the index of every track are asked for together, and the header that was read for
     * the index is the one FFmpeg gets (#1853).
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun theTracksOfAnOnDemandPresentationAreIndexedInOneRoundTrip() = runTest {
        val file = WebmBytes.file(listOf(0, 2000, 4000), blockBytes = 500, durationMillis = 5000.0)
        val init = file.firstCluster
        fun set(type: String, codec: String) =
            """
            <AdaptationSet contentType="$type" mimeType="$type/webm" codecs="$codec">
                <Representation id="$type" bandwidth="500000"><BaseURL>$type.webm</BaseURL>
                    <SegmentBase indexRange="${file.cues.first}-${file.cues.last}"><Initialization range="0-${init - 1}"/></SegmentBase>
                </Representation>
            </AdaptationSet>
            """
        val manifest = parse("<MPD type=\"static\" mediaPresentationDuration=\"PT5S\"><Period>${set("video", "vp9")}${set("audio", "opus")}</Period></MPD>")
        val presentation = DashHls.presentation(manifest.periods.single())
        val asked = ArrayList<String>()
        val io = DashHlsMediaIo(
            presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default,
            { url -> error("$url was opened whole") }, null, { 0L },
            openRange = { url, offset, length ->
                asked += "${url.substringAfterLast('/')} $offset+$length"
                kotlinx.coroutines.delay(100)
                BytesMediaIo(file.bytes).also { it.seek(offset) }
            },
        )
        val playlists = presentation.tracks.map { track -> async { io.openRelated(track.address)!!.readAll().decodeToString() } }.awaitAll()
        assertEquals(100L, testScheduler.currentTime, "one round trip for all four")
        assertEquals(4, asked.size, "$asked")
        for (name in listOf("video", "audio")) {
            val url = "https://cdn.test/vod/$name.webm"
            assertTrue(playlists.any { "#EXT-X-MAP:URI=\"$url\",BYTERANGE=\"$init@0\"" in it }, "$playlists")
            assertEquals(file.bytes.copyOf(init.toInt()).toList(), io.openRelated(url, 0L, init.toLong())!!.readAll().toList())
        }
        assertEquals(4, asked.size, "the header is not asked for again: $asked")
        // The media is, and a second read of the playlist is not.
        val first = file.clusters.first()
        val _ = io.openRelated("https://cdn.test/vod/video.webm", first.first, first.last - first.first + 1)
        val _ = io.openRelated(presentation.tracks.first().address)
        assertEquals(5, asked.size, "$asked")
    }

    /**
     * The initialization range of a WebM file comes from the manifest, and the player allocated it
     * whole before reading: 1 GiB for `0-1073741823`, and a NegativeArraySizeException for
     * `0-2147483647` (#626). It is refused as a manifest this reader cannot play.
     */
    @Test
    fun aWebmInitializationRangePastTheLimitIsRefusedBeforeAnythingIsRead() = runTest {
        val file = WebmBytes.file(listOf(0, 2000, 4000), blockBytes = 500, durationMillis = 5000.0)
        for (end in listOf(1_073_741_823L, 2_147_483_647L, 9_000_000_000L)) {
            val manifest = parse(
                """
                <MPD type="static" mediaPresentationDuration="PT5S">
                    <Period>
                        <AdaptationSet contentType="video" mimeType="video/webm" codecs="vp9">
                            <Representation id="v" bandwidth="500000"><BaseURL>single.webm</BaseURL>
                                <SegmentBase><Initialization range="0-$end"/></SegmentBase></Representation>
                        </AdaptationSet>
                    </Period>
                </MPD>
                """.trimIndent(),
            )
            val presentation = DashHls.presentation(manifest.periods.single())
            var opened = 0
            val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, {
                opened++
                BytesMediaIo(file.bytes)
            }, null, { 0L })
            val refusal = assertFailsWith<DashUnsupportedException> { io.openRelated(presentation.tracks.single().address) }
            assertTrue("${DashHlsMediaIo.MAX_INDEX_BYTES}" in refusal.message!!, "the refusal names the limit: ${refusal.message}")
            assertEquals(0, opened, "the file was opened for a range that was always going to be refused")
        }
    }

    /** A video set beside a sidecar TTML set and a segmented stpp set; the video's own time starts at [videoOffsetSeconds]. */
    private fun subtitled(videoOffsetSeconds: Int = 0) = parse(
        """
        <MPD type="static" mediaPresentationDuration="PT4S">
            <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                    <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" initialization="v-init.mp4" timescale="1000" duration="2000"
                                     presentationTimeOffset="${videoOffsetSeconds * 1000}"/>
                    <Representation id="v" bandwidth="500000"/>
                </AdaptationSet>
                <AdaptationSet contentType="text" mimeType="application/ttml+xml" lang="de">
                    <Representation id="de" bandwidth="1000"><BaseURL>subs.ttml</BaseURL></Representation>
                </AdaptationSet>
                <AdaptationSet contentType="text" mimeType="application/mp4" codecs="stpp" lang="fr">
                    <SegmentTemplate media="fr-${'$'}Number${'$'}.m4s" initialization="fr-init.mp4" timescale="1000" duration="2000"/>
                    <Representation id="fr" bandwidth="1000"/>
                </AdaptationSet>
            </Period>
        </MPD>
        """.trimIndent(),
    )

    private val ttmlFile = """<tt xmlns="http://www.w3.org/ns/ttml"><body><div>
        <p begin="00:00:00.500" end="00:00:01.500">Erste <span tts:fontStyle="italic" xmlns:tts="http://www.w3.org/ns/ttml#styling">Zeile</span></p>
        <p begin="00:00:02.500" end="00:00:03.000">Zweite</p></div></body></tt>"""

    @Test
    fun ttmlAndMp4SubtitleSetsBecomeRenditions() {
        val period = subtitled().periods.single()
        assertEquals(DashHlsRole.Subtitles, DashHls.roleOf(period.adaptationSets[1]))
        assertEquals(DashHlsRole.Subtitles, DashHls.roleOf(period.adaptationSets[2]))
        val presentation = DashHls.presentation(period)
        val master = presentation.master
        assertEquals(2, master.lines().count { it.startsWith("#EXT-X-MEDIA:TYPE=SUBTITLES") }, master)
        assertTrue("LANGUAGE=\"de\"" in master && "LANGUAGE=\"fr\"" in master, master)
    }

    @Test
    fun aTtmlFileIsServedAsWebVttOnThePicturesTimeline() = runTest {
        for (offset in listOf(0, 10)) {
            val manifest = subtitled(videoOffsetSeconds = offset)
            val presentation = DashHls.presentation(manifest.periods.single())
            val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { url ->
                assertEquals("https://cdn.test/vod/subs.ttml", url)
                BytesMediaIo(ttmlFile.encodeToByteArray())
            }, null, { 0L })
            val track = presentation.tracks.first { it.role == DashHlsRole.Subtitles && it.set.lang == "de" }
            val playlist = io.openRelated(track.address)!!.readAll().decodeToString()
            assertFalse("#EXT-X-MAP" in playlist, "a WebVTT segment has no initialization: $playlist")
            val segment = playlist.lines().single { it.isNotBlank() && !it.startsWith("#") }
            assertTrue(segment.startsWith("https://${DashHls.HOST}/"), "the converted segment is the reader's own: $segment")
            val vtt = io.openRelated(segment)!!.readAll().decodeToString()
            assertEquals(
                "WEBVTT\n\n00:00:${(offset).toString().padStart(2, '0')}.500 --> 00:00:${(offset + 1).toString().padStart(2, '0')}.500\n" +
                    "Erste <i>Zeile</i>\n\n00:00:${(offset + 2).toString().padStart(2, '0')}.500 --> 00:00:${(offset + 3).toString().padStart(2, '0')}.000\nZweite\n\n",
                plainVtt(vtt),
                "the cues are not on the picture's timeline, whose own time starts at $offset s",
            )
        }
    }

    @Test
    fun stppSegmentsAreServedAsWebVtt() = runTest {
        val manifest = subtitled()
        val presentation = DashHls.presentation(manifest.periods.single())
        val init = Mp4Bytes.init(trackId = 1, timescale = 1000, handler = "subt", sampleEntry = "stpp")
        fun doc(text: String, at: Int) = """<tt xmlns="http://www.w3.org/ns/ttml"><body><div><p begin="00:00:0$at.250" end="00:00:0$at.750">$text</p></div></body></tt>"""
        val segments = mapOf(
            "fr-init.mp4" to init,
            "fr-1.m4s" to Mp4Bytes.segment(1, 0, listOf(Mp4Bytes.Sample(2000, doc("un", 0).encodeToByteArray()))),
            "fr-2.m4s" to Mp4Bytes.segment(1, 2000, listOf(Mp4Bytes.Sample(2000, doc("deux", 2).encodeToByteArray()))),
        )
        val asked = mutableListOf<String>()
        val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { url ->
            asked += url.substringAfterLast('/')
            BytesMediaIo(checkNotNull(segments[url.substringAfterLast('/')]) { "no $url" })
        }, null, { 0L })
        val track = presentation.tracks.first { it.role == DashHlsRole.Subtitles && it.set.lang == "fr" }
        val addresses = io.openRelated(track.address)!!.readAll().decodeToString().lines().filter { it.isNotBlank() && !it.startsWith("#") }
        assertEquals(2, addresses.size, "each segment stays a segment")
        val second = io.openRelated(addresses[1])!!.readAll().decodeToString()
        assertEquals("WEBVTT\n\n00:00:02.250 --> 00:00:02.750\ndeux\n\n", plainVtt(second))
        io.openRelated(addresses[0])!!.readAll()
        assertEquals(1, asked.count { it == "fr-init.mp4" }, "the initialization is read once: $asked")
    }

    private val live = """
        <MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" minimumUpdatePeriod="PT2S" timeShiftBufferDepth="PT10S">
            <Period start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4">
                    <SegmentTemplate media="v-${'$'}Number${'$'}.m4s" initialization="v-init.mp4" startNumber="100" timescale="1000" duration="2000"/>
                    <Representation id="v" bandwidth="800000"/>
                </AdaptationSet>
            </Period>
        </MPD>
    """.trimIndent()

    @Test
    fun aLiveTemplateListsTheSegmentsAvailableNow() {
        val manifest = parse(live)
        val period = manifest.periods.single()
        val rep = period.adaptationSets.single().representations.single()
        // At 61 s the newest whole segment ends at 60 s, and the buffer reaches back 10 s.
        val plan = assertNotNull(DashManifestParser.timedPlan(manifest, period, rep, DashUrlPolicy.Default, 61_000_000L))
        assertEquals((125L..129L).toList(), plan.segments.map { it.number })
        assertEquals(60_000_000L, plan.segments.last().let { it.startMicros + it.durationMicros })
        val playlist = DashHls.mediaPlaylist(plan, live = true)
        assertTrue("#EXT-X-MEDIA-SEQUENCE:125" in playlist, playlist)
        assertFalse("#EXT-X-ENDLIST" in playlist, "a live playlist has no end")
        assertFalse("#EXT-X-PLAYLIST-TYPE" in playlist)
        // Before the first segment has ended, nothing is available yet.
        assertTrue(DashManifestParser.timedPlan(manifest, period, rep, DashUrlPolicy.Default, 1_000_000L)!!.segments.isEmpty())
    }

    /** A manifest's suggested delay behind the live edge reaches FFmpeg as the playlist's start point (#627). */
    @Test
    fun aLivePlaylistStartsAsFarBehindTheEdgeAsTheManifestSuggests() {
        val manifest = parse(live.replace("<MPD ", "<MPD suggestedPresentationDelay=\"PT20S\" "))
        assertEquals(20_000_000L, manifest.suggestedPresentationDelayMicros)
        val period = manifest.periods.single()
        val rep = period.adaptationSets.single().representations.single()
        val plan = assertNotNull(DashManifestParser.timedPlan(manifest, period, rep, DashUrlPolicy.Default, 61_000_000L))
        val playlist = DashHls.mediaPlaylist(plan, live = true, startBehindLiveMicros = manifest.suggestedPresentationDelayMicros)
        assertTrue("#EXT-X-START:TIME-OFFSET=-20.000000\n" in playlist, playlist)
        // None without a suggestion, and none in a playlist that has ended or never was live.
        assertFalse("EXT-X-START" in DashHls.mediaPlaylist(plan, live = true))
        assertFalse("EXT-X-START" in DashHls.mediaPlaylist(plan, live = true, ended = true, startBehindLiveMicros = 20_000_000L))
        assertFalse("EXT-X-START" in DashHls.mediaPlaylist(plan, live = false, startBehindLiveMicros = 20_000_000L))
    }

    @Test
    fun aLivePlaylistDatesEachSegmentFromTheAvailabilityStart() = runTest {
        // 2026-10-07T21:00:00Z, and a Period that starts ten seconds after it.
        val start = 1_791_406_800_000_000L
        val manifest = parse(live.replace("1970-01-01T00:00:00Z", "2026-10-07T21:00:00Z").replace("<Period start=\"PT0S\">", "<Period start=\"PT10S\">"))
        val presentation = DashHls.presentation(manifest.periods.single(), live = true)
        val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { BytesMediaIo(ByteArray(0)) }, null, { start + 71_000_000L })
        val playlist = io.openRelated(presentation.tracks.single().address)!!.readAll().decodeToString()
        // 61 s into the Period, segments 125 to 129 start at 50 to 58 s of it, 60 to 68 s after the start (#444).
        val dates = Regex("#EXT-X-PROGRAM-DATE-TIME:(.*)").findAll(playlist).map { it.groupValues[1] }.toList()
        assertEquals((0..8 step 2).map { "2026-10-07T21:01:0$it.000Z" }, dates, playlist)
        assertTrue(playlist.indexOf("#EXT-X-PROGRAM-DATE-TIME") < playlist.indexOf("v-125.m4s"), "a date comes before its segment")
    }

    @Test
    fun aManifestWithoutAnAvailabilityStartDatesNothing() = runTest {
        val manifest = parse(separateSets)
        val presentation = DashHls.presentation(manifest.periods.single())
        val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { BytesMediaIo(ByteArray(0)) }, null, { 0L })
        val playlist = io.openRelated(presentation.tracks.first().address)!!.readAll().decodeToString()
        assertFalse("#EXT-X-PROGRAM-DATE-TIME" in playlist, playlist)
    }

    @Test
    fun aRecordingThatStatesItsAvailabilityStartIsDatedToo() = runTest {
        // A finished presentation that keeps the live one's clock, as a recording of a broadcast does.
        val manifest = parse(separateSets.replace("<MPD type=\"static\"", "<MPD type=\"static\" availabilityStartTime=\"2026-10-07T21:00:00Z\""))
        val presentation = DashHls.presentation(manifest.periods.single())
        val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { BytesMediaIo(ByteArray(0)) }, null, { 0L })
        val playlist = io.openRelated(presentation.tracks.first().address)!!.readAll().decodeToString()
        val dates = Regex("#EXT-X-PROGRAM-DATE-TIME:(.*)").findAll(playlist).map { it.groupValues[1] }.toList()
        assertEquals(listOf("2026-10-07T21:00:00.000Z", "2026-10-07T21:00:04.000Z", "2026-10-07T21:00:08.000Z"), dates, playlist)
    }

    @Test
    fun aDateIsWrittenAsTheManifestReaderReadsIt() {
        for (written in listOf("1970-01-01T00:00:00.000Z", "2026-10-07T21:34:05.123Z", "2000-02-29T23:59:59.999Z", "1969-12-31T23:59:59.500Z")) {
            assertEquals(written, DashHls.dateTime(DashManifestParser.parseDateTimeMicros(written)))
        }
    }

    @Test
    fun aLiveTimelineThatRepeatsToTheEdgeStopsThere() {
        val manifest = parse(
            """
            <MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z" timeShiftBufferDepth="PT6S">
                <Period start="PT0S">
                    <AdaptationSet contentType="audio" mimeType="audio/mp4">
                        <SegmentTemplate media="a-${'$'}Time${'$'}.m4s" timescale="1000" presentationTimeOffset="5000">
                            <SegmentTimeline><S t="5000" d="2000" r="-1"/></SegmentTimeline>
                        </SegmentTemplate>
                        <Representation id="a" bandwidth="64000"/>
                    </AdaptationSet>
                </Period>
            </MPD>
            """.trimIndent(),
        )
        val period = manifest.periods.single()
        val plan = assertNotNull(
            DashManifestParser.timedPlan(manifest, period, period.adaptationSets[0].representations[0], DashUrlPolicy.Default, 3_600_000_000L),
        )
        // An hour in, the 6 s buffer holds three 2 s segments, the last ending at the edge.
        assertEquals(3, plan.segments.size, plan.segments.map { it.url }.toString())
        assertEquals(3_600_000_000L, plan.segments.last().let { it.startMicros + it.durationMicros })
        assertEquals("https://cdn.test/vod/a-3603000.m4s", plan.segments.last().url, "the time counts from the offset")
    }

    @Test
    fun theReaderAnswersItsPlaylistsAndRefusesWhatThePolicyRefuses() = runTest {
        val manifest = parse(separateSets, policy = DashUrlPolicy.SameOrigin)
        val presentation = DashHls.presentation(manifest.periods.single())
        val opened = mutableListOf<String>()
        val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.SameOrigin, { url ->
            opened += url
            BytesMediaIo(ByteArray(10))
        }, null, { 0L })
        assertEquals(DashHlsMediaIo.HLS_MEDIA_TYPE, io.contentType)
        assertEquals(presentation.master, io.readAll().decodeToString())
        val video = presentation.tracks.first()
        val playlist = assertNotNull(io.openRelated(video.address)).readAll().decodeToString()
        assertTrue(playlist.startsWith("#EXTM3U"), playlist)
        assertNotNull(io.openRelated("https://cdn.test/vod/v-hi-1.m4s"))
        assertEquals(listOf("https://cdn.test/vod/v-hi-1.m4s"), opened)
        assertNull(io.openRelated("https://${DashHls.HOST}/nothing.m3u8"), "an unknown stand-in address opens nothing")
        assertFailsWith<DashUrlRefusedException> { io.openRelated("https://elsewhere.test/x.m4s") }
        assertEquals(1, opened.size, "a refused address is never requested")
    }

    @Test
    fun aLivePlaylistKeepsItsSequenceWhenARefreshedManifestRenumbers() = runTest {
        var now = 61_000_000L
        val first = parse(live)
        // The refreshed manifest counts from 1 for the same segments, as a packager may.
        val renumbered = parse(live.replace("startNumber=\"100\"", "startNumber=\"1\""))
        val presentation = DashHls.presentation(first.periods.single(), live = true)
        val io = DashHlsMediaIo(presentation, first, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { BytesMediaIo(ByteArray(0)) }, { renumbered }, { now })
        val address = presentation.tracks.single().address
        val before = io.openRelated(address)!!.readAll().decodeToString()
        assertTrue("#EXT-X-MEDIA-SEQUENCE:125" in before, before)
        now += 4_000_000L
        val after = io.openRelated(address)!!.readAll().decodeToString()
        assertTrue("v-31.m4s" in after, "the refreshed manifest's addresses are used: $after")
        // Two segments later the window starts two further on, whatever the manifest calls it.
        assertTrue("#EXT-X-MEDIA-SEQUENCE:127" in after, after)
    }

    @Test
    fun aSegmentIndexNamesTheSegmentsOfASingleFile() = runTest {
        val file = isoFile(listOf(1000L to 2_000L, 1500L to 2_000L, 700L to 1_000L))
        val manifest = parse(
            """
            <MPD type="static" mediaPresentationDuration="PT5S">
                <Period>
                    <AdaptationSet contentType="video" mimeType="video/mp4">
                        <Representation id="v" bandwidth="500000">
                            <BaseURL>single.mp4</BaseURL>
                            <SegmentBase/>
                        </Representation>
                    </AdaptationSet>
                </Period>
            </MPD>
            """.trimIndent(),
        )
        val presentation = DashHls.presentation(manifest.periods.single())
        val io = DashHlsMediaIo(presentation, manifest, "https://cdn.test/vod/movie.mpd", DashUrlPolicy.Default, { url ->
            assertEquals("https://cdn.test/vod/single.mp4", url)
            BytesMediaIo(file.bytes)
        }, null, { 0L })
        val playlist = io.openRelated(presentation.tracks.single().address)!!.readAll().decodeToString()
        assertTrue("#EXT-X-MAP:URI=\"https://cdn.test/vod/single.mp4\",BYTERANGE=\"${file.indexAt}@0\"" in playlist, playlist)
        val anchor = file.indexAt + file.indexSize
        assertEquals(
            listOf("#EXT-X-BYTERANGE:1000@$anchor", "#EXT-X-BYTERANGE:1500@${anchor + 1000}", "#EXT-X-BYTERANGE:700@${anchor + 2500}"),
            playlist.lines().filter { it.startsWith("#EXT-X-BYTERANGE") },
        )
        assertEquals(listOf("#EXTINF:2.000000,", "#EXTINF:2.000000,", "#EXTINF:1.000000,"), playlist.lines().filter { it.startsWith("#EXTINF") })
    }

    @Test
    fun aSegmentIndexThatPointsAtIndexesIsRefused() {
        val box = sidx(listOf(100L to 1000L), hierarchical = true)
        assertFailsWith<DashUnsupportedException> { SegmentIndex.parse(box, 0) }
    }

    /** An ISO file of an `ftyp`, a `moov` and a `sidx` box with [references] of (bytes, milliseconds), then the media. */
    private class IsoFile(val bytes: ByteArray, val indexAt: Long, val indexSize: Long)

    private fun isoFile(references: List<Pair<Long, Long>>): IsoFile {
        val ftyp = box("ftyp", ByteArray(8))
        val moov = box("moov", ByteArray(40))
        val index = sidx(references)
        val media = ByteArray(references.sumOf { it.first }.toInt())
        return IsoFile(ftyp + moov + index + media, (ftyp.size + moov.size).toLong(), index.size.toLong())
    }

    private fun sidx(references: List<Pair<Long, Long>>, hierarchical: Boolean = false): ByteArray {
        val body = ArrayList<Byte>()
        fun u32(value: Long) = repeat(4) { body += (value ushr (24 - 8 * it)).toByte() }
        fun u16(value: Int) = repeat(2) { body += (value ushr (8 - 8 * it)).toByte() }
        u32(0) // version 0, no flags
        u32(1) // reference_ID
        u32(1000) // timescale: milliseconds
        u32(0) // earliest_presentation_time
        u32(0) // first_offset
        u16(0) // reserved
        u16(references.size)
        for ((size, duration) in references) {
            u32(size or if (hierarchical) 0x8000_0000L else 0L)
            u32(duration)
            u32(0x9000_0000L) // starts with SAP type 1
        }
        return box("sidx", body.toByteArray())
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) +
            type.encodeToByteArray() + payload
    }

    private suspend fun MediaIo.readAll(): ByteArray {
        val out = ArrayList<Byte>()
        val buffer = ByteArray(4096)
        while (true) {
            val count = read(buffer, 0, buffer.size)
            if (count < 0) break
            for (i in 0 until count) out += buffer[i]
        }
        return out.toByteArray()
    }

    /** Bytes in memory, seekable, as a segment reader serves them. */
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
