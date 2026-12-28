package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.io.items
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The names in a folder of an NFS export, from a server in memory (#1566). */
class NfsFolderTest {

    private fun scripted(block: suspend (ScriptedNfsServer) -> Unit): Unit = runBlocking { ScriptedNfsServer().use { block(it) } }

    private suspend fun failureOf(address: String): PlaybackError.SourceUnavailable =
        assertIs<PlaybackError.SourceUnavailable>(assertFailsWith<PlaybackException> { NfsFolder(address).entries() }.error)

    @Test
    fun aLongFolderComesInPartsAndItsNamesPlay() = scripted { server ->
        val names = List(4_996) { "Épisode %04d.mkv".format(it) } + listOf("100% #1?.mkv", "a b+c&d.flac", "第2話 🎬.mkv", "Серия.mkv")
        names.forEachIndexed { index, name -> server.entries["show/$name"] = ByteArray(index % 7 + 1) { index.toByte() } }
        server.entries["show/inside/deep.mkv"] = ByteArray(3)
        val parts = NfsFolder(server.address("show")).parts().toList()
        assertTrue(parts.size > 10, "${parts.size} parts")
        val found = parts.flatten()
        assertEquals(names + "inside", found.map { it.name })
        assertEquals(1L, found[0].size)
        assertEquals(ScriptedNfsServer.CHANGED_SECONDS * 1000L + 500, found[0].changedAtMillis)
        for (index in listOf(0, 4_996, 4_997, 4_998, 4_999)) {
            assertNotNull(NfsMediaIoResolverProvider().create().resolve(found[index].uri)).use { file ->
                val bytes = ByteArray(16)
                assertContentEquals(server.entries["show/${names[index]}"] as ByteArray, bytes.copyOf(file.read(bytes, 0, 16)), names[index])
            }
        }
        assertNull(found[0].folder)
        val inside = found.last()
        assertNull(inside.size)
        assertEquals(listOf("deep.mkv"), assertNotNull(inside.folder).entries().map { it.name })
        assertEquals(5_000, NfsFolder(server.address("show")).items().size)
    }

    @Test
    fun aFolderThatRefusesSaysSo() = scripted { server ->
        server.entries["private/a.mkv"] = ByteArray(1)
        server.refuse = { procedure, path -> if (procedure == ScriptedNfsServer.READDIRPLUS && path == "/private") NfsStatus.ACCES else null }
        val refused = failureOf(server.address("private"))
        assertEquals("the server denied access to the folder for the user and group numbers the address claims", refused.detail)
        assertEquals(SourceFailureReason.NotAllowed, refused.reason)
        assertEquals("the export has no folder at that path", failureOf(server.address("nothing")).detail)
        assertEquals("the path names a file, not a folder", failureOf(server.address("private/a.mkv")).detail)
    }

    @Test
    fun aServerWithNoListOfPropertiesIsAskedForEachName() = scripted { server ->
        server.entries["a.mkv"] = ByteArray(5)
        server.entries["show/b.mkv"] = ByteArray(6)
        server.namesInAnswer = 1
        server.refuse = { procedure, _ -> if (procedure == ScriptedNfsServer.READDIRPLUS) NfsStatus.NOTSUPP else null }
        val found = NfsFolder(server.address("")).entries()
        assertEquals(listOf("a.mkv" to 5L, "show" to null), found.map { it.name to it.size })
    }

    @Test
    fun aLinkIsWhatItLeadsTo() = scripted { server ->
        server.entries["films/a.mkv"] = ByteArray(9)
        server.entries["list/latest.mkv"] = "../films/a.mkv"
        server.entries["list/all"] = "/media/films"
        server.entries["list/gone.mkv"] = "nowhere.mkv"
        server.entries["list/out.mkv"] = "/etc/passwd"
        val found = NfsFolder(server.address("list")).entries()
        assertEquals(listOf("latest.mkv", "all"), found.map { it.name })
        assertEquals(9L, found[0].size)
        assertEquals(listOf("a.mkv"), assertNotNull(found[1].folder).entries().map { it.name })
    }

    @Test
    fun aServerListsItsExports() = scripted { server ->
        server.entries["a.mkv"] = ByteArray(1)
        val root = server.address("").replace("/media/", "")
        server.exports = listOf("/media", "/srv/old films/")
        val exports = NfsFolder(root).entries()
        assertEquals(listOf("/media", "/srv/old films"), exports.map { it.name })
        assertTrue("/srv/old%20films?" in exports[1].uri, exports[1].uri)
        assertEquals(listOf("a.mkv"), assertNotNull(exports[0].folder).entries().map { it.name })
        // The whole server as one export is a folder at once.
        server.exports = listOf("/")
        assertEquals(listOf("a.mkv"), NfsFolder(root).entries().map { it.name })
    }

    @Test
    fun whoeverStopsReadingStopsTheServer() = scripted { server ->
        repeat(20_000) { server.entries["f$it.mkv"] = ByteArray(0) }
        server.namesInAnswer = 10
        assertEquals(8, NfsFolder(server.address("")).parts().first().size)
        val asked = server.calls.size
        assertTrue(asked < 500, "the server was asked $asked times")
        Thread.sleep(200)
        assertEquals(asked, server.calls.size)
    }

    @Test
    fun anotherAddressIsRefusedAtOnce() {
        for (address in listOf("smb://nas/a", "/films", "nfs://", "nfs://nas/a?color=red", "nfs://nas/../b")) {
            assertFailsWith<IllegalArgumentException>(address) { NfsFolder(address) }
        }
    }
}
