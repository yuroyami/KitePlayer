package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.network.fileDownloadStore
import io.github.yuroyami.kiteplayer.network.fileSegmentStore
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The set-up sample of a guide builds a player (#1138). Two of them called `KitePlayer.create`, which
 * throws when the config names no backend, and every name in them existed, so only a run finds that.
 * Each test runs the sample and checks that the guide still has those lines.
 */
class GuideSamplesTest {

    private val directory = Files.createTempDirectory("kite-guide-samples").toString()

    private fun guideHas(guide: String, sample: String) {
        val text = File("../docs/$guide").readText()
        assertTrue(sample.trimIndent() in text, "docs/$guide no longer has the sample this test runs")
        assertTrue("KitePlayer.create(" !in text, "docs/$guide builds a player with no backend")
    }

    @Test
    fun theOfflineGuideBuildsAPlayer() {
        guideHas(
            "offline-downloads.md",
            """
            val player = KitePlayer {
                network { downloadStore = downloads; offline = true }
            }
            """,
        )
        val downloads = assertNotNull(fileDownloadStore("$directory/downloads"))
        val player = KitePlayer {
            network { downloadStore = downloads; offline = true }
        }
        player.close()
        downloads.close()
    }

    @Test
    fun theSegmentStoreGuideBuildsAPlayer() {
        guideHas(
            "segment-cache.md",
            """
            val player = KitePlayer {
                network { segmentStore = store }
            }
            """,
        )
        val store = fileSegmentStore(directory = "$directory/kite-segments", maxBytes = 512L * 1024 * 1024)
        val player = KitePlayer {
            network { segmentStore = store }
        }
        player.close()
        store?.close()
    }
}
