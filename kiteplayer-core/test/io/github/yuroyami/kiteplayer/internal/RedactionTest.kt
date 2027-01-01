package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.withoutSecrets
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The support bundle's redaction once kept the query string, which is where credentials live.
 *
 * Every row below is a real shape a media URI takes. The point of the suite is that the redacted
 * form is the basename ALONE: no host, no path, no query, no fragment and no userinfo, because a
 * bundle gets pasted into an issue tracker by someone who is not thinking about any of that.
 */
class RedactionTest {

    @Test
    fun `a query string never survives redaction`() {
        assertEquals("video.mp4", redactUri("https://host/video.mp4?token=SECRET"))
        assertEquals("video.mp4", redactUri("https://host/video.mp4?token=SECRET&sig=OTHER"))
        assertEquals("video.mp4", redactUri("https://host/video.mp4#t=30"))
        assertEquals("video.mp4", redactUri("https://host/video.mp4?token=SECRET#t=30"))
    }

    @Test
    fun `the host and the directory and the userinfo go with it`() {
        assertEquals("movie.mp4", redactUri("https://user:password@host:8443/deep/path/movie.mp4"))
        assertEquals("movie.mp4", redactUri("/home/someone/movie.mp4"))
        assertEquals("movie.mp4", redactUri("movie.mp4"))
    }

    @Test
    fun `a uri with nothing left to name says so instead of returning empty`() {
        assertEquals("(redacted)", redactUri("https://host/?token=SECRET"))
        assertEquals("(redacted)", redactUri(""))
    }

    @Test
    fun `a uri quoted inside an error message is redacted where it stands`() {
        assertEquals(
            "cannot open a.mp4: 404",
            redactUrisIn("cannot open https://host/deep/a.mp4?token=SECRET: 404"),
        )
        assertEquals(
            "tried a.mp4 then b.mp4",
            redactUrisIn("tried https://one/a.mp4?k=1 then https://two/x/b.mp4#f"),
        )
    }

    @Test
    fun `an authority with no path is redacted whole and takes its userinfo with it`() {
        // The last slash of `https://viewer:secret@host:8443` is the one inside `://`, so
        // basename-after-last-slash handed back the whole authority, password included.
        assertEquals("(redacted)", redactUri("https://viewer:SECRET@host:8443"))
        assertEquals("(redacted)", redactUri("https://viewer:SECRET@host:8443?token=OTHER"))
        assertEquals("(redacted)", redactUri("https://[::1]:8443"))
        assertEquals("(redacted)", redactUri("rtsp://viewer:SECRET@camera/"))
        assertEquals(
            "failed (redacted)",
            redactUrisIn("failed https://viewer:SECRET@host:8443?token=OTHER"),
        )
    }

    @Test
    fun `text with no uri in it is returned unchanged`() {
        assertEquals("the decoder refused frame 12", redactUrisIn("the decoder refused frame 12"))
    }

    /** Only an address has a query and a fragment; in a bare path both characters are part of the name (#1110). */
    @Test
    fun aHashOrAQuestionMarkInALocalNameStays() {
        assertEquals("Symphony #40.mp3", MediaItem("/music/Symphony #40.mp3").label)
        assertEquals("Who's Afraid?.mkv", MediaItem("/films/Who's Afraid?.mkv").label)
        assertEquals("/music/Symphony #40.mp3", withoutSecrets("/music/Symphony #40.mp3"))
        assertEquals("a.mp3", MediaItem("https://host/a.mp3?token=SECRET#t").label)
        assertEquals("a.mp3", MediaItem("file:///music/a.mp3?x#y").label)
        assertEquals("SAMI", subtitleFormatNamed("/films/Part #2.smi"))
    }

    @Test
    fun aLongRunOfLettersIsReadOnce() {
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        val text = "a".repeat(1_000_000)
        assertEquals(text, redactUrisIn(text))
        assertEquals("$text b.mp4", redactUrisIn("$text https://host/b.mp4?t=1"))
        assertEquals(6_000_000, redactUrisIn("://ab ".repeat(1_000_000)).length)
        val took = started.elapsedNow()
        kotlin.test.assertTrue(took.inWholeSeconds < 5, "it took $took")
    }

    @Test
    fun aMenuNamesAFileWithNoSecretInTheName() {
        assertEquals("b.srt", nameOfFile("https://ana:hidden@host.test/a/b.srt?token=hidden"))
        assertEquals("host.test", nameOfFile("https://ana:hidden@host.test?token=hidden"))
        assertEquals("b.srt", nameOfFile("/films/b.srt"))
    }
}
