package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** Subtitle files of the less common kinds load in a whole player (#1835, #1647). */
class SubtitleFileKindsTest {

    @Test
    fun anEbuStlFileAndACaptionOfYouTubeLoadWithNoWarning() = runBlocking {
        val stl = File.createTempFile("kite", ".stl")
        val captions = File.createTempFile("kite", ".srv3")
        try {
            val header = ByteArray(1024) { ' '.code.toByte() }
            "850STL25.01100".encodeToByteArray().copyInto(header)
            val block = ByteArray(128) { 0x8F.toByte() }
            byteArrayOf(0, 1, 0, -1, 0, 0, 0, 1, 0, 0, 0, 2, 0, 20, 2, 0, 0xC2.toByte(), 'e'.code.toByte()).copyInto(block)
            stl.writeBytes(header + block)
            captions.writeText("""<timedtext format="3"><body><p t="0" d="900">hello</p></body></timedtext>""")
            KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), CapturingOutput()))).use { player ->
                player.open(MediaItem(File(System.getenv("KITEPLAYER_TESTMEDIA"), "sync1080p30.mp4").path))
                val first = player.addExternalSubtitle(SubtitleSource(stl.path))
                player.addExternalSubtitle(SubtitleSource(captions.path))
                val listed = player.state.value.tracks.subtitles
                assertEquals("external/ebustl", listed.first { it.id == first }.codec)
                assertEquals(2, listed.size)
                assertEquals<List<Any>>(emptyList(), player.warningHistory().filter { "ubtitle" in it.toString() })
            }
        } finally {
            stl.delete()
            captions.delete()
        }
    }
}
