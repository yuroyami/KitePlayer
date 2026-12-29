package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.Pts
import io.github.yuroyami.kiteplayer.ofBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class MatroskaLengthTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** A cluster of no stated size at [ticks], as a browser writes it. */
    private fun cluster(ticks: Int) = bytes(0x1F, 0x43, 0xB6, 0x75, 0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xE7, 0x84, ticks ushr 24, ticks ushr 16, ticks ushr 8, ticks)

    private fun block(track: Int, offset: Int, size: Int = 100) =
        bytes(0xA3, 0x40 or ((size + 4) ushr 8), size + 4, 0x80 or track, offset shr 8, offset, 0x80) + ByteArray(size) { 0x1F }

    private suspend fun lengthOf(bytes: ByteArray): Pts? = MediaIo.ofBytes(bytes).open().use { it.matroskaLength() }

    @Test
    fun theLastBlocksTellTheLengthFromTheFirst() = runTest {
        val file = ByteArray(300) + cluster(3_600_000) + block(1, 0) + block(2, 5) + block(1, 40) +
            cluster(3_610_000) + block(1, -10) + block(2, 0) + block(1, 30) + block(2, 20)
        assertEquals(Pts(10_070_000), lengthOf(file))
    }

    @Test
    fun aFileThatBreaksOffEndsWithItsLastWholeBlockHead() = runTest {
        val file = cluster(0) + block(1, 0) + block(1, 40) + block(1, 80)
        assertEquals(Pts(120_000), lengthOf(file.copyOf(file.size - 50)))
    }

    @Test
    fun theStepOfTheFileCounts() = runTest {
        val scale = bytes(0x2A, 0xD7, 0xB1, 0x83, 0x01, 0x86, 0xA0) // 100000 ns
        assertEquals(Pts(8_000), lengthOf(scale + cluster(0) + block(1, 0) + block(1, 40)))
    }

    @Test
    fun aFileWithoutClustersTellsNothing() = runTest {
        assertNull(lengthOf(ByteArray(5_000) { (it * 31).toByte() }))
        assertNull(lengthOf(cluster(5)))
        assertNull(lengthOf(ByteArray(0)))
    }
}
