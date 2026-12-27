package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.io.Connection
import io.github.yuroyami.kiteplayer.io.RemoteFile
import io.github.yuroyami.kiteplayer.io.connectTcp
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One file on an NFS version 3 export, open for reading (#1011). [open] finds the ports, mounts the
 * export that holds the address's path, looks the file up one part at a time and reads its size.
 * The NFS connection then stays open for [read].
 */
internal class NfsClient private constructor(
    private val nfs: RpcConnection,
    private val handle: ByteArray,
    override val fileSize: Long,
    /** The largest read the server takes, at most 1 MiB. */
    override val readChunk: Int,
    private val patience: Duration,
) : RemoteFile {

    override val data: ByteArray get() = nfs.record
    override var dataStart: Int = 0
        private set

    /** The server decides where the file ends, so one that has grown since the open reads on (#1482). */
    override suspend fun read(offset: Long, length: Int): Int = patiently(patience) {
        val asked = minOf(length, readChunk)
        val reader = nfs.call(NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, PROC_READ,
            XdrWriter().opaque(handle).u64(offset).u32(asked).toByteArray())
        val status = reader.u32()
        skipPostOpAttributes(reader)
        if (status != NfsStatus.OK) throw NfsStatusException(status, "read")
        reader.skip(8) // count, which the data's own length repeats, and whether the file ends there
        dataStart = reader.position + 4
        val count = reader.skipOpaque(asked)
        if (count == 0) -1 else count
    }

    override fun close() = nfs.close()

    companion object {
        /**
         * Finds, mounts and opens the file of [address]. While the server answers that the file is not
         * ready yet, it is asked again for [patience]. A test gives [dial] a recorded server.
         */
        suspend fun open(
            address: NfsAddress,
            connectTimeout: Duration = 10.seconds,
            responseTimeout: Duration = 10.seconds,
            patience: Duration = 30.seconds,
            dial: suspend (host: String, port: Int, timeout: Duration) -> Connection = ::connectTcp,
        ): NfsClient {
            suspend fun connect(port: Int) = RpcConnection.open(address.host, port, address.uid, address.gid, connectTimeout, responseTimeout, dial)

            var mountPort = address.mountPort
            var nfsPort = address.nfsPort
            if (mountPort == 0 || nfsPort == 0) {
                connect(NfsAddress.PORT_MAPPER).use { mapper ->
                    if (mountPort == 0) mountPort = portOf(mapper, NfsProtocol.MOUNT_PROGRAM, NfsProtocol.MOUNT_VERSION, "the mount service")
                    if (nfsPort == 0) nfsPort = portOf(mapper, NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, "NFS version 3")
                }
            }

            val mounted = connect(mountPort).use { mount -> mountExport(mount, address.path) }

            val nfs = connect(nfsPort)
            try {
                val handle = patiently(patience) { walk(nfs, mounted) }
                val (type, size) = patiently(patience) { attributes(nfs, handle) }
                when (type) {
                    TYPE_REGULAR -> Unit
                    TYPE_DIRECTORY -> throw NfsStatusException(NfsStatus.ISDIR, "open")
                    else -> throw NfsRefusedException("the path names something that is not a file")
                }
                return NfsClient(nfs, handle, size, largestRead(nfs, mounted.root), patience)
            } catch (failure: Throwable) {
                nfs.close()
                throw failure
            }
        }

        /**
         * Runs [request], and again each second while the server answers `NFS3ERR_JUKEBOX`, for at most
         * [patience]. A server answers so while it brings a file back from slow storage (#1263).
         */
        private suspend fun <T> patiently(patience: Duration, request: suspend () -> T): T {
            val started = TimeSource.Monotonic.markNow()
            while (true) {
                try {
                    return request()
                } catch (status: NfsStatusException) {
                    if (status.status != NfsStatus.JUKEBOX || started.elapsedNow() + JUKEBOX_WAIT > patience) throw status
                }
                delay(JUKEBOX_WAIT)
            }
        }

        /**
         * The handle of the file below the export. NFS leaves symbolic links to the client: the parts
         * of a link's target go in front of those that are left (#1263). An absolute target is a path
         * of the server, so it is followed when it lies in the same export.
         */
        private suspend fun walk(nfs: RpcConnection, mounted: Mounted): ByteArray {
            // The folders above the current place, for a `..` inside a link.
            val folders = ArrayList<ByteArray>()
            var place = mounted.root
            val left = ArrayDeque(mounted.rest)
            var links = 0
            while (left.isNotEmpty()) {
                val part = left.removeFirst()
                if (part == ".") continue
                if (part == "..") {
                    place = folders.removeLastOrNull() ?: throw NfsRefusedException(LEAVES)
                    continue
                }
                val found = lookup(nfs, place, part)
                if (attributes(nfs, found).first != TYPE_LINK) {
                    folders += place
                    place = found
                    continue
                }
                if (++links > MAX_LINKS) throw NfsRefusedException("the path goes through more than $MAX_LINKS symbolic links, so they may lead in a circle")
                var target = readLink(nfs, found)
                if (target.startsWith('/')) {
                    val export = mounted.export.trimEnd('/')
                    if (!target.startsWith("$export/")) throw NfsRefusedException(LEAVES)
                    target = target.removePrefix(export)
                    folders.clear()
                    place = mounted.root
                }
                left.addAll(0, target.split('/').filter { it.isNotEmpty() })
            }
            return place
        }

        private suspend fun readLink(nfs: RpcConnection, link: ByteArray): String {
            val reader = nfs.call(NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, PROC_READLINK, XdrWriter().opaque(link).toByteArray())
            val status = reader.u32()
            skipPostOpAttributes(reader)
            if (status != NfsStatus.OK) throw NfsStatusException(status, "symbolic link")
            return reader.string()
        }

        /** An export's [root] handle and the parts of the path that lie below it. */
        private class Mounted(val export: String, val root: ByteArray, val rest: List<String>)

        private suspend fun portOf(mapper: RpcConnection, program: Int, version: Int, name: String): Int {
            val reader = mapper.call(NfsProtocol.PORT_MAPPER_PROGRAM, NfsProtocol.PORT_MAPPER_VERSION, PMAP_GETPORT,
                XdrWriter().u32(program).u32(version).u32(PROTOCOL_TCP).u32(0).toByteArray())
            val port = reader.u32()
            if (port !in 1..65535) throw NfsRefusedException("the server's port mapper knows no $name over TCP")
            return port
        }

        /**
         * Mounts the export that holds [path], and answers its root handle with the parts of the
         * path that lie below it. The exports the server lists come first, longest first; a server
         * that lists none is asked for each folder of the path in turn, longest first.
         */
        private suspend fun mountExport(mount: RpcConnection, path: String): Mounted {
            // Only an answer that says there is no list is taken for one. A silence, a broken record or a
            // stop ends the open with its own reason (#1323).
            val offered = try {
                exports(mount)
            } catch (_: NfsStatusException) {
                emptyList()
            } catch (_: NfsRefusedException) {
                emptyList()
            }
            val listed = offered
                .filter { it == "/" || path == it.trimEnd('/') || path.startsWith(it.trimEnd('/') + "/") }
                .distinctBy { it.trimEnd('/') }
                .sortedByDescending { it.length }
            val candidates = listed.ifEmpty {
                val parts = path.split('/').filter { it.isNotEmpty() }
                (parts.size - 1 downTo 1).map { "/" + parts.take(it).joinToString("/") } + "/"
            }
            if (candidates.isEmpty()) throw NfsRefusedException("the server has no export that holds that path")
            var first: Exception? = null
            for (export in candidates) {
                val reader = mount.call(NfsProtocol.MOUNT_PROGRAM, NfsProtocol.MOUNT_VERSION, MOUNT_MNT, XdrWriter().string(export).toByteArray())
                val status = reader.u32()
                if (status == NfsStatus.OK) {
                    val handle = reader.opaque(MAX_HANDLE)
                    val rest = path.removePrefix(export.trimEnd('/')).split('/').filter { it.isNotEmpty() }
                    if (rest.isEmpty()) throw NfsStatusException(NfsStatus.ISDIR, "open")
                    return Mounted(export, handle, rest)
                }
                if (first == null) first = NfsStatusException(status, "mount")
            }
            throw first ?: NfsRefusedException("the server has no export that holds that path")
        }

        private suspend fun exports(mount: RpcConnection): List<String> {
            val reader = mount.call(NfsProtocol.MOUNT_PROGRAM, NfsProtocol.MOUNT_VERSION, MOUNT_EXPORT, ByteArray(0))
            val out = mutableListOf<String>()
            while (reader.bool()) {
                out += reader.string()
                while (reader.bool()) reader.string() // the hosts it is open to
            }
            return out
        }

        private suspend fun lookup(nfs: RpcConnection, directory: ByteArray, name: String): ByteArray {
            val reader = nfs.call(NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, PROC_LOOKUP,
                XdrWriter().opaque(directory).string(name).toByteArray())
            val status = reader.u32()
            if (status != NfsStatus.OK) throw NfsStatusException(status, "lookup")
            return reader.opaque(MAX_HANDLE)
        }

        /** The file's type and size, from GETATTR. */
        private suspend fun attributes(nfs: RpcConnection, handle: ByteArray): Pair<Int, Long> {
            val reader = nfs.call(NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, PROC_GETATTR, XdrWriter().opaque(handle).toByteArray())
            val status = reader.u32()
            if (status != NfsStatus.OK) throw NfsStatusException(status, "attributes")
            val type = reader.u32()
            reader.skip(16) // mode, nlink, uid, gid
            val size = reader.u64()
            if (size < 0) throw NfsProtocolException("the server gave the file a size of $size bytes")
            return type to size
        }

        /** The largest read FSINFO allows, at most 1 MiB, or 64 KiB when the server does not say. */
        private suspend fun largestRead(nfs: RpcConnection, root: ByteArray): Int {
            val reader = nfs.call(NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, PROC_FSINFO, XdrWriter().opaque(root).toByteArray())
            val status = reader.u32()
            skipPostOpAttributes(reader)
            if (status != NfsStatus.OK) return DEFAULT_READ
            val largest = reader.u32()
            return if (largest <= 0) DEFAULT_READ else minOf(largest, MAX_READ)
        }

        private fun skipPostOpAttributes(reader: XdrReader) {
            if (reader.bool()) reader.skip(FATTR3_SIZE)
        }

        private const val PMAP_GETPORT = 3
        private const val PROTOCOL_TCP = 6
        private const val MOUNT_MNT = 1
        private const val MOUNT_EXPORT = 5
        private const val PROC_GETATTR = 1
        private const val PROC_LOOKUP = 3
        private const val PROC_READLINK = 5
        private const val PROC_READ = 6
        private const val PROC_FSINFO = 19

        private const val TYPE_REGULAR = 1
        private const val TYPE_DIRECTORY = 2
        private const val TYPE_LINK = 5

        /** As many as Linux follows in one path. */
        private const val MAX_LINKS = 40
        private const val LEAVES = "a symbolic link in the path leads out of the export, where this reader cannot follow it"
        private val JUKEBOX_WAIT = 1.seconds
        private const val FATTR3_SIZE = 84
        private const val MAX_HANDLE = 64
        private const val MAX_READ = 1_048_576
        private const val DEFAULT_READ = 65_536
    }
}
