package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.PlayerConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * An MPEG-TS playlist of three parts of 6 s, as a film with an advertisement in it. The clock of each
 * part starts at the same time, and `EXT-X-DISCONTINUITY` stands between them (#1143).
 */
class PartsOfATsPlaylistTest {

    @Test
    fun theThreePartsPlayAsOneFilm() = playing { player, screen ->
        val positions = ArrayList<Duration>()
        val since = TimeSource.Monotonic.markNow()
        while (player.state.value.status !in ENDS && since.elapsedNow() < 40.seconds) {
            if (player.state.value.status == PlaybackStatus.Playing) positions += player.position()
            delay(20)
        }
        assertEquals(PlaybackStatus.Ended, player.state.value.status, "${player.state.value.error}")
        val steps = positions.zipWithNext { a, b -> b - a }
        assertTrue(steps.min() >= (-50).milliseconds && steps.max() < 500.milliseconds, "the position steps by ${steps.min()} to ${steps.max()}")
        val shown = screen.shownPts.toList()
        val gaps = shown.zipWithNext { a, b -> b - a }
        assertTrue(gaps.min() > 0 && gaps.max() < 200_000, "the pictures step by ${gaps.min()} to ${gaps.max()} us")
        assertTrue(shown.last() in 17_800_000..18_100_000, "the last picture is that of ${shown.last()} us")
        assertEquals(emptyList(), player.warningHistory().filterIsInstance<PlaybackWarning.SourceDamaged>())
    }

    @Test
    fun aSeekIntoEachPartShowsThatPart() = playing { player, screen ->
        player.pause()
        for (target in listOf(6_500L, 9_500L, 12_500L, 16_000L, 2_500L)) {
            screen.shownPts.clear()
            player.seek(target.milliseconds)
            val since = TimeSource.Monotonic.markNow()
            while (screen.shownPts.isEmpty() && since.elapsedNow() < 10.seconds) delay(10)
            val shown = screen.shownPts.firstOrNull()?.let { it / 1_000 }
            assertTrue(shown != null && shown in target - 60..target + 60, "the seek to $target ms shows the picture of $shown ms")
        }
    }

    private fun playing(test: suspend (KitePlayer, FlashRecorder) -> Unit) = runBlocking {
        val folder = File(formatMatrixMediaDir() ?: error("no testmedia directory"), "hls")
        requireTestMedia(File(folder, "ts-0-0.ts").isFile, "testmedia is missing hls/ts-0-0.ts; run scripts/testmedia.sh")
        val stream = HlsFolder(folder.path)
        val part = (0..2).joinToString("") { "#EXTINF:2.000000,\nts-0-$it.ts\n" }
        stream.texts["parts.m3u8"] = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-PLAYLIST-TYPE:VOD\n" +
            List(3) { part }.joinToString("#EXT-X-DISCONTINUITY\n") + "#EXT-X-ENDLIST\n"
        val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
        try {
            val screen = FlashRecorder()
            player.attachRendererAndAwait(screen)
            withTimeout(30.seconds) { player.open(stream.item("parts.m3u8")) }
            assertEquals(18.0, player.state.value.duration!!.inWholeMilliseconds / 1_000.0, 0.1, "the length")
            player.play()
            test(player, screen)
        } finally {
            player.closeAndAwait()
        }
    }

    private companion object {
        val ENDS = setOf(PlaybackStatus.Ended, PlaybackStatus.Failed)
    }
}
