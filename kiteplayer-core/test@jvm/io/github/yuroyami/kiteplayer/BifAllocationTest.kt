package io.github.yuroyami.kiteplayer

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest

/** What the pictures of a large BIF file take in memory (#1712). */
class BifAllocationTest {
    private val declared = 12_000_000L

    /** Four pictures of 1000 bytes, 10 seconds apart, in a file that says it holds [declared] bytes. */
    private val file = MediaIoFactory {
        val first = 64 + 8 * 5
        val bytes = ByteArray(first + 4 * 1_000)
        fun put(at: Int, value: Long) = repeat(4) { bytes[at + it] = (value shr (8 * it)).toByte() }
        put(0, 0x46494289L)
        put(4, 0x0A1A0A0DL)
        put(12, 4)
        put(16, 10_000)
        for (i in 0..4) {
            put(64 + 8 * i, if (i == 4) 0xFFFFFFFFL else i.toLong())
            put(68 + 8 * i, first + 1_000L * i)
        }
        val io = MediaIo.ofBytes(bytes).open()!!
        object : MediaIo by io {
            override val size: Long get() = declared
        }
    }

    @Test
    fun aPictureTakesItsOwnRoomAndNotThatOfTheFile() = runTest {
        val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
        fun allocated() = threads.getThreadAllocatedBytes(Thread.currentThread().threadId())
        val harness = CoreHarness(this, script = MediaScript(durationUs = 60_000_000))
        harness.attachRenderer()
        val before = allocated()
        harness.core.open(MediaItem("scripted://media", thumbnails = ThumbnailSource("https://cdn.test/film.bif", io = file)))
        harness.run(200.milliseconds)
        val opened = allocated()
        assertNotNull(harness.core.thumbnailAt(15.seconds))
        val shown = allocated()
        assertTrue(opened - before < declared, "the open took ${opened - before} bytes")
        assertTrue(shown - opened < declared / 4, "one picture took ${shown - opened} bytes")
        harness.close()
    }
}
