package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SegmentStoreEntry
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the readers of a player find in a download store (#680), over files in memory. */
class DownloadsTest {

    private val files = MemoryStoreFiles()
    private val uri = "https://cdn.example/film/seg-1.ts"
    private val body = ByteArray(100) { it.toByte() }

    private fun open(): SegmentStore =
        assertNotNull(directorySegmentStore(files, "/downloads", Long.MAX_VALUE), "the directory gave no store")

    private fun keep(store: SegmentStore, uri: String = this.uri): String {
        val name = Downloads(store, offline = false, uri).name(uri)
        store.open(name).use { entry ->
            entry.write(0).use { writer ->
                writer.write(body, 0, body.size)
                writer.publish()
            }
            entry.putRecord(
                StoredResponse(
                    location = uri, size = body.size.toLong(), ranged = true, contentType = "video/mp2t", entityTag = null,
                    lastModified = null, date = null, responseSeconds = 0, initialAgeSeconds = 0, statedLifetimeSeconds = null,
                    noCache = false,
                ).encode(),
            )
        }
        return name
    }

    /** [store], whose entries refuse every read while [failing] is true. */
    private class FailingReads(private val store: SegmentStore) : SegmentStore by store {
        var failing = false

        override fun open(name: String): SegmentStoreEntry {
            val entry = store.open(name)
            return object : SegmentStoreEntry by entry {
                override fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int {
                    if (failing) throw IllegalStateException("the file is protected while the phone is locked")
                    return entry.read(position, into, offset, length)
                }
            }
        }
    }

    @Test
    fun aFailedReadKeepsTheDownloadAndIsToldOnce() {
        val store = FailingReads(open())
        keep(store)
        val downloads = Downloads(store, offline = true, uri)
        val warnings = ArrayList<PlaybackWarning>()
        val into = ByteArray(100)
        val first = assertNotNull(downloads.find(uri)).second
        first.reportTo { warnings += it }
        store.failing = true
        assertEquals(0, first.read(0, into, 0, 100))
        assertEquals(0, first.read(0, into, 0, 100))
        first.close()
        assertIs<PlaybackWarning.SegmentStoreFailed>(warnings.single())

        store.failing = false
        val again = assertNotNull(downloads.find(uri), "one failed read deleted the downloaded segment").second
        assertEquals(100, again.read(0, into, 0, 100))
        assertContentEquals(body, into)
        again.close()
    }

    /** A file that does not open now may open later, unlike one that is shorter than its name says (#856). */
    @Test
    fun aPartThatDoesNotOpenAtTheStartIsKept() {
        open().use { keep(it) }
        files.unreadable = { it.endsWith(".span") }
        val locked = open()
        val _ = runCatching { Downloads(locked, offline = true, uri).find(uri)?.second?.close() }
        locked.close()
        files.unreadable = { false }
        open().use { store ->
            val spans = assertNotNull(Downloads(store, offline = true, uri).find(uri), "the downloaded part was deleted").second
            assertEquals(100, spans.read(0, ByteArray(100), 0, 100))
            spans.close()
        }
    }

    /** Notes in [store] that [item] is downloaded and is made of [names]. */
    private fun list(store: SegmentStore, item: MediaItem, names: List<String>) {
        val downloads = Downloads(store, offline = false, item.uri)
        downloads.list(names)
        store.open(downloads.stateName).use { it.putRecord(DownloadState(names.size, names.size, 100L * names.size).encode()) }
    }

    private val film = MediaItem("https://cdn.example/film.m3u8")

    @Test
    fun aStatusReadsOneRecordAndWritesNothing() {
        open().use { store -> list(store, film, List(500) { keep(store, "https://cdn.example/$it.ts") }) }
        open().use { store ->
            files.created = 0
            files.operations = 0
            assertEquals(DownloadProgress(500, 500, 50_000), KiteDownloads.status(film, store))
            assertEquals(0, files.created, "files written by one status")
            assertTrue(files.operations <= 10, "one status did ${files.operations} file operations")
        }
    }

    @Test
    fun aStoreOfManyDownloadsOpensAfterAFewReads() {
        open().use { store -> repeat(500) { keep(store, "https://cdn.example/$it.ts") } }
        files.operations = 0
        open().use { store ->
            assertTrue(files.operations <= 50, "the start did ${files.operations} file operations for 500 entries")
            val found = assertNotNull(Downloads(store, offline = true, uri).find("https://cdn.example/7.ts")).second
            assertEquals(100, found.read(0, ByteArray(100), 0, 100))
            found.close()
            assertEquals(50_000, store.sizeBytes, "the size counts what was not read yet")
            store.remove(Downloads(store, offline = true, uri).name("https://cdn.example/8.ts"))
            assertEquals(49_900, store.sizeBytes)
        }
        open().use { store ->
            assertNull(Downloads(store, offline = true, uri).find("https://cdn.example/8.ts"), "a removed download came back")
            store.clear()
        }
        open().use { assertEquals(0, it.sizeBytes, "a cleared download came back") }
    }

    @Test
    fun aSegmentThatTwoDownloadsShareGoesWithTheLastOne() = open().use { store ->
        val one = MediaItem("https://cdn.example/one.m3u8")
        val two = MediaItem("https://cdn.example/two.m3u8")
        val intro = keep(store, "https://cdn.example/intro.ts")
        list(store, one, listOf(intro, keep(store, "https://cdn.example/one-1.ts")))
        list(store, two, listOf(intro, keep(store, "https://cdn.example/two-1.ts")))
        assertEquals(listOf(one.uri, two.uri), KiteDownloads.items(store))
        KiteDownloads.remove(one, store)
        assertEquals(listOf(two.uri), KiteDownloads.items(store))
        val found = Downloads(store, offline = true, two.uri)
        assertNotNull(found.find("https://cdn.example/intro.ts"), "the second download lost the segment they share").second.close()
        assertNull(found.find("https://cdn.example/one-1.ts"), "a segment that nobody needs stayed")
        KiteDownloads.remove(two, store)
        assertEquals(emptyList(), KiteDownloads.items(store))
        assertEquals(0, store.sizeBytes)
    }

    /** The mark of a removal stands beside the directory, where a start that reads no entry still sees it (#1293). */
    @Test
    fun aDownloadRemovedWhileItIsReadDoesNotComeBackAfterACrash() {
        val first = open()
        val name = keep(first)
        val reader = first.open(name)
        first.remove(name)
        first.close()
        open().use { store ->
            assertNull(store.open(name).use { it.record })
            assertEquals(0, store.sizeBytes)
        }
        reader.close()
        assertTrue(files.files.keys.none { "/v1/" in it }, "files stayed: ${files.files.keys}")
    }
}
