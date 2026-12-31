package io.github.yuroyami.kiteplayer.sample.desktop

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.SubtitleSource
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** The example of docs/without-a-view.md that needs no screen (#1812). */
class WithoutAViewTest {

    /** The most white in a row of the lower quarter, which a line of text raises. */
    private fun white(rgba: ByteArray, width: Int, height: Int): Int = (height * 3 / 4 until height).maxOf { y ->
        (0 until width).count { x -> (0..2).all { (rgba[(y * width + x) * 4 + it].toInt() and 0xFF) > 235 } }
    }

    /** The first picture that [wanted] takes, or the 60th. The text can come some pictures after the first one, and the clip turns white from its 88th. */
    private fun firstPicture(clip: File, subtitle: File?, wanted: (rgba: ByteArray, width: Int, height: Int) -> Boolean): Triple<ByteArray, Int, Int> = runBlocking {
        val picture = CompletableDeferred<Triple<ByteArray, Int, Int>>()
        var seen = 0
        KitePlayer().use { player ->
            val renderer = PixelRenderer { rgba, width, height ->
                if (!picture.isCompleted && (wanted(rgba, width, height) || ++seen == 60)) picture.complete(Triple(rgba.copyOf(), width, height))
            }
            player.attachRenderer(renderer)
            val lines = listOfNotNull(subtitle).map { SubtitleSource(it.path, selectImmediately = true) }
            player.open(MediaItem(clip.path, externalSubtitles = lines))
            player.play()
            withTimeout(30_000) { picture.await() }.also { println("warnings: ${player.warningHistory().map { it.warning }}") }
        }
    }

    @Test
    fun theServerExampleGivesPicturesWithSubtitles() {
        val clip = File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "../testmedia", "sync1080p30.mp4")
        if (!clip.isFile) return println("skipped: no ${clip.path}; run scripts/testmedia.sh")
        val subtitle = File.createTempFile("kite", ".srt").apply {
            deleteOnExit()
            writeText("1\n00:00:00,000 --> 00:00:09,000\nMMMMMMMMMMMM\n")
        }
        val (plain, width, height) = firstPicture(clip, null) { _, _, _ -> true }
        assertEquals(1920 to 1080, width to height)
        assertEquals(width * height * 4, plain.size)
        val enough = white(plain, width, height) + 50
        val (written, _, _) = firstPicture(clip, subtitle) { rgba, w, h -> white(rgba, w, h) > enough }
        assertTrue(white(written, width, height) > enough, "no line of text in the picture")
    }
}
