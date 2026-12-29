@file:OptIn(ExperimentalAtomicApi::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.SegmentStore
import io.github.yuroyami.kiteplayer.SegmentStoreEntry
import io.github.yuroyami.kiteplayer.SegmentStoreWriter
import io.github.yuroyami.kiteplayer.StoredAddressRule
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * What [openFileStore] answers: the store, or why there is none (#1271).
 */
public sealed interface FileStoreOpening {
    /** The store is open. Close [store] when the application is done with it. */
    public class Opened(public val store: SegmentStore) : FileStoreOpening

    /**
     * Another process uses the directory now, or this process uses it with another `maxBytes`. It
     * can be free later, so a background worker tries again after a while.
     */
    public object InUse : FileStoreOpening

    /** The directory could not be made or read. [cause] is the failure of the file system. */
    public class Failed(public val cause: Throwable) : FileStoreOpening

    /** This platform keeps no files for a store, as the web. */
    public object NoFiles : FileStoreOpening
}

/**
 * Opens a [SegmentStore] that keeps its entries as files in [directory], and says why when it
 * cannot (#1271). [fileSegmentStore] and [fileDownloadStore] open the same stores and answer null.
 *
 * One process can open one directory many times, such as once for a player and once for a
 * background worker. Each call answers a store of its own over the same files, and the directory
 * is free for another process when the last of them is closed. They must agree on [maxBytes].
 *
 * [maxBytes] is the most bytes of media a cache keeps. Without it nothing is ever evicted, which
 * is what a store of downloads needs. [namespace], [privateToOneAccount], [addressRule]
 * and [maxFileBytes] mean what they mean on [SegmentStore]. This call reads files, so make it off the main thread.
 */
public fun openFileStore(
    directory: String,
    maxBytes: Long = Long.MAX_VALUE,
    namespace: String = "",
    privateToOneAccount: Boolean = false,
    addressRule: StoredAddressRule? = null,
    maxFileBytes: Long = maxBytes / 2,
): FileStoreOpening {
    require(maxBytes > 0) { "maxBytes must be positive, was $maxBytes" }
    require(maxFileBytes >= 0) { "maxFileBytes must not be negative, was $maxFileBytes" }
    val files = platformStoreFiles() ?: return FileStoreOpening.NoFiles
    return OpenStores.open(files, directory.trimEnd('/').ifEmpty { "/" }, maxBytes, namespace, privateToOneAccount, addressRule, maxFileBytes)
}

/** The form from before the address rule, kept for compiled callers. */
@Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
public fun openFileStore(
    directory: String,
    maxBytes: Long = Long.MAX_VALUE,
    namespace: String = "",
    privateToOneAccount: Boolean = false,
): FileStoreOpening = openFileStore(directory, maxBytes, namespace, privateToOneAccount, addressRule = null)

/**
 * A [SegmentStore] that keeps its entries as files in [directory] (#547), or null when the
 * directory cannot be used: another process already uses it, the platform has no files, as on the
 * web, or the directory cannot be made. [openFileStore] says which. A player with no store
 * reads from the network, so a null here is safe to pass on.
 *
 * Give the store a directory of its own, such as a folder in the application's cache directory,
 * and close the store when the application is done with it. A second call in the same process
 * shares the open directory, as [openFileStore] describes. It removes what it does not know in
 * the part of the directory it writes.
 *
 * [maxBytes] is the most bytes of media the store keeps. When a new span would pass it, the store
 * removes the entries used longest ago that no reader holds, and it drops the new span when that
 * frees too little. [namespace] separates what is written for one use, such as one account, from
 * what is written for another over the same directory. Pass [privateToOneAccount] as true only
 * when every item played with this store belongs to one account: the store then also keeps the
 * answers to requests that carry a login or a cookie. [addressRule] is for a service that signs its
 * addresses anew each time. A plain file, such as one MP4 film, is kept when it has at most [maxFileBytes], which is half
 * of [maxBytes] unless you say otherwise, so that one film does not push everything else out (#1580).
 *
 * A span reaches its entry through a temporary file and a rename, so a reader never sees half of
 * one, and a store that starts over a directory whose last process died removes what was left
 * unfinished. This call reads every entry in the directory, so make it off the main thread.
 */
public fun fileSegmentStore(
    directory: String,
    maxBytes: Long,
    namespace: String = "",
    privateToOneAccount: Boolean = false,
    addressRule: StoredAddressRule? = null,
    maxFileBytes: Long = maxBytes / 2,
): SegmentStore? {
    return (openFileStore(directory, maxBytes, namespace, privateToOneAccount, addressRule, maxFileBytes) as? FileStoreOpening.Opened)?.store
}

/** The form from before the address rule, kept for compiled callers. */
@Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
public fun fileSegmentStore(
    directory: String,
    maxBytes: Long,
    namespace: String = "",
    privateToOneAccount: Boolean = false,
): SegmentStore? = fileSegmentStore(directory, maxBytes, namespace, privateToOneAccount, addressRule = null)

/**
 * A [SegmentStore] for [KiteDownloads] (#680) that keeps its entries as files in [directory] and
 * never evicts, or null where [fileSegmentStore] would answer null, as on the web, which has no
 * durable file store. A worker asks [openFileStore] instead, which says whether to try again. It holds what the app downloaded until the app removes it with
 * [KiteDownloads.remove], so give it a directory the system does not clear, unlike a cache
 * directory. Keep that directory out of the backups of the system too: on Android use
 * `noBackupFilesDir`, and on Apple platforms set `isExcludedFromBackup` on it (#1289). The guide in
 * `docs/offline-downloads.md` shows both. This call lists that directory and reads none of its files, and a download is read
 * when it is first used. [namespace] and [privateToOneAccount] mean what they mean on [SegmentStore].
 * Give an [addressRule] when the service signs its addresses anew each time.
 */
public fun fileDownloadStore(
    directory: String,
    namespace: String = "",
    privateToOneAccount: Boolean = false,
    addressRule: StoredAddressRule? = null,
): SegmentStore? = fileSegmentStore(directory, Long.MAX_VALUE, namespace, privateToOneAccount, addressRule)

/** The form from before the address rule, kept for compiled callers. */
@Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
public fun fileDownloadStore(
    directory: String,
    namespace: String = "",
    privateToOneAccount: Boolean = false,
): SegmentStore? = fileDownloadStore(directory, namespace, privateToOneAccount, addressRule = null)

/** [fileSegmentStore] over [files], which a test replaces. */
internal fun directorySegmentStore(
    files: StoreFiles,
    directory: String,
    maxBytes: Long,
    namespace: String = "",
    privateToOneAccount: Boolean = false,
    addressRule: StoredAddressRule? = null,
    maxFileBytes: Long = maxBytes / 2,
): SegmentStore? =
    (OpenStores.open(files, directory, maxBytes, namespace, privateToOneAccount, addressRule, maxFileBytes) as? FileStoreOpening.Opened)?.store

/**
 * The directories that this process has open. The lock file keeps other processes out, and would
 * keep out a second store of this one as well, so all of them share one (#1271).
 */
internal object OpenStores {
    private class Open(val files: StoreFiles, val directory: String, val maxBytes: Long, val store: DirectorySegmentStore) {
        var users = 0
    }

    private val lock = StoreLock()
    private val shared = ArrayList<Open>()

    fun open(files: StoreFiles, directory: String, maxBytes: Long, namespace: String, privateToOneAccount: Boolean, addressRule: StoredAddressRule? = null, maxFileBytes: Long = maxBytes / 2): FileStoreOpening =
        lock.withLock {
            val found = shared.firstOrNull { it.files === files && it.directory == directory } ?: try {
                files.makeDirectory(directory)
                val owned = files.lock("$directory/lock") ?: return@withLock FileStoreOpening.InUse
                val store = try {
                    DirectorySegmentStore(files, directory, maxBytes, owned)
                } catch (failure: Exception) {
                    owned.close()
                    throw failure
                }
                Open(files, directory, maxBytes, store).also { shared += it }
            } catch (failure: Exception) {
                return@withLock FileStoreOpening.Failed(failure)
            }
            if (found.maxBytes != maxBytes) return@withLock FileStoreOpening.InUse
            found.users++
            FileStoreOpening.Opened(SharedStore(found.store, namespace, privateToOneAccount, addressRule, maxFileBytes) { leave(found) })
        }

    private fun leave(from: Open) {
        lock.withLock {
            if (--from.users > 0) return
            shared -= from
            from.store.close()
        }
    }
}

/** One user's store over the [files] that several users of this process share (#1271). Closing it leaves the others open. */
private class SharedStore(
    private val files: DirectorySegmentStore,
    override val namespace: String,
    override val privateToOneAccount: Boolean,
    override val addressRule: StoredAddressRule?,
    override val maxFileBytes: Long,
    private val leave: () -> Unit,
) : SegmentStore, FreeSpace {
    private val closed = AtomicBoolean(false)

    private fun checkOpen() = check(!closed.load()) { "the segment store is closed" }

    override val sizeBytes: Long get() = files.sizeBytes

    override fun freeBytes(): Long? = files.freeBytes()

    override fun open(name: String): SegmentStoreEntry {
        checkOpen()
        return files.open(name) { closed.load() }
    }

    override fun remove(name: String) {
        checkOpen()
        files.remove(name)
    }

    override fun clear() {
        checkOpen()
        files.clear()
    }

    override fun close() {
        if (closed.compareAndSet(expectedValue = false, newValue = true)) leave()
    }
}

/** The files of this platform, or null where a store cannot keep any. */
internal expect fun platformStoreFiles(): StoreFiles?

/**
 * The file operations a [DirectorySegmentStore] needs. A path is absolute, with `/` between its
 * levels. Every member throws when the platform refuses the operation.
 */
internal interface StoreFiles {
    /** Takes [path] as a lock file for this process until the handle closes, or returns null when another holder has it. */
    fun lock(path: String): AutoCloseable?

    /** Makes [path] a directory, with every missing level above it. */
    fun makeDirectory(path: String)

    /** The names in the directory [path], or none when it does not exist. */
    fun list(path: String): List<String>

    /** The whole of the file [path], or null when it does not exist. */
    fun readAll(path: String): ByteArray?

    /** Reads up to [length] bytes of [path] from [position]. Returns how many, or -1 at its end. */
    fun read(path: String, position: Long, into: ByteArray, offset: Int, length: Int): Int

    /**
     * Opens [path] for reads at any position until the reader closes, so a run of reads in one
     * span opens it once rather than once a read (#872). The store may still delete the file
     * while it is open. This default opens it for each read, as [read] does.
     */
    fun openReader(path: String): StoreFileReader = object : StoreFileReader {
        override fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int =
            this@StoreFiles.read(path, position, into, offset, length)

        override fun close() = Unit
    }

    /** Starts [path] as a new, empty file. */
    fun create(path: String): StoreFileSink

    /** Moves [from] to [to] in one step, in place of any file there. */
    fun rename(from: String, to: String)

    /** Removes the file or the empty directory [path]. One that does not exist is left alone. */
    fun delete(path: String)

    /** How many bytes this app can still store where the directory [path] is, or null when that is not known. */
    fun freeBytes(path: String): Long? = null
}

/** A file open for reading, as [StoreFiles.openReader] gives it. */
internal interface StoreFileReader {
    /** Reads up to [length] bytes from [position]. Returns how many, or -1 at the end. */
    fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int

    fun close()
}

/**
 * Refuses a slice of [array] that does not lie wholly inside it (#849). The Apple files hand the
 * slice to fread and fwrite as a pointer and a count, so a slice past the array's end read or wrote
 * native memory after it; the JVM's files refuse one by their own checks, and now every store does
 * before its files see it.
 */
internal fun requireSlice(array: ByteArray, offset: Int, length: Int) {
    if (offset < 0 || length < 0 || offset > array.size - length) {
        throw IndexOutOfBoundsException("the slice at $offset of $length bytes does not lie inside an array of ${array.size}")
    }
}

/** A file being written. [close] reports a write that did not reach the disk. */
internal interface StoreFileSink {
    fun write(from: ByteArray, offset: Int, length: Int)

    fun close()
}

/**
 * The lock of a store and of a list of named addresses. A section can write a small file, rename
 * or delete, so a thread that waits for it sleeps and does not spin.
 */
internal class StoreLock : SynchronizedObject() {
    inline fun <T> withLock(block: () -> T): T = synchronized(this, block)
}

/**
 * The files behind every store of one directory. Each entry is a directory under `v1`, named by the digest
 * of the entry's name and a sequence number, and holds the record, one file for each span, and a
 * count that orders the entries by their last use.
 *
 * An entry that was removed while a reader held it keeps its directory, with a mark beside it,
 * until the reader closes, and a new entry of the same name starts in a new directory.
 *
 * A store that evicts needs the size and the last use of every entry, so it reads them all when it
 * starts. A store of downloads never evicts and can hold many thousands of entries, so it lists
 * their names only, and reads an entry when it is first used (#1293).
 */
internal class DirectorySegmentStore(
    private val files: StoreFiles,
    root: String,
    private val maxBytes: Long,
    private val owned: AutoCloseable,
) {

    private class Span(val start: Long, val length: Long, val file: String) {
        val end: Long get() = start + length
    }

    private class Resource(val key: String, val directory: String, val number: Long) {
        var record: ByteArray? = null
        val spans = ArrayList<Span>()
        var bytes = 0L
        var used = 0L
        var holders = 0
        var removed = false
        var onDisk = false
    }

    private val lock = StoreLock()
    private val base = "$root/$VERSION_DIRECTORY"
    private val live = HashMap<String, Resource>()

    /** The directories of an earlier process that were not read yet, by the key of their entry. */
    private val unread = HashMap<String, MutableList<String>>()

    private val evicts = maxBytes != Long.MAX_VALUE

    /** The bytes of every span on the disk, those of removed entries that a reader still holds included. */
    private var total = 0L

    /** The bytes of spans still being written, which count against [maxBytes] as well (#852). */
    private var writing = 0L
    private var useCount = 0L
    private var sequence = 0L
    private var closed = false

    init {
        files.makeDirectory(base)
        val names = files.list(base)
        val removed = names.filter { it.endsWith(REMOVED_SUFFIX) }
        for (mark in removed) deleteDirectory("$base/${mark.removeSuffix(REMOVED_SUFFIX)}")
        val gone = removed.mapTo(HashSet()) { it.removeSuffix(REMOVED_SUFFIX) } + removed
        for (name in names) if (name !in gone) notice(name)
        if (evicts) {
            lock.withLock {
                readAllEntries()
                makeRoom(0, keep = null)
            }
        }
    }

    fun freeBytes(): Long? = files.freeBytes(base)

    val sizeBytes: Long get() = lock.withLock {
        readAllEntries()
        total
    }

    /** The entry [name] for one user, whose own store [left] says is closed. */
    fun open(name: String, left: () -> Boolean): SegmentStoreEntry {
        val key = sha256Hex(name.encodeToByteArray())
        val resource = lock.withLock {
            check(!closed) { "the segment store is closed" }
            readEntry(key)
            val found = live.getOrPut(key) { (sequence++).let { Resource(key, "$base/$key.$it", it) } }
            found.holders++
            found.used = ++useCount
            found
        }
        if (evicts && resource.onDisk) {
            // Only the order of eviction reads this, so a write that fails loses nothing.
            val _ = runCatching { writeWhole("${resource.directory}/$USED_FILE", resource.used.toString().encodeToByteArray()) }
        }
        return Handle(resource, left)
    }

    fun remove(name: String) {
        val key = sha256Hex(name.encodeToByteArray())
        lock.withLock {
            check(!closed) { "the segment store is closed" }
            // What was never read has no reader, so its files go unread.
            unread.remove(key)?.forEach { deleteDirectory("$base/$it") }
            live.remove(key)?.let(::retire)
        }
    }

    fun clear() {
        lock.withLock {
            check(!closed) { "the segment store is closed" }
            unread.values.forEach { names -> names.forEach { deleteDirectory("$base/$it") } }
            unread.clear()
            val all = live.values.toList()
            live.clear()
            all.forEach(::retire)
        }
    }

    fun close() {
        val wasOpen = lock.withLock { !closed.also { closed = true } }
        if (wasOpen) owned.close()
    }

    /** Takes [resource] out of the store. Its files go now, or when its last holder closes. Called under [lock]. */
    private fun retire(resource: Resource) {
        resource.removed = true
        if (!resource.onDisk) return
        if (resource.holders == 0) {
            erase(resource)
        } else {
            // The mark outlives a crash, so the next start removes the directory.
            files.create(resource.directory + REMOVED_SUFFIX).close()
        }
    }

    /** Deletes the directory of [resource] and uncounts its bytes. Called under [lock]. */
    private fun erase(resource: Resource) {
        deleteDirectory(resource.directory)
        total -= resource.bytes
        resource.bytes = 0
        resource.spans.clear()
        resource.onDisk = false
    }

    private fun deleteDirectory(directory: String) {
        for (name in files.list(directory)) files.delete("$directory/$name")
        files.delete(directory)
        files.delete(directory + REMOVED_SUFFIX)
    }

    private fun release(resource: Resource) {
        lock.withLock {
            resource.holders--
            if (resource.holders > 0) return
            if (resource.removed) {
                if (resource.onDisk && !closed) erase(resource)
            } else if (!resource.onDisk && live[resource.key] === resource) {
                // Nothing was written, so the entry leaves no trace.
                live.remove(resource.key)
            }
        }
    }

    /**
     * Removes the entries used longest ago that nobody holds, until [needed] more bytes fit under
     * the limit. False when they do not fit even then. [keep] is never removed. Called under [lock].
     */
    private fun makeRoom(needed: Long, keep: Resource?): Boolean {
        if (needed > maxBytes) return false
        while (total + needed > maxBytes) {
            val oldest = live.values
                .filter { it.holders == 0 && it !== keep && it.onDisk }
                .minByOrNull { it.used } ?: return false
            live.remove(oldest.key)
            oldest.removed = true
            erase(oldest)
        }
        return true
    }

    /**
     * True when [path] holds exactly [length] bytes, the length its name gives. A span is renamed
     * into place without a sync, so after a power loss the name can survive while the bytes do
     * not, and trusting the name failed every later read of that span (#856). A file that does not
     * open now says nothing about its length, and it may open later, so its name is believed (#1458).
     */
    private fun holdsExactly(path: String, length: Long): Boolean = runCatching {
        val reader = files.openReader(path)
        try {
            val probe = ByteArray(2)
            reader.read(length - 1, probe, 0, 2) == 1
        } finally {
            reader.close()
        }
    }.getOrDefault(true)

    /** Notes the directory [name] of an earlier process for [readEntry], or removes what is not one. */
    private fun notice(name: String) {
        val key = name.substringBeforeLast('.')
        val number = name.substringAfterLast('.', "").toLongOrNull()
        if (number == null || key.isEmpty()) {
            deleteDirectory("$base/$name")
            return
        }
        sequence = maxOf(sequence, number + 1)
        unread.getOrPut(key) { ArrayList(1) } += name
    }

    /** Reads what an earlier process kept of the entry [key], the first time it is asked for. Called under [lock]. */
    private fun readEntry(key: String) {
        val names = unread[key] ?: return
        while (names.isNotEmpty()) {
            recover(names.last(), key)
            names.removeLast()
        }
        unread.remove(key)
    }

    /**
     * Reads every entry that was not read yet. One that cannot be read now stays on the disk and
     * is tried again when it is opened. Called under [lock].
     */
    private fun readAllEntries() {
        for (key in unread.keys.toList()) { val _ = runCatching { readEntry(key) } }
    }

    /** Reads the directory [name] of the entry [key] into the index, or removes it when it is not a whole entry. */
    private fun recover(name: String, key: String) {
        val directory = "$base/$name"
        val number = name.substringAfterLast('.').toLong()
        val found = files.list(directory)
        if (GONE_FILE in found) {
            deleteDirectory(directory)
            return
        }
        val resource = Resource(key, directory, number)
        resource.onDisk = true
        for (file in found) {
            when {
                file == RECORD_FILE -> resource.record = files.readAll("$directory/$file")
                file == USED_FILE -> if (evicts) {
                    resource.used = files.readAll("$directory/$file")?.decodeToString()?.trim()?.toLongOrNull() ?: 0
                }
                file.endsWith(SPAN_SUFFIX) -> {
                    val range = file.removeSuffix(SPAN_SUFFIX)
                    val start = range.substringBefore('-').toLongOrNull()
                    val length = range.substringAfter('-', "").toLongOrNull()
                    if (start == null || length == null || start < 0 || length <= 0 ||
                        !holdsExactly("$directory/$file", length)
                    ) {
                        files.delete("$directory/$file")
                    } else {
                        resource.spans += Span(start, length, file)
                        resource.bytes += length
                    }
                }
                // A temporary file is a write that its process never finished.
                else -> files.delete("$directory/$file")
            }
        }
        val other = live[key]
        if ((resource.record == null && resource.spans.isEmpty()) || (other != null && other.number > number)) {
            deleteDirectory(directory)
            return
        }
        if (other != null) {
            deleteDirectory(other.directory)
            total -= other.bytes
        }
        resource.spans.sortBy { it.start }
        useCount = maxOf(useCount, resource.used)
        total += resource.bytes
        live[key] = resource
    }

    /** Makes the directory of [resource] when it has none yet. Called under [lock]. */
    private fun materialize(resource: Resource) {
        if (resource.onDisk) return
        files.makeDirectory(resource.directory)
        resource.onDisk = true
        if (evicts) writeWhole("${resource.directory}/$USED_FILE", resource.used.toString().encodeToByteArray())
    }

    private fun writeWhole(path: String, bytes: ByteArray) {
        val sink = files.create(path)
        try {
            sink.write(bytes, 0, bytes.size)
        } finally {
            sink.close()
        }
    }

    private inner class Handle(private val resource: Resource, private val left: () -> Boolean) : SegmentStoreEntry {
        private val released = AtomicBoolean(false)

        override val record: ByteArray? get() = lock.withLock { resource.record }

        override fun putRecord(record: ByteArray) {
            lock.withLock {
                check(!closed && !left()) { "the segment store is closed" }
                if (resource.removed) return
                materialize(resource)
                val partial = "${resource.directory}/${sequence++}$TEMPORARY_SUFFIX"
                writeWhole(partial, record)
                files.rename(partial, "${resource.directory}/$RECORD_FILE")
                resource.record = record
            }
        }

        override fun spans(): List<LongRange> = lock.withLock { resource.spans.map { it.start until it.end } }

        override fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int {
            requireSlice(into, offset, length)
            if (length <= 0) return 0
            val span = lock.withLock {
                check(!closed && !left()) { "the segment store is closed" }
                resource.spans.firstOrNull { position >= it.start && position < it.end }
            } ?: return 0
            // The entry is held, so nothing removes this file while it is read.
            val count = minOf(length.toLong(), span.end - position).toInt()
            val read = spanReader("${resource.directory}/${span.file}").read(position - span.start, into, offset, count)
            check(read > 0) { "a stored span ended before its length" }
            return read
        }

        /**
         * The span file this handle last read, kept open while the reads stay in it (#872). Under
         * [readerLock], because a reader's close can come from another thread than its reads; the
         * read itself runs outside it, so a close never waits for one.
         */
        private var openPath: String? = null
        private var openReader: StoreFileReader? = null
        private val readerLock = SynchronizedObject()

        /** The reader of [path], the open one when the last read was in the same span. */
        private fun spanReader(path: String): StoreFileReader = synchronized(readerLock) {
            check(!released.load()) { "the stored entry is closed" }
            openReader?.let { reader -> if (openPath == path) return@synchronized reader }
            val _ = openReader?.let { runCatching { it.close() } }
            files.openReader(path).also {
                openReader = it
                openPath = path
            }
        }

        private fun closeSpanReader() {
            val reader = synchronized(readerLock) {
                openReader.also {
                    openReader = null
                    openPath = null
                }
            } ?: return
            val _ = runCatching { reader.close() }
        }

        override fun write(position: Long): SegmentStoreWriter {
            require(position >= 0) { "a span cannot start at $position" }
            return Writer(resource, position, left)
        }

        override fun close() {
            if (released.compareAndSet(expectedValue = false, newValue = true)) {
                closeSpanReader()
                release(resource)
            }
        }
    }

    private inner class Writer(
        private val resource: Resource,
        private val start: Long,
        private val left: () -> Boolean,
    ) : SegmentStoreWriter {
        private var sink: StoreFileSink? = null
        private var partial: String? = null
        private var length = 0L
        private var done = false

        /** True once the span passed the limit for bytes being written; it stores nothing more. */
        private var dropped = false

        /** The bytes this span holds against the limit for spans being written. */
        private var held = 0L

        override fun write(from: ByteArray, offset: Int, length: Int) {
            requireSlice(from, offset, length)
            check(!done) { "the span is already published or dropped" }
            if (length <= 0 || dropped) return
            // The bytes of spans still being written count against maxBytes too, all writers
            // together, or one long read filled the disk while sizeBytes said nothing (#852). A
            // span that would pass it is dropped, and its read goes on without storing.
            val admitted = lock.withLock {
                if (writing + length > maxBytes) {
                    false
                } else {
                    writing += length
                    held += length
                    true
                }
            }
            if (!admitted) {
                drop()
                return
            }
            val open = sink ?: run {
                val path = lock.withLock {
                    check(!closed && !left()) { "the segment store is closed" }
                    materialize(resource)
                    "${resource.directory}/${sequence++}$TEMPORARY_SUFFIX"
                }
                partial = path
                files.create(path).also { sink = it }
            }
            open.write(from, offset, length)
            this.length += length
        }

        /** Forgets the bytes this span holds back from the limit for spans being written. */
        private fun release() {
            if (held > 0) lock.withLock { writing -= held }
            held = 0
        }

        private fun drop() {
            dropped = true
            release()
            length = 0
            val path = partial ?: return
            partial = null
            val _ = runCatching { sink?.close() }
            sink = null
            val _ = runCatching { files.delete(path) }
        }

        override fun publish() {
            if (done) return
            done = true
            if (dropped) return
            release()
            val path = partial ?: return
            try {
                sink?.close()
            } catch (failure: Exception) {
                val _ = runCatching { files.delete(path) }
                throw failure
            }
            lock.withLock {
                val end = start + length
                val covered = resource.spans.any { it.start <= start && it.end >= end }
                // The entry itself is held by this writer's reader, so only others make room.
                if (closed || left() || resource.removed || covered || !makeRoom(length, keep = resource)) {
                    files.delete(path)
                    return
                }
                val name = "$start-$length$SPAN_SUFFIX"
                files.rename(path, "${resource.directory}/$name")
                // With one holder, which is this writer's, no reader is inside a span that this one covers.
                if (resource.holders == 1) {
                    val inside = resource.spans.filter { it.start >= start && it.end <= end }
                    for (span in inside) {
                        files.delete("${resource.directory}/${span.file}")
                        resource.spans -= span
                        resource.bytes -= span.length
                        total -= span.length
                    }
                }
                resource.spans += Span(start, length, name)
                resource.spans.sortBy { it.start }
                resource.bytes += length
                total += length
            }
        }

        override fun close() {
            if (done) return
            done = true
            if (dropped) return
            release()
            val path = partial ?: return
            val _ = runCatching { sink?.close() }
            val _ = runCatching { files.delete(path) }
        }
    }

    private companion object {
        /** The layout's version. A later layout takes another directory and leaves this one. */
        const val VERSION_DIRECTORY = "v1"
        const val RECORD_FILE = "record"
        const val USED_FILE = "used"

        /** How a store before #1293 marked an entry that was removed while it was held. */
        const val GONE_FILE = "gone"

        /** Ends the name of the mark that stands beside the directory of an entry removed while it was held. */
        const val REMOVED_SUFFIX = ".removed"
        const val SPAN_SUFFIX = ".span"
        const val TEMPORARY_SUFFIX = ".tmp"
    }
}
