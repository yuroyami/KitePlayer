package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A signed URL or a request header never reaches text an app can show or log: the label the lock
 * screen falls back to, a printed item, and the message and printout of an error or a warning.
 */
class SecretFreeTextTest {

    private val signed = "https://storage.example/lessons/lesson-3.mp4?X-Goog-Signature=SECRET&X-Goog-Expires=900"

    @Test
    fun theLabelIsTheFileNameWithoutTheQuery() {
        assertEquals("lesson-3.mp4", MediaItem(signed).label)
        assertEquals("(redacted)", MediaItem("https://storage.example/?token=SECRET").label)
    }

    @Test
    fun aPrintedItemShowsHeaderNamesButNotTheirValues() {
        val printed = MediaItem(signed, headers = mapOf("Authorization" to "Bearer SECRET")).toString()
        assertFalse("SECRET" in printed, printed)
        assertTrue("lesson-3.mp4" in printed, printed)
        assertTrue("Authorization" in printed, printed)
    }

    @Test
    fun aPrintedItemSaysOnlyThatItHasKeys() {
        val id = "9eb4050de44b4802932e27d75083e266"
        val key = "166634c675823c235a4a9446fad52e4d"
        val drm = DrmConfig(mapOf(id to key))
        val item = MediaItem("film.mp4", drm = drm).toString()
        assertEquals("MediaItem(film.mp4, drm)", item)
        assertEquals("DrmConfig(keys=1)", drm.toString())
        assertFalse("drm" in MediaItem("film.mp4").toString())
    }

    @Test
    fun anErrorQuotesOnlyTheFileName() {
        val errors = listOf(
            PlaybackError.SourceUnavailable(signed, cause = null, detail = "HTTP 403 for $signed"),
            PlaybackError.SourceStalled(signed, 30.seconds),
            PlaybackError.NotMedia(signed),
            PlaybackError.SchemeUnsupported(signed, "https", "for $signed"),
            PlaybackError.DrmUnsupported(signed, "Widevine"),
            PlaybackError.DrmKeyMissing(signed, "9eb4050de44b4802932e27d75083e266"),
            PlaybackError.DrmKeyMissing(signed, null),
            PlaybackError.DownloadRefused(signed, DownloadRefusal.LiveStream),
            PlaybackError.SourceNotSeekable(signed),
            PlaybackError.StoreFailed(signed, null, "no space for $signed"),
            PlaybackError.NotDownloaded(signed, "https://storage.example/lessons/seg-3.ts?X-Goog-Signature=SECRET"),
        )
        for (error in errors) {
            assertFalse("SECRET" in error.message, error.message)
            assertFalse("SECRET" in error.toString(), error.toString())
            assertTrue("lesson-3.mp4" in error.message, error.message)
        }
    }

    @Test
    fun aCameraAddressRefusedForItsSchemeKeepsItsPasswordOut() {
        val error = PlaybackError.SchemeUnsupported("rtsps://admin:SECRET@192.168.1.10:322/stream1", "rtsps")
        assertFalse("SECRET" in error.message, error.message)
        assertFalse("SECRET" in error.toString(), error.toString())
        assertTrue("rtsps" in error.message && "stream1" in error.message, error.message)
    }

    @Test
    fun aWarningQuotesOnlyTheFileName() {
        val warning = PlaybackWarning.SubtitleSourceUnreadable(signed.replace(".mp4", ".srt"), "HTTP 404 for $signed")
        assertFalse("SECRET" in warning.message, warning.message)
        assertFalse("SECRET" in warning.toString(), warning.toString())
        assertTrue(warning.toString().startsWith("SubtitleSourceUnreadable: "), warning.toString())
        val cover = CoverSource(signed.replace(".mp4", ".png"))
        val texts = listOf(PlaybackWarning.CoverUnreadable(cover.uri, "HTTP 404 for $signed").message, cover.toString(), MediaItem(signed, cover = cover).toString())
        for (text in texts) assertTrue("SECRET" !in text && "lesson-3.png" in text, text)
    }
}
