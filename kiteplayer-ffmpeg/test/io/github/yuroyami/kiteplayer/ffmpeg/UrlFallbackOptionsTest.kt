package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The URL fallback bounds every network read with the timeout option of the protocol that reads
 * it, in microseconds, lets an SDP file reach the RTP session it describes, and leaves every other
 * URI and every option the item set alone.
 */
class UrlFallbackOptionsTest {

    @Test
    fun anHttpUriGetsTheReadTimeout() {
        assertEquals(mapOf("rw_timeout" to "10000000"), urlFallbackOptions("http://example.test/a.mkv", emptyMap()))
    }

    @Test
    fun aTcpUriGetsTheReadTimeout() {
        assertEquals(mapOf("rw_timeout" to "10000000"), urlFallbackOptions("tcp://example.test:9000", emptyMap()))
    }

    @Test
    fun aLocalFileGetsNoTimeout() {
        assertEquals(emptyMap(), urlFallbackOptions("/videos/a.mkv", emptyMap()))
        assertEquals(emptyMap(), urlFallbackOptions("file:///videos/a.mkv", emptyMap()))
    }

    @Test
    fun anItemsOwnReadTimeoutWins() {
        assertEquals(
            mapOf("rw_timeout" to "500000"),
            urlFallbackOptions("http://example.test/a.mkv", mapOf("rw_timeout" to "500000")),
        )
    }

    @Test
    fun theOtherOptionsAreKept() {
        val options = urlFallbackOptions("HTTP://example.test/a.mkv", mapOf("headers" to "X-Test: 1\r\n"))
        assertEquals("X-Test: 1\r\n", options["headers"])
        assertEquals("10000000", options["rw_timeout"])
    }

    @Test
    fun anRtmpUriGetsTheReadTimeout() {
        assertEquals(mapOf("rw_timeout" to "10000000"), urlFallbackOptions("rtmp://example.test/live/kite", emptyMap()))
    }

    @Test
    fun aUdpUriGetsTheTimeoutOfItsOwnProtocol() {
        // FFmpeg's udp protocol replaces rw_timeout with its own timeout when it opens.
        assertEquals(mapOf("timeout" to "10000000"), urlFallbackOptions("udp://239.0.0.1:5000", emptyMap()))
    }

    @Test
    fun anRtspUriGetsTheTimeoutOfItsDemuxer() {
        // The RTSP demuxer waits for ever unless its own timeout is set.
        assertEquals(mapOf("timeout" to "10000000"), urlFallbackOptions("rtsp://camera.test/stream1", emptyMap()))
    }

    @Test
    fun anItemsOwnTimeoutWinsForALiveScheme() {
        assertEquals(mapOf("timeout" to "2000000"), urlFallbackOptions("RTSP://camera.test/stream1", mapOf("timeout" to "2000000")))
    }

    @Test
    fun anSdpFileMayReachTheRtpSessionItDescribes() {
        val expected = mapOf("protocol_whitelist" to "file,udp,rtp")
        assertEquals(expected, urlFallbackOptions("/cameras/door.sdp", emptyMap()))
        assertEquals(expected, urlFallbackOptions("file:///cameras/door.SDP", emptyMap()))
        assertEquals(expected, urlFallbackOptions("/cameras/door.txt", emptyMap(), formatHint = "sdp"))
    }

    @Test
    fun anSdpFileKeepsTheProtocolsTheItemNames() {
        val own = mapOf("protocol_whitelist" to "file,udp,rtp,crypto")
        assertEquals(own, urlFallbackOptions("/cameras/door.sdp", own))
    }

    @Test
    fun anSdpServedOverHttpNeedsNoList() {
        // Only an input opened through file holds its nested opens to file, crypto and data.
        assertEquals(mapOf("rw_timeout" to "10000000"), urlFallbackOptions("http://example.test/door.sdp", emptyMap()))
    }

    /** The player's stall timeout replaces the 10 seconds on each scheme (#863). */
    @Test
    fun theStallTimeoutSetsEachSchemesReadTimeout() {
        for (uri in listOf("http://example.test/a.mkv", "tcp://example.test:9000", "rtmp://example.test/live/kite")) {
            assertEquals(mapOf("rw_timeout" to "2000000"), urlFallbackOptions(uri, emptyMap(), readTimeout = 2.seconds), uri)
        }
        for (uri in listOf("udp://239.0.0.1:5000", "rtsp://camera.test/stream1")) {
            assertEquals(mapOf("timeout" to "20000000"), urlFallbackOptions(uri, emptyMap(), readTimeout = 20.seconds), uri)
        }
        assertEquals("rtp://239.0.0.1:5004?timeout=2000000", fallbackAddress("rtp://239.0.0.1:5004", 2.seconds))
        assertEquals(
            mapOf("rw_timeout" to "500000"),
            urlFallbackOptions("http://example.test/a.mkv", mapOf("rw_timeout" to "500000"), readTimeout = 2.seconds),
        )
    }

    /** An endless stall timeout sets no timeout, so FFmpeg's own default applies. */
    @Test
    fun noReadTimeoutSetsNone() {
        assertEquals(emptyMap(), urlFallbackOptions("http://example.test/a.mkv", emptyMap(), readTimeout = null))
        assertEquals(emptyMap(), urlFallbackOptions("udp://239.0.0.1:5000", emptyMap(), readTimeout = null))
        assertEquals("rtp://239.0.0.1:5004", fallbackAddress("rtp://239.0.0.1:5004", null))
        assertNull(stallReadTimeout("udp://239.0.0.1:5000", Duration.INFINITE))
        assertNull(fallbackReadTimeout("udp://239.0.0.1:5000", emptyMap(), readTimeout = null))
    }

    /** A datagram scheme waits one second past the stall timeout, so the player's stall watch comes first. */
    @Test
    fun aDatagramSchemeWaitsASecondPastTheStallTimeout() {
        assertEquals(3.seconds, stallReadTimeout("udp://239.0.0.1:5000", 2.seconds))
        assertEquals(3.seconds, stallReadTimeout("RTP://239.0.0.1:5004", 2.seconds))
        assertEquals(2.seconds, stallReadTimeout("tcp://example.test:9000", 2.seconds))
        assertEquals(2.seconds, stallReadTimeout("rtsp://camera.test/stream1", 2.seconds))
    }

    /** An rtp address waits for the timeout it names, or for the one the open gives it. */
    @Test
    fun anRtpAddressReadsItsTimeoutFromTheAddress() {
        assertEquals(0.5.seconds, fallbackReadTimeout("rtp://239.0.0.1:5004?timeout=500000", emptyMap(), readTimeout = 3.seconds))
        assertEquals(3.seconds, fallbackReadTimeout("rtp://239.0.0.1:5004", emptyMap(), readTimeout = 3.seconds))
    }
}
