package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import kotlin.test.assertTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The reads of a low-latency HLS stream between the variant switch and the server (#458). */
class HlsLowLatencyReadsTest {

    private val base = "https://cdn.test/live/"
    private val live = "${base}live.m3u8"

    private fun head(first: Int) = """
        #EXTM3U
        #EXT-X-TARGETDURATION:4
        #EXT-X-SERVER-CONTROL:CAN-BLOCK-RELOAD=YES,PART-HOLD-BACK=3.0
        #EXT-X-PART-INF:PART-TARGET=1.0
        #EXT-X-MEDIA-SEQUENCE:$first
    """.trimIndent() + "\n"

    private fun whole(segment: Int) = "#EXTINF:4.0,\ns$segment.m4s\n"
    private fun part(segment: Int, part: Int) = "#EXT-X-PART:DURATION=1.0,URI=\"p$segment.$part.m4s\"\n"
    private fun hint(segment: Int, part: Int) = "#EXT-X-PRELOAD-HINT:TYPE=PART,URI=\"p$segment.$part.m4s\"\n"

    private suspend fun HlsLowLatencyReads.text(address: String): String = assertNotNull(open(address), address).let { reader ->
        val out = StringBuilder()
        val buffer = ByteArray(1024)
        while (true) {
            val count = reader.read(buffer, 0, buffer.size)
            if (count < 0) break
            out.append(buffer.decodeToString(0, count))
        }
        reader.close()
        out.toString()
    }

    /** A server may drop a part it announced, and only that early request is lost (#1089). */
    @Test
    fun oneFailedEarlyRequestLeavesTheOthers() = runTest {
        var parts = 1
        var early = true
        val next = CompletableDeferred<Unit>()
        val lifetime = SupervisorJob()
        val reads = HlsLowLatencyReads(
            playlists = setOf(live),
            upstream = { address ->
                when {
                    address.startsWith(live) ->
                        BytesMediaIo((head(13) + whole(13) + (0 until parts).joinToString("") { part(14, it) } + hint(14, parts++)).encodeToByteArray(), address)
                    address.endsWith("p14.1.m4s") && early -> {
                        early = false
                        error("404")
                    }
                    else -> {
                        if (address.endsWith("p14.2.m4s")) assertTrue(next.complete(Unit), "the next part was asked for twice")
                        BytesMediaIo("bytes of ${address.substringAfterLast('/')}".encodeToByteArray(), address) as MediaIo
                    }
                }
            },
            lifetime = lifetime,
        )
        reads.text(live)
        assertEquals("bytes of p14.1.m4s", reads.text("${base}p14.1.m4s"), "asked for again")
        reads.text(live)
        withContext(Dispatchers.Default) { withTimeout(5_000) { next.await() } }
        assertEquals("bytes of p14.2.m4s", reads.text("${base}p14.2.m4s"), "the next early request")
        lifetime.cancel()
    }

    /** The rest of a segment starts after the bytes of the parts before it, read or stated or asked for (#1196). */
    @Test
    fun theRestOfAMissedSegmentIsReadOutOfTheWholeOne() = runTest {
        var paused = false
        val lifetime = SupervisorJob()
        val reads = HlsLowLatencyReads(
            playlists = setOf(live),
            upstream = { address ->
                val text = when {
                    address.startsWith(live) && !paused -> head(10) + whole(10) + part(11, 0) + part(11, 1)
                    address.startsWith(live) -> head(10) + (10..16).joinToString("") { whole(it) } + part(17, 0)
                    address.endsWith("/p11.0.m4s") -> "aaa"
                    address.endsWith("/p11.1.m4s") -> "bb"
                    address.endsWith("/s11.m4s") -> "aaabbccccd"
                    else -> error("not asked for: $address")
                }
                BytesMediaIo(text.encodeToByteArray(), address)
            },
            lifetime = lifetime,
        )
        reads.text(live)
        assertEquals("aaa", reads.text("${base}p11.0.m4s"))
        paused = true
        val served = reads.text(live).lines()
        val rest = served[served.indexOf("${base}p11.1.m4s") + 2]
        assertEquals("ccccd", reads.text(rest), rest)
        assertEquals(true, reads.owns(rest))
        lifetime.cancel()
    }
}
