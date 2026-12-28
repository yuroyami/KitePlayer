package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.io.Connection
import io.github.yuroyami.kiteplayer.io.RemoteFile
import io.github.yuroyami.kiteplayer.io.ShareName
import io.github.yuroyami.kiteplayer.io.connectTcp
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The request that reads a folder, as an [NfsStatusException] names it. */
internal const val FOLDER_STEP: String = "folder"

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
            val (nfs, mounted) = connected(address, connectTimeout, responseTimeout, dial) { mount -> mountExport(mount, address.path, folder = false) }
            try {
                val handle = patiently(patience) { walk(nfs, mounted) }
                val found = patiently(patience) { attributes(nfs, handle) }
                when (found.type) {
                    TYPE_REGULAR -> Unit
                    TYPE_DIRECTORY -> throw NfsStatusException(NfsStatus.ISDIR, "open")
                    else -> throw NfsRefusedException("the path names something that is not a file")
                }
                return NfsClient(nfs, handle, found.size, largestRead(nfs, mounted.root), patience)
            } catch (failure: Throwable) {
                nfs.close()
                throw failure
            }
        }

        /**
         * Gives [found] the names in the folder of [address], in the parts that the server sends, or the
         * server's exports when the address names no path and none of them is `/` (#1566).
         */
        suspend fun list(
            address: NfsAddress,
            connectTimeout: Duration = 10.seconds,
            responseTimeout: Duration = 10.seconds,
            patience: Duration = 30.seconds,
            dial: suspend (host: String, port: Int, timeout: Duration) -> Connection = ::connectTcp,
            found: suspend (List<ShareName>) -> Unit,
        ) {
            var exports = emptyList<String>()
            val (nfs, mounted) = connected(address, connectTimeout, responseTimeout, dial) { mount ->
                if (address.path == "/") exports = exports(mount).distinctBy { it.trimEnd('/') }
                if (exports.any { it != "/" } && "/" !in exports) null else mountExport(mount, address.path, folder = true)
            }
            if (mounted == null) {
                nfs.close()
                return found(exports.map { ShareName(it.trimEnd('/'), isFolder = true, size = null, changedAtMillis = null) })
            }
            nfs.use {
                val folder = patiently(patience) { walk(nfs, mounted) }
                var cookie = 0L
                var verifier = 0L
                var plus = true
                while (true) {
                    val part = try {
                        patiently(patience) { names(nfs, folder, cookie, verifier, plus) }
                    } catch (refused: NfsStatusException) {
                        if (refused.status != NfsStatus.NOTSUPP || !plus) throw refused
                        plus = false
                        continue
                    }
                    found(part.names.mapNotNull { name -> shareName(nfs, mounted, name, patience) })
                    if (part.isLast) return
                    if (part.names.isEmpty() || part.names.last().cookie == cookie) throw NfsProtocolException("the server's list of names does not go on")
                    cookie = part.names.last().cookie
                    verifier = part.verifier
                }
            }
        }

        /** One name of a folder, and what the server says about it, or null when it does not say. */
        private class Name(val name: String, val cookie: Long, val attributes: Attributes?)

        private class Part(val names: List<Name>, val verifier: Long, val isLast: Boolean)

        /** One answer's worth of the names in [folder], from [cookie] on. Only with [plus] it says what they are. */
        private suspend fun names(nfs: RpcConnection, folder: ByteArray, cookie: Long, verifier: Long, plus: Boolean): Part {
            val asked = XdrWriter().opaque(folder).u64(cookie).u64(verifier)
            if (plus) asked.u32(NAMES_SIZE)
            asked.u32(NAMES_ANSWER_SIZE)
            val reader = nfs.call(NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, if (plus) PROC_READDIRPLUS else PROC_READDIR, asked.toByteArray())
            val status = reader.u32()
            skipPostOpAttributes(reader)
            if (status != NfsStatus.OK) throw NfsStatusException(status, FOLDER_STEP)
            val answered = reader.u64()
            val names = ArrayList<Name>()
            while (reader.bool()) {
                reader.skip(8) // the file's number
                val name = reader.string()
                val at = reader.u64()
                val attributes = if (plus && reader.bool()) attributesIn(reader) else null
                if (plus && reader.bool()) reader.opaque(MAX_HANDLE)
                names += Name(name, at, attributes)
            }
            return Part(names, answered, isLast = reader.bool())
        }

        /** What [name] is, a link followed. Null for a link that leads nowhere, and for what is no file and no folder. */
        private suspend fun shareName(nfs: RpcConnection, mounted: Mounted, name: Name, patience: Duration): ShareName? {
            if (name.name == "." || name.name == "..") return null
            var attributes = name.attributes
            if (attributes == null || attributes.type == TYPE_LINK) {
                attributes = try {
                    patiently(patience) { attributes(nfs, walk(nfs, Mounted(mounted.export, mounted.root, mounted.rest + name.name))) }
                } catch (_: NfsStatusException) {
                    return null
                } catch (_: NfsRefusedException) {
                    return null
                }
            }
            if (attributes.type != TYPE_REGULAR && attributes.type != TYPE_DIRECTORY) return null
            return ShareName(name.name, attributes.type == TYPE_DIRECTORY, attributes.size, attributes.changedAtMillis)
        }

        /** Finds the server's ports, has [mount] ask the mount service, and answers its result beside the NFS connection. */
        private suspend fun <T> connected(
            address: NfsAddress,
            connectTimeout: Duration,
            responseTimeout: Duration,
            dial: suspend (host: String, port: Int, timeout: Duration) -> Connection,
            mount: suspend (RpcConnection) -> T,
        ): Pair<RpcConnection, T> {
            suspend fun connect(port: Int) = RpcConnection.open(address.host, port, address.uid, address.gid, connectTimeout, responseTimeout, dial)

            var mountPort = address.mountPort
            var nfsPort = address.nfsPort
            if (mountPort == 0 || nfsPort == 0) {
                connect(NfsAddress.PORT_MAPPER).use { mapper ->
                    if (mountPort == 0) mountPort = portOf(mapper, NfsProtocol.MOUNT_PROGRAM, NfsProtocol.MOUNT_VERSION, "the mount service")
                    if (nfsPort == 0) nfsPort = portOf(mapper, NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, "NFS version 3")
                }
            }

            val mounted = connect(mountPort).use { mount(it) }
            return connect(nfsPort) to mounted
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
                if (attributes(nfs, found).type != TYPE_LINK) {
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
         * that lists none is asked for each folder of the path in turn, longest first. A [folder] may be
         * the export itself, and a file may not.
         */
        private suspend fun mountExport(mount: RpcConnection, path: String, folder: Boolean): Mounted {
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
                ((if (folder) parts.size else parts.size - 1) downTo 1).map { "/" + parts.take(it).joinToString("/") } + "/"
            }
            if (candidates.isEmpty()) throw NfsRefusedException("the server has no export that holds that path")
            var first: Exception? = null
            for (export in candidates) {
                val reader = mount.call(NfsProtocol.MOUNT_PROGRAM, NfsProtocol.MOUNT_VERSION, MOUNT_MNT, XdrWriter().string(export).toByteArray())
                val status = reader.u32()
                if (status == NfsStatus.OK) {
                    val handle = reader.opaque(MAX_HANDLE)
                    val rest = path.removePrefix(export.trimEnd('/')).split('/').filter { it.isNotEmpty() }
                    if (rest.isEmpty() && !folder) throw NfsStatusException(NfsStatus.ISDIR, "open")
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

        private class Attributes(val type: Int, val size: Long, val changedAtMillis: Long)

        /** What GETATTR says about [handle]. */
        private suspend fun attributes(nfs: RpcConnection, handle: ByteArray): Attributes {
            val reader = nfs.call(NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, PROC_GETATTR, XdrWriter().opaque(handle).toByteArray())
            val status = reader.u32()
            if (status != NfsStatus.OK) throw NfsStatusException(status, "attributes")
            return attributesIn(reader)
        }

        private fun attributesIn(reader: XdrReader): Attributes {
            val type = reader.u32()
            reader.skip(16) // mode, nlink, uid, gid
            val size = reader.u64()
            if (size < 0) throw NfsProtocolException("the server gave the file a size of $size bytes")
            reader.skip(40) // used, rdev, fsid, fileid, atime
            val seconds = reader.u32().toLong() and 0xFFFFFFFFL
            val nanos = reader.u32().toLong() and 0xFFFFFFFFL
            reader.skip(8) // ctime
            return Attributes(type, size, seconds * 1000 + nanos / 1_000_000)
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
        private const val PROC_READDIR = 16
        private const val PROC_READDIRPLUS = 17
        private const val PROC_FSINFO = 19

        /** How much of an answer the names alone may take, and the whole of it. */
        private const val NAMES_SIZE = 32_768
        private const val NAMES_ANSWER_SIZE = 131_072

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
