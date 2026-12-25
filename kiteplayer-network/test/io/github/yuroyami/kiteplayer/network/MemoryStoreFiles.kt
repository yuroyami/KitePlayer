package io.github.yuroyami.kiteplayer.network

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * The files of a segment store kept in memory, for tests on every target. [failing] makes every
 * operation throw, as a disk that went away does. Several threads may use it at once, as a disk.
 */
internal class MemoryStoreFiles : StoreFiles {
    val files = HashMap<String, ByteArray>()
    private val directories = HashSet<String>()
    private val locks = HashSet<String>()
    private val guard = SynchronizedObject()
    var failing = false

    /** The files that do not open for a read, as one that the system protects for now. */
    var unreadable: (String) -> Boolean = { false }

    /** How many bytes the disk takes before a write fails. */
    var room = Long.MAX_VALUE

    /** How many operations reached the files, and how many files were created. */
    var operations = 0
    var created = 0

    /** Runs one operation of the disk, alone. */
    private inline fun <T> operation(block: () -> T): T = synchronized(guard) {
        operations++
        if (failing) throw IllegalStateException("the disk is gone")
        block()
    }

    override fun lock(path: String): AutoCloseable? = operation {
        if (locks.add(path)) AutoCloseable { synchronized(guard) { locks -= path } } else null
    }

    override fun makeDirectory(path: String) = operation {
        var end = path.indexOf('/', 1)
        while (end > 0) {
            directories += path.substring(0, end)
            end = path.indexOf('/', end + 1)
        }
        directories += path
    }

    override fun list(path: String): List<String> = operation {
        val prefix = "$path/"
        (files.keys + directories)
            .filter { it.startsWith(prefix) && '/' !in it.substring(prefix.length) }
            .map { it.substring(prefix.length) }
    }

    override fun readAll(path: String): ByteArray? = operation {
        if (unreadable(path)) throw IllegalStateException("$path does not open")
        files[path]
    }

    override fun read(path: String, position: Long, into: ByteArray, offset: Int, length: Int): Int = operation {
        if (unreadable(path)) throw IllegalStateException("$path does not open")
        val bytes = files[path] ?: throw IllegalStateException("no file $path")
        if (position >= bytes.size) return@operation -1
        val count = minOf(length, bytes.size - position.toInt())
        bytes.copyInto(into, offset, position.toInt(), position.toInt() + count)
        count
    }

    /** How many readers [openReader] opened, and how many are open now. */
    var readersOpened = 0
    var readersOpen = 0

    override fun openReader(path: String): StoreFileReader = operation {
        readersOpened++
        readersOpen++
        object : StoreFileReader {
            private var closed = false

            override fun read(position: Long, into: ByteArray, offset: Int, length: Int): Int {
                check(!closed) { "the reader of $path is closed" }
                return this@MemoryStoreFiles.read(path, position, into, offset, length)
            }

            override fun close() = synchronized(guard) {
                if (!closed) readersOpen--
                closed = true
            }
        }
    }

    override fun create(path: String): StoreFileSink = operation {
        created++
        files[path] = ByteArray(0)
        object : StoreFileSink {
            override fun write(from: ByteArray, offset: Int, length: Int) = operation {
                room -= length
                if (room < 0) throw IllegalStateException("No space left on device")
                files[path] = files.getValue(path) + from.copyOfRange(offset, offset + length)
            }

            override fun close() = operation { }
        }
    }

    override fun rename(from: String, to: String) = operation {
        files[to] = files.remove(from) ?: throw IllegalStateException("no file $from")
    }

    override fun delete(path: String) = operation {
        files -= path
        directories -= path
    }
}
