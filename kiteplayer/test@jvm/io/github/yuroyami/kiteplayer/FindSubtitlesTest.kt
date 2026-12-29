package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Subtitles found by the film itself (#1633). */
class FindSubtitlesTest {
    private val media = File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia")
    private val folder: File = Files.createTempDirectory("kite-find").toFile()

    @AfterTest
    fun clean() {
        val _ = folder.deleteRecursively()
    }

    private fun film(): File {
        val source = File(media, "film-tagged.mp4")
        return source.copyTo(File(folder, "Show.S02E05.mp4"), overwrite = true)
    }

    /** The published description of the hash, written a second time. */
    private fun hashOf(file: File): String {
        val bytes = file.readBytes()
        var sum = bytes.size.toLong()
        for (from in listOf(0, bytes.size - 65_536)) {
            val words = ByteBuffer.wrap(bytes, from, 65_536).order(ByteOrder.LITTLE_ENDIAN).asLongBuffer()
            while (words.hasRemaining()) sum += words.get()
        }
        return "%016x".format(sum)
    }

    @Test
    fun oneOfThreeChoicesShowsInTheRunningFilm(): Unit = runBlocking {
        val film = film()
        val found = listOf("en" to "First", "de" to "Zweite", "fr" to "Troisieme").map { (language, line) ->
            val text = "1\n00:00:00,000 --> 00:00:30,000\n$line\n"
            SubtitleChoice(SubtitleSource("https://site.test/$language.srt", title = line, language = language, io = MediaIo.ofBytes(text.encodeToByteArray())), matchesFile = language == "de")
        }
        var asked: SubtitleQuery? = null
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()))).use { player ->
            player.open(MediaItem(film.path))
            player.play()
            val choices = player.findSubtitles({ query -> found.also { asked = query } }, languages = listOf("de", "en"))
            assertEquals(3, choices.size)
            val track = player.addExternalSubtitle(choices.first { it.matchesFile }.source)
            withTimeout(20.seconds) {
                val shown = player.subtitleCues.first { cues -> cues.any { it is SubtitleCue.Text && it.plainText == "Zweite" } }
                assertTrue(shown.isNotEmpty())
            }
            assertEquals(track, player.state.value.tracks.selectedSubtitle)
        }
        assertEquals(SubtitleQuery(MediaFingerprint(hashOf(film), film.length()), "The film", 2, 5, listOf("de", "en")), asked)
    }

    @Test
    fun theSameFilmHasTheSameHashFromAServerAndFromAReaderOfTheApp(): Unit = runBlocking {
        val film = film()
        val right = MediaFingerprint(hashOf(film), film.length())
        KitePlayer().use { player ->
            assertEquals(right, player.fingerprint(MediaItem(film.path)))
            assertEquals(right, player.fingerprint(MediaItem("app:film", io = MediaIo.ofBytes(film.readBytes()))))
            FixtureServer(folder).use { server ->
                assertEquals(right, player.fingerprint(MediaItem("${server.root}/${film.name}")))
                val gone = MediaItem("${server.root}/none.mp4")
                assertFailsWith<PlaybackException> { player.fingerprint(gone) }
                assertFailsWith<PlaybackException> { player.inspect(gone) }
            }
            FixtureServer(media).use { server ->
                assertNull(player.fingerprint(MediaItem("${server.root}/hls/ts.m3u8")))
            }
            assertFailsWith<IllegalStateException> { player.fingerprint() }
        }
    }
}
