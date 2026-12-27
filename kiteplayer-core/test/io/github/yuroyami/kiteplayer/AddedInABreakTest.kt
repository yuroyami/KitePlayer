package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.spi.SourceEdition
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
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
}
