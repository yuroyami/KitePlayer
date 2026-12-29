package io.github.yuroyami.kiteplayer

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** A film whose manifest names an address for its ad (#1584), played by the whole player from a local server. */
class DashAdSlotTest {
    private fun period(attributes: String, name: String, first: Int = 1) = """<Period $attributes>
        <AdaptationSet contentType="video" mimeType="video/mp4"><Representation id="0" codecs="avc1.42c01e" bandwidth="300000" width="320" height="180">
        <SegmentTemplate timescale="1000000" duration="2000000" startNumber="$first" presentationTimeOffset="${(first - 1) * 2_000_000}" media="$name-0-${'$'}Number${'$'}.m4s" initialization="$name-0-init.m4s"/>
        </Representation></AdaptationSet>
        <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en"><Representation id="1" codecs="mp4a.40.2" bandwidth="96000" audioSamplingRate="48000">
        <SegmentTemplate timescale="1000000" duration="2000000" startNumber="$first" presentationTimeOffset="${(first - 1) * 2_000_000}" media="$name-1-${'$'}Number${'$'}.m4s" initialization="$name-1-init.m4s"/>
        </Representation></AdaptationSet></Period>"""

    /** Six seconds of film, a slot of four, and six more seconds. */
    private fun film(actuate: String) = """<MPD type="static" mediaPresentationDuration="PT16S" minBufferTime="PT2S" xmlns:xlink="http://www.w3.org/1999/xlink">
        ${period("""start="PT0S" duration="PT6S"""", "period-a")}
        <Period start="PT6S" duration="PT4S" xlink:href="slot.xml" xlink:actuate="$actuate"/>
        ${period("""start="PT10S" duration="PT6S"""", "period-a", first = 4)}</MPD>"""

    private class Seen(val player: KitePlayer, val server: FixtureServer, val positions: List<Duration>, val askedAt: List<Duration>) {
        val slots get() = server.asked.count { it == "slot.xml" }
        fun skipped() = player.warningHistory().map { it.warning }.filter { it is PlaybackWarning.StreamRunSkipped || it is PlaybackWarning.SegmentSkipped }
        fun adPictures() = server.asked.count { it.startsWith("period-b-0-") && "init" !in it }
    }

    /** Plays the whole film, whose slot [answer] gives, and then runs [check]. */
    private fun plays(name: String, actuate: String, answer: () -> String?, check: suspend (Seen) -> Unit): Unit = runBlocking {
        val media = requireTestMedia(
            sequenceOf(System.getenv("KITEPLAYER_TESTMEDIA")?.let { File(it, "dash") }, File("testmedia/dash"), File("../testmedia/dash"))
                .filterNotNull().firstOrNull { File(it, "period-b-0-1.m4s").isFile },
            "testmedia/dash has no period-b; run scripts/testmedia.sh",
        )
        val positions = CopyOnWriteArrayList<Duration>()
        val askedAt = CopyOnWriteArrayList<Duration>()
        var player: KitePlayer? = null
        FixtureServer(media) { path ->
            when (path) {
                "$name.mpd" -> film(actuate).encodeToByteArray()
                "slot.xml" -> {
                    askedAt += player?.position() ?: Duration.ZERO
                    answer()?.encodeToByteArray()
                }
                else -> null
            }
        }.use { server ->
            CapturingOutput().use { output ->
                val playing = KitePlayer.create(
                    PlayerConfig(
                        backends = Backends(ObservedBackend(), output), hardwareDecode = HwdecPolicy.Off, progressInterval = 20.milliseconds,
                        queue = QueueConfig(preloadNext = 2.seconds),
                    ),
                )
                player = playing
                val watching = CoroutineScope(Dispatchers.Default)
                try {
                    watching.launch { playing.progress.collect { positions += it.position } }
                    playing.open(MediaItem("${server.root}/$name.mpd"))
                    playing.play()
                    withTimeout(60.seconds) { playing.state.first { it.status == PlaybackStatus.Ended || it.error != null } }
                    assertEquals(PlaybackStatus.Ended, playing.state.value.status, "${playing.state.value.error}")
                    withTimeout(20.seconds) { check(Seen(playing, server, positions, askedAt)) }
                } finally {
                    watching.cancel()
                    withTimeout(10.seconds) { playing.closeAndAwait() }
                }
            }
        }
    }

    private fun assertRunsOn(positions: List<Duration>, except: ClosedRange<Duration>? = null) {
        for ((one, next) in positions.zipWithNext()) {
            if (except != null && one in except) continue
            assertTrue(next - one in (-100).milliseconds..700.milliseconds, "the position went from $one to $next")
        }
    }

    @Test
    fun anAdOfTheManifestPlaysOnOneTimeline() = plays("onload", "onLoad", { period("""duration="PT2S"""", "period-b") + period("""duration="PT4S"""", "period-b", first = 2) }) { seen ->
        // The ad is two seconds longer than its slot.
        assertEquals(18.0, assertNotNull(seen.player.state.value.duration).inWholeMilliseconds / 1000.0, 0.3)
        assertRunsOn(seen.positions)
        assertTrue(seen.adPictures() >= 3, "${seen.server.asked}")
        assertEquals(1, seen.slots)
        assertEquals(emptyList(), seen.skipped())
    }

    @Test
    fun anAdOnRequestIsAskedForShortlyBeforeItPlays() = plays("onrequest", "onRequest", { period("""duration="PT4S"""", "period-b") }) { seen ->
        assertEquals(16.0, assertNotNull(seen.player.state.value.duration).inWholeMilliseconds / 1000.0, 0.3)
        assertTrue(seen.askedAt.single() in 3.seconds..6.seconds, "asked at ${seen.askedAt}")
        assertRunsOn(seen.positions)
        assertTrue(seen.adPictures() >= 2, "${seen.server.asked}")
        assertEquals(emptyList(), seen.skipped())
        // Going back into the ad plays the same one.
        seen.player.seek(7.seconds)
        assertEquals(1, seen.slots)
    }

    @Test
    fun anAdOnRequestThatFailsOrComesLateIsLeftOut() {
        val answers = mapOf<String, () -> String?>("missing" to { null }, "empty" to { "" }, "late" to { Thread.sleep(4_000); period("""duration="PT4S"""", "period-b") })
        for ((name, answer) in answers) plays(name, "onRequest", answer) { seen ->
            assertEquals(0, seen.adPictures(), name)
            assertEquals(1, seen.skipped().size, name)
            assertTrue(seen.positions.none { it in 7.seconds..9_500.milliseconds }, "$name: the slot was played as silence")
            assertTrue(seen.positions.last() > 15.seconds, name)
            assertRunsOn(seen.positions, except = 5.seconds..7.seconds)
        }
    }

    @Test
    fun anAdOnRequestThatIsShorterThanItsSlotGoesStraightOn() = plays("shorter", "onRequest", { period("""duration="PT2S"""", "period-b") }) { seen ->
        assertTrue(seen.adPictures() in 1..2, "${seen.server.asked}")
        assertTrue(seen.positions.last() > 15.seconds)
        assertEquals(emptyList(), seen.skipped())
    }
}
