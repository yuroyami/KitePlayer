package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MonotonicClock
import io.github.yuroyami.kiteplayer.TextIo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class StallWatchTest {

    private var now = 0L
    private val watch = StallWatch(object : MonotonicClock {
        override fun nanos(): Long = now
    })

    private val main = object : MediaIo by TextIo("") {
        override suspend fun openRelated(uri: String): MediaIo =
            TextIo(if (uri.endsWith("m3u8")) "#EXTM3U\n#EXT-X-TARGETDURATION:2\n" else "media")
    }

    private suspend fun ProgressReportingMediaIo.fetch(uri: String) {
        val _ = checkNotNull(openRelated(uri)).read(ByteArray(64), 0, 64)
    }

    /** A live playlist that is read again every two seconds kept a stream with no segments waiting for ever (#1895). */
    @Test
    fun aPlaylistAloneIsProgressForThreeSegmentsOnly() = runTest {
        val reader = ProgressReportingMediaIo(main, watch)
        watch.begin()
        repeat(20) {
            now += 2.seconds.inWholeNanoseconds
            reader.fetch("live.m3u8")
        }
        assertEquals(34.seconds, watch.stalledFor())
        reader.fetch("1.ts")
        assertEquals(0.seconds, watch.stalledFor())
        now += 2.seconds.inWholeNanoseconds
        reader.fetch("live.m3u8")
        assertEquals(0.seconds, watch.stalledFor())
    }
}
