package io.github.yuroyami.kiteplayer.network

import kotlin.test.Test
import kotlin.test.assertEquals

class ResolverTest {
    /** Which addresses the network module takes. The rest pass to the backend untouched (#1340). */
    @Test
    fun onlyHttpAndHttpsAreClaimedInAnyCase() {
        val claimed = listOf("http://a.test/film.mkv", "https://a.test/film.mkv", "HTTPS://A.TEST/film.mkv", "HtTp://a.test/film.mkv")
        val left = listOf("file:///tmp/film.mkv", "FILE:///tmp/film.mkv", "/tmp/film.mkv", "data:video/mp4;base64,AAAA", "httpx://a.test", "")
        for (uri in claimed) assertEquals(true, uri.isHttpUri(), uri)
        for (uri in left) assertEquals(false, uri.isHttpUri(), uri)
    }
}
