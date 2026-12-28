package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How a stream's address is taken apart for a SOCKS proxy (#1577). */
class SocksItemsTest {

    @Test
    fun anAddressMovesToTheRelayWithTheRestOfIt() {
        val camera = checkNotNull(streamServer("rtsp://ana:s3@cret@cam.test/live?x=a:b@c"))
        assertEquals(listOf("cam.test", 554), listOf(camera.host, camera.port))
        assertEquals("rtsp://ana:s3@cret@127.0.0.1:9/live?x=a:b@c", camera.through(9))
        val six = checkNotNull(streamServer("RTMP://[2001:db8::1]:1936/app/key"))
        assertEquals(listOf("2001:db8::1", 1936), listOf(six.host, six.port))
        assertEquals("rtmp://[2001:db8::1]:1936/app", six.rtmpAddress())
        assertEquals(1935, streamServer("rtmp://cast.test/live/key")?.port)
        assertNull(streamServer("tcp://cast.test"), "tcp has no usual port")
        assertNull(streamServer("rtsp:///live"))
    }

    @Test
    fun theApplicationOfAnRtmpAddressIsCutAsFfmpegCutsIt() {
        assertEquals("live", rtmpApp("/live/key"))
        assertEquals("live", rtmpApp("/live"))
        assertEquals("live/instance", rtmpApp("/live/instance/key"))
        assertEquals("live", rtmpApp("/live/mp4:a/b.mp4"))
        assertEquals("ondemand", rtmpApp("/ondemand/film/a.flv"))
        assertEquals("a/b?slist=c", rtmpApp("/a/b?slist=c"))
    }

    @Test
    fun aReplyThatSendsTheClientAwayIsFoundInAnyCut() {
        val media = byteArrayOf('$'.code.toByte(), 0, 0, 5) + "RTSP/".encodeToByteArray()
        val fine = "RTSP/1.0 200 OK\r\nCSeq: 1\r\nContent-Length: 14\r\n\r\nLocation: x\r\n\r\n".encodeToByteArray() + media
        val away = "RTSP/1.0 302 Found\r\nLocation: rtsp://elsewhere.test/\r\n\r\n".encodeToByteArray()
        for (cut in 1..fine.size) {
            val watch = RtspRedirects()
            for (part in fine.toList().chunked(cut)) assertFalse(watch.sendsAway(part.toByteArray(), part.size), "cut $cut")
            assertTrue(away.toList().chunked(cut).any { watch.sendsAway(it.toByteArray(), it.size) }, "cut $cut")
        }
    }
}
