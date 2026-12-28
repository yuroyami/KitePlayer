package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SegmentStoreEntry
import io.github.yuroyami.kiteplayer.SegmentStoreWriter

/**
 * What [KiteDownloads] put in [store] for the item at [itemUri] (#680), as the readers of a player
 * see it. Each resource is one entry holding the response in touching spans from byte 0 and a
 * [StoredResponse] record. A resource is complete once its spans reach the size in its record.
 *
 * With [offline], a resource that is not complete fails the open rather than reach the network.
 */
internal class Downloads(val store: SegmentStore, val offline: Boolean, val itemUri: String) {
    private val reuse = SegmentReuse(store)

    /** The item's address without a login, under which the store keeps this download. One that an older version kept with its login stays there. */
    private val key: String by lazy {
        val bare = withoutLogin(itemUri)
        when {
            // The address that the first download of it had, with another signature (#1761).
            store.addressRule != null -> store.nameOf(bare).let { name -> items(store).firstOrNull { store.nameOf(it) == name } } ?: bare
            bare != itemUri && itemUri in items(store) -> itemUri
            else -> bare
        }
    }

    /** An address that is read from the network although it is stored, or null (#1118). */
    var refetched: String? = null

    /** Reads everything from the network, because the stored playlists name addresses whose signature is over (#1761). */
    var refetchesAll: Boolean = false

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
        if (refetchesAll || uri == refetched) return null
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

    /**
     * What an offline player's request for [uri] ends with, instead of a request. A segment that the
     * server did not have fails as it does online, so the player skips it with a warning (#1873).
     */
    fun missing(uri: String): Exception =
        if (runCatching { isGone(name(uri)) }.getOrDefault(false)) {
            KtorMediaIoException("the server did not have ${shownUri(uri)} when it was downloaded", retryable = false, gone = true)
        } else {
            PlaybackException(PlaybackError.NotDownloaded(itemUri, uri))
        }

    /** Notes in the entry [name] that the server does not have it. The next download asks for it again. */
    fun putGone(name: String) {
        store.remove(name)
        store.open(name).use { it.putRecord(GONE.encodeToByteArray()) }
    }

    private fun isGone(name: String): Boolean = store.open(name).use { it.record?.decodeToString() == GONE }

    /** True when an open of [uri] answers from here, by its bytes or, when [offline], by refusing. */
    fun mayAnswer(uri: String): Boolean {
        return offline || holds(uri)
    }

    /** True when [uri] is stored whole. */
    fun holds(uri: String): Boolean {
        val found = find(basicLogin(uri)?.uri ?: uri) ?: return false
        found.second.close()
        return true
    }

    /** The name of the entry that lists every resource of this download. */
    val listName: String get() = own("download")

    /** The name of the entry that says how far this download has come. */
    val stateName: String get() = own("download state")

    private val detailsName: String get() = own("download item")

    /** What the app said of the item, or null for a download of an older version. */
    fun item(): MediaItem? = store.open(detailsName).use { entry -> entry.record?.let(KeptItem::decode) }

    /** Keeps what [item] says of itself. */
    fun keep(item: MediaItem) = store.open(detailsName).use { it.putRecord(KeptItem.encode(item)) }

    private fun own(kind: String): String =
        sha256Hex(listOf(kind, store.namespace, key).joinToString("\u0000").encodeToByteArray())

    /** How far this download has come, or null when it never started. */
    fun state(): DownloadState? = store.open(stateName).use { entry -> entry.record?.let(DownloadState::decode) }

    /** The names that the list of this download holds, or none when it has no list. */
    fun listed(): List<String> = store.open(listName).use { entry -> entry.record?.let(::decodeList) }.orEmpty()

    /** Writes the list of this download, and adds its item to those of the store. */
    fun list(names: List<String>) = indexLock.withLock {
        store.open(listName).use { it.putRecord(encodeList(names)) }
        val items = items(store)
        if (key !in items) putItems(items + key)
    }

    /** Cuts the list of this download down to [names], and removes the resources that only the rest of it needed. */
    fun keepOnly(names: Set<String>) = indexLock.withLock {
        val unneeded = listed().filter { it !in names }
        if (unneeded.isEmpty()) return@withLock
        drop(unneeded, items(store))
        store.open(listName).use { it.putRecord(encodeList(names.toList())) }
    }

    /** Removes each of [names] that no other download among [items] lists (#1277). Called under [indexLock]. */
    private fun drop(names: List<String>, items: List<String>) {
        if (names.isEmpty()) return
        val needed = HashSet<String>()
        for (other in items) if (other != key) needed += Downloads(store, offline = false, other).listed()
        for (name in names) if (name !in needed) store.remove(name)
    }

    /** Removes this download, and each of its resources that no other download of the store lists (#1277). */
    fun remove() = indexLock.withLock {
        val items = items(store)
        drop(listed(), items)
        store.remove(listName)
        store.remove(stateName)
        store.remove(detailsName)
        if (key in items) putItems(items - key)
    }

    private fun putItems(items: List<String>) {
        if (items.isEmpty()) return store.remove(indexName(store))
        store.open(indexName(store)).use { it.putRecord((listOf(INDEX_HEADER) + items).joinToString("\n").encodeToByteArray()) }
    }

    companion object {
        private const val LIST_HEADER = "kite-download 1"
        private const val GONE = "kite-gone 1"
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
            return record.takeIf { runCatching { endOfRun(entry.spans()) >= record.size }.getOrDefault(false) }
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

/** The languages that a download took, as the stream writes them, and those asked for that it does not have (#1883). */
internal class DownloadLanguages(
    val audio: List<String> = emptyList(),
    val subtitles: List<String> = emptyList(),
    val missingAudio: List<String> = emptyList(),
    val missingSubtitles: List<String> = emptyList(),
) {
    /** Each list by the name that the state of a download keeps it under. */
    fun lists() = listOf("audio" to audio, "subtitles" to subtitles, "missingAudio" to missingAudio, "missingSubtitles" to missingSubtitles)

    companion object {
        fun of(list: (String) -> List<String>) =
            DownloadLanguages(list("audio"), list("subtitles"), list("missingAudio"), list("missingSubtitles"))
    }
}

/**
 * How far a download has come, in an entry of its own beside the list of its resources, so a
 * status reads one small record and not one for each segment (#1293).
 */
internal class DownloadState(
    val done: Int,
    val total: Int,
    val bytes: Long,
    /** What the download was asked to take, as [DownloadSelection.key] writes it, so another choice is noticed (#1118). */
    val selection: String = "",
    val expected: Long? = null,
    /** How many segments the server did not have (#1873). */
    val missing: Int = 0,
    val languages: DownloadLanguages = DownloadLanguages(),
    /** Whether the stream has a picture that was not taken (#1886). */
    val pictureLeftOut: Boolean = false,
    /** How long the playlist or the manifest says that the item is (#1725). */
    val durationMicros: Long? = null,
) {
    fun encode(): ByteArray =
        ("$HEADER\ndone=$done\ntotal=$total\nbytes=$bytes\nexpected=${expected ?: ""}\nselection=$selection\nmissing=$missing" +
            languages.lists().joinToString("") { (key, list) -> "\n$key=" + list.joinToString(",") { it.replace(Regex("[,\\s]"), "") } } +
            (if (pictureLeftOut) "\npictureLeftOut=1" else "") + (durationMicros?.let { "\nduration=$it" } ?: ""))
            .encodeToByteArray()

    /** What was counted as an app reads it. */
    fun progress() = DownloadProgress(
        done, total, bytes, expected, missing,
        languages.audio, languages.subtitles, languages.missingAudio, languages.missingSubtitles, pictureLeftOut,
    )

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
                selection = values["selection"].orEmpty(),
                expected = values["expected"]?.toLongOrNull(),
                missing = values["missing"]?.toIntOrNull() ?: 0,
                languages = DownloadLanguages.of { key -> values[key].orEmpty().split(',').filter { it.isNotEmpty() } },
                pictureLeftOut = values["pictureLeftOut"] == "1",
                durationMicros = values["duration"]?.toLongOrNull(),
            )
        }
    }
}

/**
 * [store] for one download, whose failures are [PlaybackError.StoreFailed] of the item at [uri]. A
 * failure of the server then never looks like a full disk, or the other way round (#1286).
 */
internal class ReportingStore(private val store: SegmentStore, private val uri: String) : SegmentStore by store {
    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (failure: Exception) {
        throw PlaybackException(PlaybackError.StoreFailed(uri, failure, failure.message ?: failure.toString()))
    }

    override fun open(name: String): SegmentStoreEntry = Entry(guarded { store.open(name) })

    override fun remove(name: String) = guarded { store.remove(name) }

    private inner class Entry(private val entry: SegmentStoreEntry) : SegmentStoreEntry by entry {
        override val record: ByteArray? get() = guarded { entry.record }
        override fun putRecord(record: ByteArray) = guarded { entry.putRecord(record) }
        override fun spans(): List<LongRange> = guarded { entry.spans() }
        override fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int =
            guarded { entry.read(position, into, offset, length) }
        override fun write(position: Long): SegmentStoreWriter = Writer(guarded { entry.write(position) })
    }

    private inner class Writer(private val writer: SegmentStoreWriter) : SegmentStoreWriter by writer {
        override fun write(from: ByteArray, offset: Int, length: Int) = guarded { writer.write(from, offset, length) }
        override fun publish() = guarded { writer.publish() }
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
