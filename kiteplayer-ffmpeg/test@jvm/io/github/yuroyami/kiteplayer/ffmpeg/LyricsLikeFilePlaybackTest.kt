package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.SubtitleSource
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A SubViewer 1 file has a tag and a time stamp in square brackets, as lyrics have, and still loads
 * as the subtitle file it is (#1360): the player refused it as lyrics with no lines.
 */
class LyricsLikeFilePlaybackTest {

    private fun codecOf(text: String, name: String): String? {
        val dir = formatMatrixMediaDir() ?: return null
        val file = File(dir, "audio-aac.m4a").takeIf { it.isFile } ?: error("testmedia is missing audio-aac.m4a; run scripts/testmedia.sh")
        return runBlocking {
            val player = KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), PacedOutput())))
            try {
                withTimeout(30.seconds) { player.open(MediaItem(file.absolutePath)) }
                val source = SubtitleSource(uri = name, io = MediaIo.ofBytes(text.encodeToByteArray()))
                val id = withTimeout(30.seconds) { player.addExternalSubtitle(source) }
                player.state.value.tracks.all.single { it.id == id }.codec
            } finally {
                player.closeAndAwait()
            }
        }
    }

    @Test
    fun aSubViewerOneFileLoads() {
        if (formatMatrixMediaDir() == null) return
        val text = "[TITLE]\n[AUTHOR]\n******** START SCRIPT ********\n[00:00:22]\nHello\n[00:00:25]\n\n[00:00:30]\nAgain\n[00:00:35]\n\n[end]\n"
        assertEquals("external/subviewer1", codecOf(text, "film.sub"))
    }

    @Test
    fun lyricsStillLoadAsLyrics() {
        if (formatMatrixMediaDir() == null) return
        assertEquals("external/lrc", codecOf("[ar:Somebody]\n[00:01.00]First\n[00:03.00]Second\n", "song.lrc"))
    }
}
