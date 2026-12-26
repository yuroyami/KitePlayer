package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What counts as a web page in place of a file (#1872). */
@OptIn(KitePlayerInternalApi::class)
class WebPageTest {

    private fun page(text: String) = isWebPage(text.encodeToByteArray())

    @Test
    fun aPageIsOne() {
        assertTrue(page("<!DOCTYPE html>\n<html lang=\"en\">"))
        assertTrue(page("\uFEFF \r\n<HTML>"))
        assertTrue(page("<!-- hotel --> <html>"))
        assertTrue(page("<?xml version=\"1.0\"?><!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.0\">"))
    }

    @Test
    fun aFileOfXmlIsNone() {
        assertFalse(page("<?xml version=\"1.0\"?><tt xmlns=\"http://www.w3.org/ns/ttml\"><head><layout/></head><body>"))
        assertFalse(page("<tt xmlns=\"http://www.w3.org/ns/ttml\"><body><div>"))
        assertFalse(page("<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"/>"))
    }

    @Test
    fun otherBytesAreNone() {
        assertFalse(page(""))
        assertFalse(page("<!-- cut"))
        assertFalse(page("WEBVTT\n\n<html>"))
        assertFalse(isWebPage(byteArrayOf(0x47, 0x40, 0x00, 0x10)))
    }
}
