package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.PlaybackWarning
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SegmentStoreEntry
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/** What the readers of a player find in a download store (#680), over files in memory. */
class DownloadsTest {

    private val files = MemoryStoreFiles()
    private val uri = "https://cdn.example/film/seg-1.ts"
    private val body = ByteArray(100) { it.toByte() }

    private fun open(): SegmentStore =
        assertNotNull(directorySegmentStore(files, "/downloads", Long.MAX_VALUE), "the directory gave no store")

    private fun keep(store: SegmentStore) {
        store.open(Downloads(store, offline = false, uri).name(uri, emptyMap())).use { entry ->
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
        val first = assertNotNull(downloads.find(uri, emptyMap())).second
        first.reportTo { warnings += it }
        store.failing = true
        assertEquals(0, first.read(0, into, 0, 100))
        assertEquals(0, first.read(0, into, 0, 100))
        first.close()
        assertIs<PlaybackWarning.SegmentStoreFailed>(warnings.single())

        store.failing = false
        val again = assertNotNull(downloads.find(uri, emptyMap()), "one failed read deleted the downloaded segment").second
        assertEquals(100, again.read(0, into, 0, 100))
        assertContentEquals(body, into)
        again.close()
    }

    /** A file that does not open now may open later, unlike one that is shorter than its name says (#856). */
    @Test
    fun aPartThatDoesNotOpenAtTheStartIsKept() {
        open().use(::keep)
        files.unreadable = { it.endsWith(".span") }
        val locked = open()
        val _ = runCatching { Downloads(locked, offline = true, uri).find(uri, emptyMap())?.second?.close() }
        locked.close()
        files.unreadable = { false }
        open().use { store ->
            val spans = assertNotNull(Downloads(store, offline = true, uri).find(uri, emptyMap()), "the downloaded part was deleted").second
            assertEquals(100, spans.read(0, ByteArray(100), 0, 100))
            spans.close()
        }
    }
}
