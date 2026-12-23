package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SegmentStoreEntry

/**
 * What [KiteDownloads] put in [store] for the item at [itemUri] (#680), as the readers of a player
 * see it. Each resource is one entry holding the whole response from byte 0 and a [StoredResponse]
 * record. A resource is complete once its record is written, which happens after its bytes are
 * published.
 *
 * With [offline], a resource that is not complete fails the open rather than reach the network.
 */
internal class Downloads(val store: SegmentStore, val offline: Boolean, val itemUri: String) {
    private val reuse = SegmentReuse(store)

    /**
     * The name of the entry for [uri]: its address without a login. The login of the item does not
     * count, unlike in a playback cache, or a download is lost when its token changes (#1093).
     */
    fun name(uri: String): String = reuse.entryName(basicLogin(uri)?.uri ?: uri, emptyMap(), emptyList())

    /**
     * The record and the stored bytes of [uri], when it is complete, or null. The caller closes
     * the spans, which a reader does when it closes.
     */
    fun find(uri: String): Pair<StoredResponse, StoredSpans>? {
        val name = name(uri)
        val entry = try {
            store.open(name)
        } catch (_: Exception) {
            return null
        }
        val record = completeRecord(entry)
        if (record == null) {
            val _ = runCatching { entry.close() }
            return null
        }
        return record to StoredSpans(reuse, name, entry, sink = {}, keeps = true)
    }

    /** What an offline player's request for [uri] ends with, instead of a request. */
    fun missing(uri: String) = PlaybackException(PlaybackError.NotDownloaded(itemUri, uri))

    /** True when an open of [uri] answers from here, by its bytes or, when [offline], by refusing. */
    fun mayAnswer(uri: String): Boolean {
        if (offline) return true
        val found = find(uri) ?: return false
        found.second.close()
        return true
    }

    /** The name of the entry that lists every resource of this download. */
    val listName: String get() = own("download")

    /** The name of the entry that says how far this download has come. */
    val stateName: String get() = own("download state")

    private fun own(kind: String): String =
        sha256Hex(listOf(kind, store.namespace, itemUri).joinToString("\u0000").encodeToByteArray())

    /** The names that the list of this download holds, or none when it has no list. */
    fun listed(): List<String> = store.open(listName).use { entry -> entry.record?.let(::decodeList) }.orEmpty()

    /** Writes the list of this download, and adds its item to those of the store. */
    fun list(names: List<String>) = indexLock.withLock {
        store.open(listName).use { it.putRecord(encodeList(names)) }
        val items = items(store)
        if (itemUri !in items) putItems(items + itemUri)
    }

    /** Removes this download, and each of its resources that no other download of the store lists (#1277). */
    fun remove() = indexLock.withLock {
        val items = items(store)
        val names = listed()
        if (names.isNotEmpty()) {
            val needed = HashSet<String>()
            for (other in items) if (other != itemUri) needed += Downloads(store, offline = false, other).listed()
            for (name in names) if (name !in needed) store.remove(name)
        }
        store.remove(listName)
        store.remove(stateName)
        if (itemUri in items) putItems(items - itemUri)
    }

    private fun putItems(items: List<String>) {
        if (items.isEmpty()) return store.remove(indexName(store))
        store.open(indexName(store)).use { it.putRecord((listOf(INDEX_HEADER) + items).joinToString("\n").encodeToByteArray()) }
    }

    companion object {
        private const val LIST_HEADER = "kite-download 1"
        private const val INDEX_HEADER = "kite-downloads 1"

        /**
         * Held while a list or the index changes. Two stores of one process can share a directory,
         * so it belongs to the process and not to a store.
         */
        private val indexLock = StoreLock()

        private fun indexName(store: SegmentStore): String =
            sha256Hex(listOf("downloads", store.namespace).joinToString("\u0000").encodeToByteArray())

        /** The addresses of the items that [store] holds a download of, in the order they were first listed. */
        fun items(store: SegmentStore): List<String> {
            val lines = store.open(indexName(store)).use { it.record }?.decodeToString()?.split('\n').orEmpty()
            return if (lines.firstOrNull() == INDEX_HEADER) lines.drop(1).filter { it.isNotEmpty() } else emptyList()
        }

        /** The record of [entry] when every byte of its resource is stored, or null. */
        fun completeRecord(entry: SegmentStoreEntry): StoredResponse? {
            val record = runCatching { entry.record?.let(StoredResponse::decode) }.getOrNull() ?: return null
            if (record.size == 0L) return record
            val whole = runCatching { entry.spans().any { it.first == 0L && it.last + 1 >= record.size } }.getOrDefault(false)
            return record.takeIf { whole }
        }

        /** [names] as the record of the list entry. */
        fun encodeList(names: List<String>): ByteArray = (listOf(LIST_HEADER) + names).joinToString("\n").encodeToByteArray()

        /** The names in a list entry's record, or null when it is not one. */
        fun decodeList(record: ByteArray): List<String>? {
            val lines = record.decodeToString().split('\n')
            if (lines.firstOrNull() != LIST_HEADER) return null
            return lines.drop(1).filter { it.isNotEmpty() }
        }
    }
}

/**
 * How far a download has come, in an entry of its own beside the list of its resources, so a
 * status reads one small record and not one for each segment (#1293).
 */
internal class DownloadState(val done: Int, val total: Int, val bytes: Long) {
    fun encode(): ByteArray = "$HEADER\ndone=$done\ntotal=$total\nbytes=$bytes".encodeToByteArray()

    companion object {
        private const val HEADER = "kite-download-state 1"

        fun decode(record: ByteArray): DownloadState? {
            val lines = record.decodeToString().split('\n')
            if (lines.firstOrNull() != HEADER) return null
            val values = lines.drop(1).associate { it.substringBefore('=') to it.substringAfter('=', "") }
            return DownloadState(
                done = values["done"]?.toIntOrNull() ?: return null,
                total = values["total"]?.toIntOrNull() ?: return null,
                bytes = values["bytes"]?.toLongOrNull() ?: return null,
            )
        }
    }
}

/** The store of an offline player with no download store: it holds nothing, so every open is refused (#680). */
internal object NoDownloads : SegmentStore {
    override val namespace: String get() = ""
    override val privateToOneAccount: Boolean get() = false
    override val sizeBytes: Long get() = 0

    override fun open(name: String): SegmentStoreEntry = object : SegmentStoreEntry {
        override val record: ByteArray? get() = null
        override fun putRecord(record: ByteArray) = throw UnsupportedOperationException("no download store")
        override fun spans(): List<LongRange> = emptyList()
        override fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int = 0
        override fun write(position: Long): io.github.yuroyami.kiteplayer.SegmentStoreWriter = throw UnsupportedOperationException("no download store")
        override fun close() {}
    }

    override fun remove(name: String) {}
    override fun clear() {}
    override fun close() {}
}
