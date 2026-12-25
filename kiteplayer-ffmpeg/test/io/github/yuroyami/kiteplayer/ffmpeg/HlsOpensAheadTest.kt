package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaIo
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What is asked for ahead of FFmpeg while an HLS stream opens, and what becomes of it (#1850). */
class HlsOpensAheadTest {

    private class Reader(private val text: String = "") : MediaIo {
        private var position = 0
        val closes = atomic(0)
        override val size: Long get() = text.length.toLong()
        override val seekable: Boolean get() = true
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (position == text.length) return -1
            // Small pieces, as a network gives them.
            val count = minOf(length, 7, text.length - position)
            text.encodeToByteArray().copyInto(into, offset, position, position + count)
            position += count
            return count
        }
        override suspend fun seek(position: Long) { this.position = position.toInt() }
        override fun close() { closes.incrementAndGet() }
    }

    /** A server that writes down what it is asked, and answers each address by [answers]. */
    private class Server(private val answers: suspend (String) -> MediaIo? = { Reader() }) {
        private val log = atomic(emptyList<String>())
        val asked: List<String> get() = log.value
        suspend fun open(address: String, offset: Long, length: Long?): MediaIo? {
            log.update { it + if (offset == 0L && length == null) address else "$address $offset+$length" }
            return answers(address)
        }
    }

    private fun ahead(server: Server, joinsRanges: Boolean = false) = HlsOpensAhead(Job(), joinsRanges, server::open)

    private suspend fun eventually(what: String, condition: () -> Boolean) = withContext(Dispatchers.Default) {
        try {
            withTimeout(10.seconds) { while (!condition()) delay(2.milliseconds) }
        } catch (late: Exception) {
            throw AssertionError("$what: ${late.message}")
        }
    }

    /** Long enough for a request that should not be made to be made. */
    private suspend fun aMoment() = withContext(Dispatchers.Default) { delay(100.milliseconds) }

    private suspend fun readWhole(io: MediaIo): String {
        val out = StringBuilder()
        val buffer = ByteArray(64)
        while (true) {
            val count = io.read(buffer, 0, buffer.size)
            if (count < 0) return out.toString()
            out.append(buffer.decodeToString(0, count))
        }
    }

    private val finished = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MAP:URI=\"map.mp4\"\n#EXTINF:4,\none.m4s\n#EXTINF:4,\ntwo.m4s\n#EXT-X-ENDLIST\n"

    @Test
    fun aPlaylistThatIsReadStartsItsMapAndFirstSegmentTogether() = runTest {
        val server = Server { address -> Reader(if (address.endsWith(".m3u8")) finished else "") }
        val ahead = ahead(server)
        ahead.expectPlaylist("https://a.test/v/list.m3u8", andItsStart = true)
        assertEquals(finished, readWhole(ahead.open("https://a.test/v/list.m3u8")!!))
        eventually("the map and the segment are asked for") { server.asked.size == 3 }
        assertEquals(setOf("https://a.test/v/map.mp4", "https://a.test/v/one.m4s"), server.asked.drop(1).toSet())
        // FFmpeg asks for them and gets what is on its way, with no request of its own.
        ahead.open("https://a.test/v/map.mp4")
        ahead.open("https://a.test/v/one.m4s")
        assertEquals(3, server.asked.size)
        // The next segment is a new request, and so is the first one asked for again.
        ahead.open("https://a.test/v/two.m4s")
        ahead.open("https://a.test/v/one.m4s")
        assertEquals(5, server.asked.size)
        ahead.close()
    }

    @Test
    fun aSoundThatDoesNotPlayStartsNoMedia() = runTest {
        val server = Server { Reader(finished) }
        val ahead = ahead(server)
        ahead.expectPlaylist("https://a.test/list.m3u8", andItsStart = false)
        readWhole(ahead.open("https://a.test/list.m3u8")!!)
        aMoment()
        assertEquals(listOf("https://a.test/list.m3u8"), server.asked)
        ahead.close()
    }

    @Test
    fun aLivePlaylistAndOneWithAStartOfItsOwnStartNothing() = runTest {
        val server = Server()
        val ahead = ahead(server)
        ahead.read(finished.replace("#EXT-X-ENDLIST\n", ""), "https://a.test/list.m3u8")
        ahead.read(finished.replace("#EXTM3U\n", "#EXTM3U\n#EXT-X-START:TIME-OFFSET=8\n"), "https://a.test/list.m3u8")
        aMoment()
        assertEquals(emptyList(), server.asked)
        ahead.close()
    }

    /**
     * A map and a segment of one file are asked for one after the other, because a segment store answers
     * the second from what the first one brought. Neighbouring ranges are one request where FFmpeg joins them.
     */
    @Test
    fun theMapAndTheSegmentOfOneFileGoOneAfterTheOther() = runTest {
        val ranges = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MAP:URI=\"f.mp4\",BYTERANGE=\"6@10\"\n" +
            "#EXTINF:4,\n#EXT-X-BYTERANGE:50@100\nf.mp4\n#EXTINF:4,\n#EXT-X-BYTERANGE:60@150\nf.mp4\n" +
            "#EXTINF:4,\n#EXT-X-BYTERANGE:60@900\nf.mp4\n#EXT-X-ENDLIST\n"
        for ((joins, wanted) in listOf(true to 110L, false to 50L)) {
            val file = Reader("0123456789header and more")
            val gate = CompletableDeferred<Unit>()
            var mapWasClosed = false
            lateinit var server: Server
            server = Server {
                if (server.asked.size == 1) {
                    gate.await()
                    file.also { it.seek(10) }
                } else {
                    mapWasClosed = file.closes.value == 1
                    Reader()
                }
            }
            val ahead = ahead(server, joins)
            ahead.read(ranges, "https://a.test/list.m3u8")
            aMoment()
            assertEquals(listOf("https://a.test/f.mp4 10+6"), server.asked, "the segment waits for the map")
            gate.complete(Unit)
            eventually("the segment follows") { server.asked.size == 2 }
            assertEquals("https://a.test/f.mp4 100+$wanted", server.asked.last())
            assertTrue(mapWasClosed, "the map was read to its end first")
            val map = ahead.open("https://a.test/f.mp4", 10, 6)!!
            map.seek(10)
            assertEquals("header", readWhole(map))
            ahead.open("https://a.test/f.mp4", 100, wanted)
            assertEquals(2, server.asked.size)
            ahead.close()
        }
    }

    @Test
    fun aRequestThatFailsFailsForTheOneWhoTakesItAndOnlyOnce() = runTest {
        val broken = atomic(true)
        val reader = Reader()
        val server = Server { if (broken.value) throw IllegalStateException("gone") else reader }
        val ahead = ahead(server)
        ahead.expectPlaylist("https://a.test/list.m3u8", andItsStart = false)
        eventually("it is asked for") { server.asked.size == 1 }
        assertEquals("gone", assertFailsWith<IllegalStateException> { ahead.open("https://a.test/list.m3u8") }.message)
        broken.value = false
        assertSame<MediaIo?>(reader, ahead.open("https://a.test/list.m3u8"))
        ahead.close()
    }

    @Test
    fun closingClosesWhatNobodyTookAndWhatIsStillOnItsWay() = runTest {
        val here = Reader()
        val late = Reader()
        val gate = CompletableDeferred<Unit>()
        val server = Server { address ->
            if (address.endsWith("late")) {
                // A reader that does not notice the cancellation still answers.
                withContext(kotlinx.coroutines.NonCancellable) { gate.await() }
                late
            } else {
                here
            }
        }
        val ahead = ahead(server)
        ahead.expectPlaylist("https://a.test/here", andItsStart = false)
        ahead.expectPlaylist("https://a.test/late", andItsStart = false)
        eventually("both are asked for") { server.asked.size == 2 }
        aMoment()
        ahead.close()
        eventually("the one that answered is closed") { here.closes.value == 1 }
        gate.complete(Unit)
        eventually("the late one is closed") { late.closes.value == 1 }
        // Nothing starts after the close, and an open still works.
        ahead.expectPlaylist("https://a.test/more", andItsStart = false)
        aMoment()
        assertEquals(2, server.asked.size)
        assertTrue(ahead.open("https://a.test/more") === here)
    }

    /** Ten segments of [seconds] each. */
    private fun track(name: String, seconds: Double, end: String = "#EXT-X-ENDLIST\n") =
        "#EXTM3U\n#EXT-X-TARGETDURATION:5\n" + (0 until 10).joinToString("") { "#EXTINF:$seconds,\n$name-$it.ts\n" } + end

    private val kinds = mapOf(
        "https://a.test/v.m3u8" to HlsOpensAhead.Kind.Variant,
        "https://a.test/w.m3u8" to HlsOpensAhead.Kind.Variant,
        "https://a.test/s.m3u8" to HlsOpensAhead.Kind.Sound,
    )

    private fun names(asked: List<String>) = asked.map { it.substringAfterLast('/') }.sorted()

    /**
     * FFmpeg goes to the picture's segment that holds the target, and to the sound's that holds the start
     * of that one. They are asked for together, up to a moment after the target (#1862).
     */
    @Test
    fun aSeekStartsTheSegmentsOfBothTracksTogether() = runTest {
        val server = Server { address -> Reader(if (address.endsWith("s.m3u8")) track("s", 4.1) else if (address.endsWith("m3u8")) track(address.substringAfterLast('/').take(1), 4.0) else "") }
        val ahead = ahead(server)
        ahead.playlists(kinds)
        for (address in kinds.keys) readWhole(ahead.open(address)!!)
        ahead.open("https://a.test/w-0.ts")
        ahead.open("https://a.test/v-0.ts")
        ahead.open("https://a.test/s-0.ts")
        val before = server.asked.size
        // 21 s is in the picture's segment 5, which starts at 20 s, where the sound's segment 4 still plays.
        ahead.seek(21_000_000)
        eventually("the segments are asked for") { server.asked.size == before + 3 }
        aMoment()
        assertEquals(listOf("s-4.ts", "s-5.ts", "v-5.ts"), names(server.asked.drop(before)), "the variant that played last, and nothing past the target")
        for (name in listOf("s-4", "v-5", "s-5")) ahead.open("https://a.test/$name.ts")
        assertEquals(before + 3, server.asked.size, "FFmpeg gets the ones on their way")
        // Close to the end of a segment the next one is needed at once too.
        ahead.seek(23_500_000)
        eventually("the segments are asked for") { server.asked.size == before + 7 }
        assertEquals(listOf("s-4.ts", "s-5.ts", "v-5.ts", "v-6.ts"), names(server.asked.drop(before + 3)))
        ahead.close()
    }

    @Test
    fun aNewSeekClosesWhatTheLastOneAskedForAndNobodyTook() = runTest {
        val given = atomic(emptyMap<String, Reader>())
        val server = Server { address ->
            Reader(if (address.endsWith("m3u8")) track("v", 4.0) else "").also { reader -> given.update { it + (address.substringAfterLast('/') to reader) } }
        }
        val ahead = ahead(server)
        ahead.playlists(kinds)
        readWhole(ahead.open("https://a.test/v.m3u8")!!)
        ahead.open("https://a.test/v-0.ts")
        ahead.seek(9_000_000)
        eventually("the segment answered") { "v-2.ts" in given.value }
        aMoment()
        ahead.seek(29_000_000)
        eventually("the first guess is closed") { given.value.getValue("v-2.ts").closes.value == 1 }
        eventually("the second is asked for") { "v-7.ts" in given.value }
        assertEquals(0, given.value.getValue("v-7.ts").closes.value)
        ahead.close()
    }

    @Test
    fun aSeekInALiveStreamOrPastTheEndStartsNothing() = runTest {
        for (end in listOf("", "#EXT-X-ENDLIST\n")) {
            val server = Server { address -> Reader(if (address.endsWith("m3u8")) track("v", 4.0, end) else "") }
            val ahead = ahead(server)
            ahead.playlists(kinds)
            readWhole(ahead.open("https://a.test/v.m3u8")!!)
            ahead.open("https://a.test/v-0.ts")
            ahead.seek(if (end.isEmpty()) 9_000_000 else 60_000_000)
            aMoment()
            assertEquals(2, server.asked.size, "${server.asked}")
            ahead.close()
        }
    }

    /** Right after a change of sound the new one's segments are what the seek needs (#1869). */
    @Test
    fun aSeekTakesTheSelectedSoundAndNotTheOneThatPlayedLast() = runTest {
        val names = mapOf("v" to HlsOpensAhead.Kind.Variant, "s" to HlsOpensAhead.Kind.Sound, "t" to HlsOpensAhead.Kind.Sound)
        val server = Server { address -> Reader(if (address.endsWith("m3u8")) track(address.substringAfterLast('/').take(1), 4.0) else "") }
        for ((sounds, wanted) in listOf(2 to "t-2.ts", 1 to "s-2.ts")) {
            val ahead = ahead(server)
            ahead.playlists(names.mapKeys { "https://a.test/${it.key}.m3u8" })
            for (name in names.keys) readWhole(ahead.open("https://a.test/$name.m3u8")!!)
            ahead.open("https://a.test/v-0.ts")
            ahead.open("https://a.test/s-0.ts")
            val before = server.asked.size
            ahead.seek(9_000_000, sound = sounds - 1, sounds = sounds)
            eventually("the segments are asked for") { server.asked.size == before + 2 }
            // A number of sounds that is not the playlists' says nothing about which is which.
            assertEquals(listOf(wanted, "v-2.ts"), names(server.asked.drop(before)))
            ahead.close()
        }
    }

    /** FFmpeg asks for the header of every track again at each seek, and the server is asked once (#1869). */
    @Test
    fun aHeaderAFinishedPlaylistNamesIsReadOnce() = runTest {
        for ((map, offset, length) in listOf(Triple("URI=\"m.mp4\"", 0L, null), Triple("URI=\"m.mp4\",BYTERANGE=\"6@10\"", 10L, 6L))) {
            for (end in listOf("#EXT-X-ENDLIST\n", "")) {
                val server = Server { address ->
                    when {
                        address.endsWith("m3u8") -> Reader("#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MAP:$map\n#EXTINF:4,\ns-0.m4s\n$end")
                        length == null -> Reader("header")
                        else -> Reader("0123456789header and more").also { it.seek(offset) }
                    }
                }
                val ahead = ahead(server)
                ahead.playlists(kinds)
                readWhole(ahead.open("https://a.test/s.m3u8")!!)
                repeat(3) {
                    val header = ByteArray(6)
                    val reader = ahead.open("https://a.test/m.mp4", offset, length)!!
                    var filled = 0
                    while (filled < 6) filled += reader.read(header, filled, 6 - filled)
                    assertEquals("header", header.decodeToString())
                    ahead.open("https://a.test/s-0.m4s")
                }
                assertEquals(if (end.isEmpty()) 3 else 1, server.asked.count { "m.mp4" in it }, "${server.asked}")
                assertEquals(3, server.asked.count { "s-0" in it }, "a segment is never kept")
                ahead.close()
            }
        }
    }
}
