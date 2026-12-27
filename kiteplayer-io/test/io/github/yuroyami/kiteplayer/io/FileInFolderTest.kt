@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.io

import io.github.yuroyami.kiteplayer.MediaIo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Which names of a playlist reach the disk (#1901). */
class FileInFolderTest {

    private object Empty : MediaIo {
        override val size: Long = 0
        override val seekable: Boolean = true
        override suspend fun read(into: ByteArray, offset: Int, length: Int): Int = -1
        override suspend fun seek(position: Long) = Unit
        override fun close() = Unit
    }

    /** A disk that holds everything it is asked for, and keeps what it was asked for. */
    private class Disk(private val real: (String) -> String? = { it }) : DiskFiles {
        val asked = mutableListOf<String>()
        override fun open(path: String): MediaIo = Empty
        override fun realPath(path: String): String? = real(path).also { asked += path }
    }

    private suspend fun refused(path: String, folder: String, uri: String, disk: Disk = Disk()) {
        val failure = assertFailsWith<MediaIoException>(uri) { FileInFolder(Empty, path, folder, disk).openRelated(uri) }
        assertTrue("outside of the folder" in failure.message.orEmpty(), "$uri: ${failure.message}")
        assertEquals(emptyList(), disk.asked.filter { it != folder && it != path }, uri)
    }

    @Test
    fun aNameOutsideNeverReachesTheDisk() = runTest {
        val shares = listOf(
            "//attacker/share/a.ts", "\\\\attacker\\share\\a.ts", "file://attacker/share/a.ts", "file:////attacker/share/a.ts",
            "/\\attacker/share/a.ts", "\\\\?\\UNC\\attacker\\share\\a.ts", "//./pipe/a", "%2F%2Fattacker/share/a.ts", "%5C%5Cattacker%5Cshare%5Ca.ts",
        )
        for (uri in shares + listOf("/etc/passwd", "/films/../etc/passwd", "/filmsx/a.ts", "/films")) {
            refused("/films/a.m3u8", "/films", uri)
        }
        for (uri in shares + listOf("D:/films/a.ts", "C:/films/../secret/a.ts", "C:\\films\\..\\secret\\a.ts", "C:a.ts", "/films/a.ts")) {
            refused("C:\\films\\a.m3u8", "C:\\films", uri)
        }
        // Windows never leaves the share of a path by `..`, so these ask the other computer.
        for (uri in listOf(
            "//attacker/films/a.ts", "//attacker/s/../../nas/films/a.ts", "//attacker/s/%2e%2e/%2e%2e/nas/films/a.ts",
            "//attacker/../nas/films/a.ts", "//?/UNC/attacker/s/../../nas/films/a.ts", "//nas/other/../films/a.ts",
        )) refused("//nas/films/a.m3u8", "//nas/films", uri)
        refused("//?/C:/films/a.m3u8", "//?/C:/films", "//?/C:/films/../secret/a.ts")
        refused("films/a.m3u8", "films", "films/../../a.ts")
    }

    /** A name with escapes is looked up as it is written, and decoded only where that stays inside. */
    @Test
    fun anEscapeDoesNotLeadOut() = runTest {
        for (uri in listOf("/films/%2e%2e/etc/passwd", "/films/a%2F..%2F..%2Fetc/passwd", "/films/%2e%2e%5C%5Cattacker%5Cshare")) {
            val disk = Disk { if ('%' in it) null else it }
            assertFailsWith<MediaIoException>(uri) { FileInFolder(Empty, "/films/a.m3u8", "/films", disk).openRelated(uri) }
            assertEquals(listOf("/films", uri), disk.asked.filter { it != "/films/a.m3u8" }, uri)
        }
    }

    @Test
    fun aNameInsideIsOpened() = runTest {
        for ((path, folder, uri) in listOf(
            Triple("/films/a.m3u8", "/films", "/films/one/a.ts"),
            Triple("/films/a.m3u8", "/films", "/films/one/../a%20b.ts"),
            Triple("/films/one/a.m3u8", "/films/", "/films/two/a.ts"),
            Triple("C:\\films\\a.m3u8", "C:\\films", "file:///C:/films/a.ts"),
            Triple("C:\\films\\a.m3u8", "C:\\films", "C:\\films/a.ts"),
            Triple("//nas/films/a.m3u8", "//nas/films", "file://nas/films/a.ts"),
            Triple("//nas/films/one/a.m3u8", "//nas/films/one", "//nas/films/one/two/../a.ts"),
            Triple("//?/C:/films/a.m3u8", "//?/C:/films", "//?/C:/films/a.ts"),
        )) assertNotNull(FileInFolder(Empty, path, folder, Disk()).openRelated(uri), uri)
    }

    /** The path is relative or goes through a link, and the folder is written as it really is. */
    @Test
    fun aFolderWrittenInAnotherWayIsFound() = runTest {
        for (path in listOf("films/one/a.m3u8", "/link/one/a.m3u8", "../films/one/a.m3u8")) {
            val start = path.removeSuffix("one/a.m3u8")
            val disk = Disk { if (it.startsWith(start)) "/real/" + it.removePrefix(start).replace("one/../", "") else it }
            val reader = FileInFolder(Empty, path, "/real", disk)
            for (uri in listOf("${start}one/a.ts", "${start}two/a.ts", "${start}one/../two/a.ts")) assertNotNull(reader.openRelated(uri), "$path to $uri")
            refused(path, "/real", "${start}../etc/passwd", Disk { if (it == path) "/real/one/a.m3u8" else it })
        }
    }

    @Test
    fun aLinkOutOfTheFolderIsRefused() = runTest {
        val reader = FileInFolder(Empty, "/films/a.m3u8", "/films", Disk { if (it == "/films/link.ts") "/etc/passwd" else it })
        assertFailsWith<MediaIoException> { reader.openRelated("/films/link.ts") }
    }
}
