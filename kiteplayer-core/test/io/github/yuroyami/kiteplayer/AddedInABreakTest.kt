package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.SourceEdition
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Files that come to an item while something else has its place: an interstitial, or a change of edition (#1637). */
class AddedInABreakTest {

    private val text = "1\n00:00:01,000 --> 00:00:59,000\nHello\n\n".encodeToByteArray()
    private val film = (0 until 200).map { SubtitleCue.Text(it * 300_000L, it * 300_000L + 250_000L, listOf(StyledSpan("film $it"))) }

    private fun file(name: String) = SubtitleSource("memory://$name.srt", io = MediaIo.ofBytes(text))
    private fun edition(uid: Long, first: Boolean) = SourceEdition(uid, "e$uid", first, false, false, emptyList(), null)
    private fun KitePlayer.showing(): List<String> = subtitleCues.value.map { (it as SubtitleCue.Text).plainText }

    private suspend fun TestScope.inTheBreak(film: MediaItem, config: PlayerConfig = PlayerConfig()): Pair<CoreHarness, KitePlayer> {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000), config = config)
        harness.backend.scriptFor = { item -> MediaScript(durationUs = if (item.uri.endsWith("ad")) 5_000_000 else 20_000_000) }
        val player = KitePlayer(harness.core)
        harness.core.attachRenderer(checkNotNull(harness.renderer))
        player.openQueue(listOf(film.copy(interstitials = listOf(Interstitial(at = 2.seconds, assets = listOf(MediaItem("scripted://ad")))))))
        player.play()
        harness.run(3.seconds)
        assertNotNull(player.interstitial.value, "no break plays")
        return harness to player
    }

    private suspend fun CoreHarness.runUntil(limit: Duration, done: () -> Boolean): Boolean {
        repeat((limit.inWholeMilliseconds / 10).toInt()) {
            if (done()) return true
            run(10.milliseconds)
        }
        return done()
    }

    private suspend fun CoreHarness.endBreak(player: KitePlayer) {
        repeat(400) { if (player.interstitial.value != null) run(50.milliseconds) }
        run(1.seconds)
        assertEquals(null, player.interstitial.value)
    }

    @Test
    fun anAudioFileAddedInTheBreakPlaysWhenTheFilmReturns() = runTest {
        val (harness, player) = inTheBreak(MediaItem("scripted://film"))
        val adding = async { player.addExternalAudio(AudioSource("scripted://sound")) }
        harness.run(500.milliseconds)
        val added = adding.await()
        harness.endBreak(player)
        assertEquals(added, player.state.value.tracks.selectedAudio, "${player.state.value.tracks.audio}")
        assertEquals(listOf("scripted://sound"), player.state.value.media?.externalAudio?.map { it.uri })
        harness.close()
    }

    @Test
    fun aListedFileThatArrivesInTheBreakHasItsLines() = runTest {
        val gate = CompletableDeferred<Unit>()
        val late = SubtitleSource("memory://late.srt", io = MediaIoFactory { gate.await(); MediaIo.ofBytes(text).open() })
        val (harness, player) = inTheBreak(MediaItem("scripted://film", externalSubtitles = listOf(late)))
        gate.complete(Unit)
        harness.endBreak(player)
        val row = player.state.value.tracks.subtitles.single { it.id.value < 0 }.id
        val _ = player.selectTrack(TrackKind.Subtitle, row)
        harness.run(500.milliseconds)
        assertEquals(listOf("Hello"), player.showing())
        harness.close()
    }

    @Test
    fun aSubtitleAddedInTheBreakIsAskedWithTheHeadersOfTheLookup() = runTest {
        val asked = mutableListOf<Map<String, String>>()
        val reads = object : MediaIoResolver {
            override suspend fun resolve(uri: String): MediaIo? = null
            override suspend fun resolve(uri: String, headers: Map<String, String>): MediaIo? {
                if (!uri.endsWith(".srt")) return null
                asked += headers
                return MediaIo.ofBytes(text).open()
            }
        }
        val headers = mapOf("Authorization" to "Bearer x")
        val lookup = MediaItemResolver { item -> if (item.uri.endsWith("ad")) item else item.copy(uri = "https://cdn.test/film.mkv", headers = headers) }
        val config = PlayerConfig(itemResolver = lookup, network = NetworkConfig(ioResolver = reads))
        val (harness, player) = inTheBreak(MediaItem("page://film"), config)
        val _ = player.addExternalSubtitle(SubtitleSource("https://cdn.test/film.en.srt"))
        assertEquals(listOf(headers), asked)
        harness.close()
    }

    @Test
    fun anAddOrASelectionBesideAnEditionChangeKeepsItsAnswer() = runTest {
        for (kind in listOf("own", "select", "file")) for (editionFirst in listOf(true, false)) {
            val script = MediaScript(durationUs = 60_000_000, subtitleCues = film, editions = listOf(edition(1, true), edition(2, false)))
            val harness = CoreHarness(this, script = script)
            val player = KitePlayer(harness.core)
            harness.core.attachRenderer(checkNotNull(harness.renderer))
            player.openQueue(listOf(MediaItem("scripted://one", externalSubtitles = listOf(file("listed")))))
            player.play()
            harness.run(2.seconds)
            val listed = player.state.value.tracks.subtitles.first { it.id.value < 0 }.id
            suspend fun act(): TrackId = when (kind) {
                "file" -> player.addExternalSubtitle(file("added"))
                "own" -> player.addSubtitleTrack("Mine").id
                else -> listed.also { assertTrue(player.selectTrack(TrackKind.Subtitle, it) is TrackChange.Applied, "$kind $editionFirst") }
            }
            val edits = if (editionFirst) async { player.selectEdition(1) } else null
            val acts = async { act() }
            val editsAfter = if (editionFirst) null else async { player.selectEdition(1) }
            harness.run(3.seconds)
            val _ = edits?.await()
            val _ = editsAfter?.await()
            assertEquals(acts.await(), player.state.value.tracks.selectedSubtitle, "$kind, edition first $editionFirst")
            harness.close()
        }
    }

    @Test
    fun theFilmsOwnSoundComesBackWhenTheAddedFileCannotBeOpenedAgain() = runTest {
        val (harness, player) = inTheBreak(MediaItem("scripted://film"))
        var opens = 0
        harness.backend.openFailureFor = { item -> if (item.uri.endsWith("sound") && ++opens > 1) IllegalStateException("used once") else null }
        val adding = async { player.addExternalAudio(AudioSource("scripted://sound")) }
        harness.run(500.milliseconds)
        val _ = adding.await()
        harness.endBreak(player)
        val tracks = player.state.value.tracks
        assertEquals(tracks.audio.first().id, tracks.selectedAudio)
        harness.close()
    }

    @Test
    fun theAddedFilePlaysWhereverTheLookupPutsIt() = runTest {
        val own = AudioSource("scripted://own", title = "own")
        for (first in listOf(true, false)) {
            val lookup = MediaItemResolver { item ->
                if (item.uri.endsWith("ad")) item else item.copy(uri = "scripted://film", externalAudio = if (first) listOf(own) + item.externalAudio else item.externalAudio + own)
            }
            val (harness, player) = inTheBreak(MediaItem("page://film"), PlayerConfig(itemResolver = lookup))
            val adding = async { player.addExternalAudio(AudioSource("scripted://sound", title = "sound")) }
            harness.run(500.milliseconds)
            val _ = adding.await()
            harness.endBreak(player)
            val tracks = player.state.value.tracks
            assertEquals("sound", tracks.audio.single { it.id == tracks.selectedAudio }.title, "own first $first: ${tracks.audio}")
            harness.close()
        }
    }

    /** A sound chosen in the last moment before the break is the film's, whichever way the break begins. */
    @Test
    fun aSoundAddedJustBeforeTheBreakPlaysWhenTheFilmReturns() = runTest {
        for (gapless in listOf(true, false)) for (early in listOf(20, 60, 120, 200)) {
            val config = PlayerConfig(queue = QueueConfig(gapless = gapless))
            val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000), config = config)
            harness.backend.scriptFor = { item -> MediaScript(durationUs = if (item.uri.endsWith("ad")) 3_000_000 else 20_000_000) }
            val player = KitePlayer(harness.core)
            harness.core.attachRenderer(checkNotNull(harness.renderer))
            player.openQueue(listOf(MediaItem("scripted://film", interstitials = listOf(Interstitial(at = 2.seconds, assets = listOf(MediaItem("scripted://ad")))))))
            player.play()
            val _ = harness.runUntil(5.seconds) { player.position() >= 2.seconds - early.milliseconds }
            val adding = async { runCatching { player.addExternalAudio(AudioSource("scripted://sound")) } }
            val what = "gapless $gapless, $early ms early"
            assertTrue(harness.runUntil(5.seconds) { player.interstitial.value != null }, "no break plays, $what")
            harness.endBreak(player)
            assertEquals(adding.await().getOrThrow(), player.state.value.tracks.selectedAudio, what)
            harness.close()
        }
    }

    @Test
    fun whoeverWaitsForTheLinesOfAFileHearsOfItInTheBreak() = runTest {
        val gate = CompletableDeferred<Unit>()
        val late = SubtitleSource("memory://late.srt", io = MediaIoFactory { gate.await(); MediaIo.ofBytes(text).open() })
        val harness = CoreHarness(this, script = MediaScript(durationUs = 20_000_000))
        harness.backend.scriptFor = { item -> MediaScript(durationUs = if (item.uri.endsWith("ad")) 5_000_000 else 20_000_000) }
        val player = KitePlayer(harness.core)
        harness.core.attachRenderer(checkNotNull(harness.renderer))
        player.openQueue(listOf(MediaItem("scripted://film", externalSubtitles = listOf(late), interstitials = listOf(Interstitial(at = 2.seconds, assets = listOf(MediaItem("scripted://ad")))))))
        player.play()
        harness.run(1.seconds)
        val reading = async { player.readSubtitleLines(player.state.value.tracks.subtitles.single { it.id.value < 0 }.id) }
        harness.run(2.seconds)
        assertNotNull(player.interstitial.value)
        gate.complete(Unit)
        harness.run(500.milliseconds)
        assertTrue(reading.isCompleted, "the lines came in the break")
        assertEquals(1, reading.await().lines.size)
        harness.close()
    }

    /** The film never comes back, so nothing is read for it any more and its waiting callers are answered. */
    @Test
    fun aStopWhileTheFilmReturnsEndsTheReadsOfItsFiles() = runTest {
        for (network in listOf(false, true)) {
            var ended = false
            val never = SubtitleSource("memory://never.srt", io = MediaIoFactory { try { awaitCancellation() } finally { ended = true } })
            val config = PlayerConfig(queue = QueueConfig(gapless = false), network = NetworkConfig(autoResolve = false, recovery = if (network) NetworkRecovery(60.seconds, null) else null))
            val (harness, player) = inTheBreak(MediaItem("https://cdn.test/film", externalSubtitles = listOf(never)), config)
            // The table of the asset does not list it, and the film's is kept.
            val held = CompletableDeferred<Unit>()
            if (network) harness.backend.openFailureFor = { IllegalStateException("no route to host") } else harness.backend.openGateFor = { held }
            harness.run(6.seconds)
            assertEquals(false, ended)
            player.stop()
            harness.run(1.seconds)
            assertTrue(ended, "the read goes on after the stop, network $network")
            held.complete(Unit)
            harness.close()
        }
    }

    @Test
    fun aViewersNewerSubtitleOutlivesAnAddThatWasLeft() = runTest {
        for (between in 0..12) for (chosen in 0..12 step 3) {
            val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, subtitleCues = film))
            val player = KitePlayer(harness.core)
            harness.core.attachRenderer(checkNotNull(harness.renderer))
            player.openQueue(listOf(MediaItem("scripted://one", externalSubtitles = listOf(file("a"), file("b")))))
            player.play()
            harness.run(1.seconds)
            val (a, b) = player.state.value.tracks.subtitles.filter { it.id.value < 0 }.map { it.id }
            val _ = async { player.selectTrack(TrackKind.Subtitle, b) }.also { harness.run(300.milliseconds) }.await()
            val adding = launch { val _ = player.addSubtitleTrack("Mine") }
            repeat(between) { yield() }
            adding.cancel()
            repeat(chosen) { yield() }
            val picked = async { player.selectTrack(TrackKind.Subtitle, a) }
            harness.run(1.seconds)
            if (picked.await() is TrackChange.Applied) assertEquals(a, player.state.value.tracks.selectedSubtitle, "left after $between, chosen after $chosen")
            harness.close()
        }
    }

    @Test
    fun aFileChosenDuringASeekTakesThePlaceOfTheFilmsOwnSubtitle() = runTest {
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000, subtitleCues = film))
        val player = KitePlayer(harness.core)
        harness.core.attachRenderer(checkNotNull(harness.renderer))
        player.openQueue(listOf(MediaItem("scripted://one", externalSubtitles = listOf(file("a")))))
        player.play()
        harness.run(1.seconds)
        val rows = player.state.value.tracks.subtitles
        val _ = async { player.selectTrack(TrackKind.Subtitle, null) }.also { harness.run(300.milliseconds) }.await()
        player.requestSeek(30.seconds)
        val own = async { player.selectTrack(TrackKind.Subtitle, rows.first { it.id.value >= 0 }.id) }
        val external = rows.first { it.id.value < 0 }.id
        val added = async { player.selectTrack(TrackKind.Subtitle, external) }
        harness.run(2.seconds)
        assertTrue(own.await() is TrackChange.Superseded, "${own.await()}")
        assertTrue(added.await() is TrackChange.Applied)
        assertEquals(external, player.state.value.tracks.selectedSubtitle)
        harness.close()
    }
}
