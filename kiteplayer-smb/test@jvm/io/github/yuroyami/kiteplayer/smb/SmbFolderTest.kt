package io.github.yuroyami.kiteplayer.smb

import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.io.items
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The names in a folder of a share and the shares of a server, from a real Samba server (#1566). */
class SmbFolderTest {

    private fun withSamba(vararg extra: String, block: suspend (SambaServer) -> Unit): Unit = runBlocking {
        SambaServer.requireHere("SmbFolderTest")
        val folder = Files.createTempDirectory("kite-share").toFile()
        try {
            folder.setReadable(true, false)
            folder.setExecutable(true, false)
            SambaServer(folder, extra.toList()).use { block(it) }
        } finally {
            folder.deleteRecursively()
        }
    }

    private suspend fun failureOf(address: String): PlaybackError.SourceUnavailable {
        val failure = assertFailsWith<PlaybackException> { SmbFolder(address).entries() }
        assertFalse(SambaServer.PASSWORD in failure.stackTraceToString())
        return assertIs<PlaybackError.SourceUnavailable>(failure.error)
    }

    @Test
    fun aLongFolderComesInPartsAndItsNamesPlay() = withSamba("server signing = mandatory") { server ->
        val show = File(server.shareDir, "Show").also { it.mkdir() }
        val names = List(4_996) { "Episode %04d.mkv".format(it) } + listOf("100% #1.mkv", "a b+c&d.flac", "\u7b2c2\u8a71 \ud83c\udfac.mkv", "Caf\u00e9.mkv")
        names.forEachIndexed { index, name -> Files.write(utf8Path(show, name), ByteArray(index % 7 + 1) { index.toByte() }) }
        File(show, "inside").mkdir()
        File(show, "inside/deep.mkv").writeText("x")
        val address = server.address("Show")
        val parts = SmbFolder(address).parts().toList()
        assertTrue(parts.size > 5, "${parts.size} parts")
        val found = parts.flatten().associateBy { it.name }
        assertEquals((names + "inside").toSet(), found.keys)
        for (index in listOf(0, 4_996, 4_997, 4_998, 4_999)) {
            val entry = found.getValue(names[index])
            assertEquals(index % 7 + 1L, entry.size)
            assertTrue(kotlin.math.abs(System.currentTimeMillis() - checkNotNull(entry.changedAtMillis)) < 600_000, "changed at ${entry.changedAtMillis}")
            assertNotNull(SmbMediaIoResolverProvider().create().resolve(entry.uri)).use { file ->
                val bytes = ByteArray(16)
                assertContentEquals(ByteArray(index % 7 + 1) { index.toByte() }, bytes.copyOf(file.read(bytes, 0, 16)), names[index])
            }
        }
        val inside = found.getValue("inside")
        assertNull(inside.size)
        assertEquals(listOf("deep.mkv"), assertNotNull(inside.folder).entries().map { it.name })
        assertEquals(5_000, SmbFolder(address).items().size)
        assertTrue(SmbFolder(address).parts().first().size < 5_000)
        assertFalse(SambaServer.PASSWORD in inside.toString() || SambaServer.PASSWORD in inside.folder.toString())
    }

    @Test
    fun theFolderOfTheShareItselfIsRead() = withSamba { server ->
        File(server.shareDir, "a.mkv").writeText("abc")
        assertEquals(listOf("a.mkv"), SmbFolder(server.address("")).entries().map { it.name })
        assertEquals(listOf("a.mkv"), SmbFolder(server.address("", user = null).trimEnd('/')).entries().map { it.name })
    }

    @Test
    fun aFolderThatCannotBeReadSaysWhy() = withSamba { server ->
        File(server.shareDir, "a.mkv").writeText("abc")
        File(server.shareDir, "private").mkdir()
        Files.setPosixFilePermissions(File(server.shareDir, "private").toPath(), emptySet())
        val refused = failureOf(server.address("private", user = null))
        assertEquals("the server denied access to the folder", refused.detail)
        assertEquals(SourceFailureReason.NotAllowed, refused.reason)
        assertEquals("the share has no folder at that path", failureOf(server.address("nothing")).detail)
        assertEquals("the path names a file, not a folder", failureOf(server.address("a.mkv")).detail)
        assertEquals("the server refused the user name or password", failureOf(server.address("", password = "wrong")).detail)
    }

    private suspend fun assertShares(server: SambaServer, expected: Set<String>) {
        for (user in listOf(server.user, null)) {
            val shares = SmbFolder(server.address("", user).substringBefore("/media")).entries()
            assertEquals(expected, shares.map { it.name }.toSet())
            val media = shares.single { it.name == "media" }
            assertEquals(listOf("a.mkv"), assertNotNull(media.folder).entries().map { it.name })
        }
    }

    @Test
    fun aServerListsItsShares() {
        // Enough of them that the answer comes in several pieces.
        val many = List(400) { "Films number $it" }
        val lines = many.flatMap { listOf("[$it]", "path = /tmp", "comment = Odd $it", "guest ok = yes") } + listOf("[secret$]", "path = /tmp")
        withSamba(*lines.toTypedArray()) { server ->
            File(server.shareDir, "a.mkv").writeText("abc")
            assertShares(server, (many + "media").toSet())
        }
    }

    @Test
    fun everyVersionListsItsShares() {
        for (version in listOf("SMB2_10", "SMB3_00", "SMB3_11")) {
            withSamba("server max protocol = $version", "server signing = mandatory") { server ->
                File(server.shareDir, "a.mkv").writeText("abc")
                assertShares(server, setOf("media"))
            }
        }
        withSamba("server smb encrypt = required") { server ->
            assertEquals(listOf("media"), SmbFolder(server.address("").substringBefore("/media")).entries().map { it.name })
        }
    }

    @Test
    fun anotherAddressIsRefusedAtOnce() {
        for (address in listOf("nfs://nas/a", "/films", "smb://", "smb://nas/a?color=red", "smb://nas/a/../b")) {
            assertFailsWith<IllegalArgumentException>(address) { SmbFolder(address) }
        }
    }

    /** The path of [name] whatever the locale of the test's process is: the bytes of a name on Linux are UTF-8. */
    private fun utf8Path(folder: File, name: String) = java.nio.file.Path.of(java.net.URI("file://${folder.path}/" + java.net.URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20")))
}
