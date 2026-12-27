package io.github.yuroyami.kiteplayer.internal

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

/** A part of a file on disk (#1712). */
class ExternalRangeTest {

    @Test
    fun aPartEndsWithTheFile() {
        val file = File.createTempFile("range", ".bif").apply { deleteOnExit(); writeBytes(ByteArray(100) { it.toByte() }) }
        assertContentEquals(byteArrayOf(10, 11, 12), readExternalRange(file.path, 10, 3))
        assertContentEquals(byteArrayOf(98, 99), readExternalRange(file.path, 98, 50))
        assertContentEquals(byteArrayOf(), readExternalRange(file.path, 200, 50))
        assertNull(readExternalRange(file.path + ".gone", 0, 5))
        assertNull(readExternalRange(file.parent, 0, 5))
    }
}
