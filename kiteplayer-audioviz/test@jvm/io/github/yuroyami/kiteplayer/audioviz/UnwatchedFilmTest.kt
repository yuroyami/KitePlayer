package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.AudioScanRange
import io.github.yuroyami.kiteplayer.AudioScanSink
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.TrackId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The sound of a film costs nothing until a view draws it (#1124). */
class UnwatchedFilmTest {
    private val worker = ManualVizDispatcher()
    private val feed = AudioVizFeed(worker).also { it.unwatchedOutputs = 0 }

    @AfterTest
    fun close() {
        feed.close()
        worker.runAll()
    }

    private class Item(pictured: Boolean) : SongScanSource {
        var scans = 0
        override val targets: Flow<ScanTarget?> =
            MutableStateFlow(ScanTarget(MediaItem("file:///unwatched-$pictured.mkv"), TrackId(1), null, 6_000_000L, true, pictured))

        override suspend fun scan(target: ScanTarget, range: AudioScanRange?, sink: AudioScanSink): ScanOutcome {
            scans++
            return ScanOutcome(TrackId(1), reachedEnd = true)
        }
    }

    /** The scanner waits a second before it reads, on the worker's own dispatcher. */
    private fun settle() {
        worker.runAll()
        Thread.sleep(1_300)
        worker.runAll()
    }

    @Test
    fun aFilmIsAnalysedAndScannedOnlyWhileAViewDrawsIt() {
        val film = Item(pictured = true)
        feed.startSongScan(film, worker)
        settle()
        feed.hear(0L, 1f, afterBlock = worker::runAll)
        assertEquals(0L, feed.stats.publishedAnalyses, "a film nobody watches was analysed")
        assertEquals(0, film.scans, "a film nobody watches was scanned")

        val view = feed.demand()
        settle()
        feed.hear(1_000_000L, 1f, afterBlock = worker::runAll)
        assertTrue(feed.stats.publishedAnalyses > 0L, "the view got no analysis")
        assertEquals(1, film.scans, "the view got no scan")

        view.release()
        worker.runAll()
        val before = feed.stats.publishedAnalyses
        feed.hear(2_000_000L, 1f, afterBlock = worker::runAll)
        assertEquals(before, feed.stats.publishedAnalyses, "the analysis went on without the view")
    }

    @Test
    fun aSongIsAnalysedBeforeAViewShowsIt() {
        val song = Item(pictured = false)
        feed.startSongScan(song, worker)
        settle()
        feed.hear(0L, 1f, afterBlock = worker::runAll)
        assertTrue(feed.stats.publishedAnalyses > 0L)
        assertEquals(1, song.scans)
        assertEquals(0, feed.wantedOutputs(), "the bins and the traces are filled for nobody")
    }
}
