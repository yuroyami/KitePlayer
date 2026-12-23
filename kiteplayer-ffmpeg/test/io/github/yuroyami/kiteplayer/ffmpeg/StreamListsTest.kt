package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The text half of a list of streams: telling a PLS file and a plain M3U list from everything else (#450). */
class StreamListsTest {

    @Test
    fun aPlsFileIsRecognisedByHintTypeOrExtension() {
        assertTrue(looksLikePls("pls", null, null))
        assertTrue(looksLikePls(null, "audio/x-scpls", "https://radio.test/listen"))
        assertTrue(looksLikePls(null, "Audio/X-SCPLS; charset=ISO-8859-1", null))
        assertTrue(looksLikePls(null, "application/pls+xml", null))
        assertTrue(looksLikePls(null, null, "https://radio.test/station.PLS?sid=1"))
        assertFalse(looksLikePls(null, "audio/mpeg", "https://radio.test/listen"))
        assertFalse(looksLikePls(null, null, "https://radio.test/pls/stream.mp3"))
        // A format hint names the format, so a PLS-looking address does not override it.
        assertFalse(looksLikePls("mp3", null, "https://radio.test/station.pls"))
    }

    @Test
    fun aPlsFileIsRecognisedByItsFirstLine() {
        assertTrue(startsLikePls("[playlist]\nFile1=http://radio.test/\n".encodeToByteArray()))
        assertTrue(startsLikePls("﻿\r\n[Playlist]\r\nNumberOfEntries=1".encodeToByteArray()))
        // Only the first bytes a reader gave count, however large the buffer.
        assertFalse(startsLikePls("[playlist]".encodeToByteArray().copyOf(32), length = 9))
        assertFalse(startsLikePls("#EXTM3U\nhttp://radio.test/\n".encodeToByteArray()))
        assertFalse(startsLikePls("[ar:Artist]\n[00:01.00]A lyric line\n".encodeToByteArray()))
        assertFalse(startsLikePls(ByteArray(0)))
    }

    private val address = "https://radio.test/station"

    private fun listIn(text: String, pls: Boolean = false): String? =
        streamListIn(text.encodeToByteArray(), text, pls, address)?.decodeToString()

    @Test
    fun aPlsFileIsAListAsItStandsEvenWithNoEntry() {
        val text = "\uFEFF[playlist]\nFile1=http://radio.test/live\n"
        assertEquals(text, listIn(text))
        assertEquals("[playlist]\nNumberOfEntries=0\n", listIn("[playlist]\nNumberOfEntries=0\n", pls = true))
    }

    @Test
    fun thePlsKeysWithoutTheirFirstLineAreAPlsFile() {
        assertEquals("[playlist]\nFile1=http://radio.test/live\n", listIn("\uFEFFFile1=http://radio.test/live\n", pls = true))
    }

    @Test
    fun aPlainM3uIsAListUnderAPlsLabelToo() {
        val text = "#EXTM3U\n#EXTINF:-1,Radio One\nhttp://radio.test:8000/live\n"
        assertEquals(text, listIn(text))
        assertEquals(text, listIn(text, pls = true))
    }

    @Test
    fun aListWithAnyHlsTagIsNotAPlainList() {
        assertNull(listIn("#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXTINF:2.0,\nseg-0.ts\n"))
        assertNull(listIn("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nlow.m3u8\n"))
    }

    @Test
    fun markupOrAnEmptyListIsNotAPlainList() {
        assertNull(listIn("<!DOCTYPE html>\n<html><body>Not found</body></html>\n"))
        assertNull(listIn("#EXTM3U\n#EXTINF:-1,Nothing after it\n"))
        assertNull(listIn(""))
    }
}
