package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteffmpeg.dsl.DemuxOptions
import io.github.yuroyami.kiteplayer.DemuxPolicy
import io.github.yuroyami.kiteplayer.DrmConfig
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoFactory
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.ProbeDepth
import io.github.yuroyami.kiteplayer.ofBytes
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The typed-field respelling, tested pure: what reaches the pre-open funnel for
 * each combination of [MediaItem.headers], [MediaItem.formatHint], [MediaItem.demux] and a raw
 * [MediaItem.openOptions] that collides with them. FFmpeg consumes the result; producing it is
 * plain string work and is proven here without a single native call.
 */
class PreOpenOptionsTest {

    @Test
    fun aHeaderWithALineBreakIsRefused() {
        val headers = listOf(
            mapOf("X-Session" to "42\r\nX-Admin: 1"),
            mapOf("X-Session" to "42\nX-Admin: 1"),
            mapOf("X-Bad\r\nX-Admin" to "1"),
        )
        for (header in headers) {
            val failure = assertFailsWith<PlaybackException> {
                preOpenOptions(MediaItem("https://example.test/movie.mkv", headers = header))
            }
            assertIs<PlaybackError.ConfigurationInvalid>(failure.error)
        }
    }

    @Test
    fun headersBecomeOneCrlfJoinedHttpOptionBlock() {
        val options = preOpenOptions(
            MediaItem(
                "https://example.test/movie.mkv",
                headers = linkedMapOf(
                    "Authorization" to "Bearer abc",
                    "X-Session" to "42",
                ),
            ),
        )
        assertEquals("Authorization: Bearer abc\r\nX-Session: 42\r\n", options["headers"])
    }

    @Test
    fun formatHintBecomesTheForcedDemuxer() {
        val options = preOpenOptions(MediaItem("pipe:0", formatHint = "mpegts"))
        assertEquals(forcedFormat("mpegts"), options)
    }

    @Test
    fun theKeysOfAnItemBecomeOneOptionWithPlainIds() {
        val keys = DrmConfig(
            linkedMapOf(
                "9EB4050D-E44B-4802-932E-27D75083E266" to "166634C675823C235A4A9446FAD52E4D",
                "00000000000000000000000000000001" to "00000000000000000000000000000002",
            ),
        )
        assertEquals(
            mapOf(
                "decryption_keys" to "9eb4050de44b4802932e27d75083e266=166634c675823c235a4a9446fad52e4d:" +
                    "00000000000000000000000000000001=00000000000000000000000000000002",
            ),
            preOpenOptions(MediaItem("film.mp4", drm = keys)),
        )
        assertEquals(emptyMap(), preOpenOptions(MediaItem("film.mp4", drm = DrmConfig())))
    }

    @Test
    fun aRawKeyThatATypedFieldAlsoSetsIsRefusedNamingBoth() {
        // Each item sets one option twice, and the pair is the option key and the typed field.
        val collisions = listOf(
            MediaItem(
                "https://example.test/movie.mkv",
                headers = mapOf("X-Typed" to "yes"),
                openOptions = mapOf("headers" to "X-Raw: yes\r\n"),
            ) to ("headers" to "headers"),
            MediaItem(
                "pipe:0",
                formatHint = "mpegts",
                openOptions = forcedFormat("matroska"),
            ) to (forcedFormat("matroska").keys.single() to "formatHint"),
            MediaItem(
                "file.mkv",
                demux = DemuxPolicy(probe = ProbeDepth.Fast),
                openOptions = mapOf("probesize" to "32768"),
            ) to ("probesize" to "demux"),
            MediaItem(
                "udp://239.0.0.1:1234",
                demux = DemuxPolicy(lowLatency = true),
                openOptions = mapOf("fflags" to "+igndts"),
            ) to ("fflags" to "demux"),
            MediaItem(
                "film.mp4",
                drm = DrmConfig(mapOf("00000000000000000000000000000001" to "00000000000000000000000000000002")),
                openOptions = mapOf("decryption_keys" to "00000000000000000000000000000003=00000000000000000000000000000004"),
            ) to ("decryption_keys" to "drm"),
        )
        for ((item, collision) in collisions) {
            val (key, field) = collision
            val refusal = assertFailsWith<PlaybackException>("$key against $field") { preOpenOptions(item) }
            val detail = assertIs<PlaybackError.ConfigurationInvalid>(refusal.error).detail
            assertTrue("\"$key\"" in detail && "MediaItem.$field " in detail, detail)
        }
    }

    @Test
    fun bothDoorsRefuseACollisionBeforeTheyMakeAReader() = runTest {
        var readersMade = 0
        val item = MediaItem(
            "label.ts",
            io = MediaIoFactory {
                readersMade++
                MediaIo.ofBytes(ByteArray(188)).open()
            },
            demux = DemuxPolicy(probe = ProbeDepth.Fast),
            openOptions = mapOf("probesize" to "32768"),
        )
        assertFailsWith<PlaybackException> { KiteFFmpegMediaBackend().open(item) }
        assertFailsWith<PlaybackException> { openSource(item) }
        assertEquals(0, readersMade, "a refused open must not make a reader that it then has to close")
    }

    @Test
    fun typedAndRawKeysThatDoNotCollideAreBothApplied() {
        val options = preOpenOptions(
            MediaItem(
                "https://example.test/live.ts",
                formatHint = "mpegts",
                demux = DemuxPolicy(probe = ProbeDepth.Fast),
                openOptions = mapOf("fflags" to "+igndts", "reconnect" to "1"),
            ),
        )
        assertEquals(
            forcedFormat("mpegts") + mapOf(
                "probesize" to "524288",
                "analyzeduration" to "200000",
                "fflags" to "+igndts",
                "reconnect" to "1",
            ),
            options,
        )
    }

    /** The pre-open option that forces the demuxer named [format], as KiteFFmpeg spells it. */
    private fun forcedFormat(format: String): Map<String, String> = DemuxOptions(format = format).compile().toMap()

    @Test
    fun anItemWithNeitherAddsNothing() {
        assertTrue(preOpenOptions(MediaItem("file.mkv")).isEmpty())
        assertEquals(
            mapOf("probesize" to "32768"),
            preOpenOptions(MediaItem("file.mkv", openOptions = mapOf("probesize" to "32768"))),
        )
    }
}
