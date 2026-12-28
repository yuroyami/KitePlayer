package io.github.yuroyami.kiteplayer.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.posix.time
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the disk says about the files of a folder (#1566). */
@OptIn(ExperimentalForeignApi::class)
class PosixFolderTest {
    private val files = TempFiles()

    @AfterTest
    fun clean() = files.deleteAll()

    @Test
    fun aFileHasItsSizeAndTheTimeOfItsLastChange() = runTest {
        val path = files.create(ByteArray(1234))
        val name = path.substringAfterLast('/')
        val folder = path.substringBeforeLast('/')
        val found = MediaFolder(folder).entries().single { it.name == name }
        assertEquals(1234L, found.size)
        val now = time(null).toLong() * 1000
        assertTrue(abs(now - assertNotNull(found.changedAtMillis)) < 60_000, "changed at ${found.changedAtMillis}, and now it is $now")
        assertNull(found.folder)
        val above = MediaFolder(folder.substringBeforeLast('/').ifEmpty { "/" }).entries().single { it.name == folder.substringAfterLast('/') }
        assertNotNull(above.folder)
        assertNull(above.size)
    }
}
