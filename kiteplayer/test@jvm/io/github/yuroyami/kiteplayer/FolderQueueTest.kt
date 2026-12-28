package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.ffmpeg.KiteFFmpegMediaBackend
import io.github.yuroyami.kiteplayer.io.MediaFolder
import io.github.yuroyami.kiteplayer.io.addFolderToQueue
import io.github.yuroyami.kiteplayer.io.items
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** A film opened out of a folder brings the ones beside it into the queue (#1685). */
class FolderQueueTest {
    private val folder = Files.createTempDirectory("kite show").toFile()
    private val sound = CapturingOutput()

    @AfterTest
    fun clean() {
        folder.deleteRecursively()
        sound.close()
    }

    private fun film(): File = requireTestMedia(
        File(System.getenv("KITEPLAYER_TESTMEDIA") ?: "testmedia", "sync1080p30.mp4").takeIf { it.isFile },
        "no sync1080p30.mp4 to play; run scripts/testmedia.sh",
    )

    private fun put(name: String) = Files.createSymbolicLink(File(folder, name).toPath(), film().absoluteFile.toPath())

    private fun KitePlayer.names() = state.value.queue.map { File(it.uri).nameWithoutExtension }

    @Test
    fun theNextEpisodeFollowsAndTheOpenOnePlaysOn() = runBlocking {
        for (episode in listOf(1, 2, 3, 4, 10, 11)) put("Episode $episode.mp4")
        File(folder, "Episode 3.srt").writeText("x")
        File(folder, "song.mp3").writeText("x")
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), sound))).use { player ->
            player.open(MediaItem(File(folder, "Episode 3.mp4").path))
            player.play()
            val generation = player.state.value.generation
            assertEquals(5, player.addFolderToQueue())
            assertEquals(listOf(1, 2, 3, 4, 10, 11).map { "Episode $it" }, player.names())
            assertEquals(2, player.state.value.queueIndex)
            assertEquals(generation, player.state.value.generation, "the film was opened again")
            assertEquals(0, player.addFolderToQueue(), "nothing comes twice")
            player.next()
            assertEquals("Episode 4", player.names()[player.state.value.queueIndex])
        }
    }

    @Test
    fun aFileHasItsSizeAndTheTimeOfItsLastChange() = runBlocking {
        val file = File(folder, "a.mkv").apply { writeText("12345") }
        File(folder, "Extras").mkdir()
        val (extras, film) = MediaFolder(folder.path).entries().sortedBy { it.name }
        assertEquals(listOf(5L, file.lastModified()), listOf(film.size, film.changedAtMillis))
        assertEquals(null, extras.size)
        assertTrue(extras.folder != null && film.folder == null)
    }

    @Test
    fun aSingleItemThatIsNoFileAddsNothing() = runBlocking {
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), sound))).use { player ->
            assertEquals(0, player.addFolderToQueue())
        }
    }

    @Test
    fun tenThousandFilesAreSortedAndAddedSoon() = runBlocking {
        for (episode in 1..10_000) File(folder, "Episode $episode.mp4").createNewFile()
        File(folder, "Episode 5000.mp4").delete()
        put("Episode 5000.mp4")
        KitePlayer.create(PlayerConfig(backends = Backends(KiteFFmpegMediaBackend(), sound))).use { player ->
            val start = measureTime { player.open(MediaItem(File(folder, "Episode 5000.mp4").path)) }
            player.play()
            val adding = measureTime { assertEquals(9_999, player.addFolderToQueue()) }
            println("10,000 files: open $start, the rest $adding")
            assertTrue(adding < 10.seconds, "$adding")
            assertEquals((1..10_000).map { "Episode $it" }, player.names())
            assertEquals(4_999, player.state.value.queueIndex)
        }
        assertEquals(10_000, MediaFolder(folder.toURI().toString()).items().size)
    }
}
