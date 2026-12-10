package io.github.yuroyami.kiteplayer.nfs

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One file on an NFS version 3 export, open for reading (#1011). [open] finds the ports, mounts the
 * export that holds the address's path, looks the file up one part at a time and reads its size.
 * The NFS connection then stays open for [read].
 */
internal class NfsClient private constructor(
    private val nfs: RpcConnection,
    private val handle: ByteArray,
    /** The file's size when it was opened. */
    val fileSize: Long,
    /** The largest read the server takes, at most 1 MiB. */
    val readChunk: Int,
) : AutoCloseable {

    /**
     * Reads up to [length] bytes at [offset] into [into] at [at]. Answers how many came, which is
     * fewer only at the end of the file, and -1 past it.
     */
    suspend fun read(offset: Long, into: ByteArray, at: Int, length: Int): Int {
        var filled = 0
        while (filled < length) {
            val asked = minOf(length - filled, readChunk)
            val reader = nfs.call(NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, PROC_READ,
                XdrWriter().opaque(handle).u64(offset + filled).u32(asked).toByteArray())
            val status = reader.u32()
            skipPostOpAttributes(reader)
            if (status != NfsStatus.OK) throw NfsStatusException(status, "read")
            reader.u32() // count, which the data's own length repeats
            val eof = reader.bool()
            val count = reader.opaqueInto(into, at + filled, asked)
            filled += count
            if (eof || count == 0) break
        }
        return if (filled == 0 && length > 0) -1 else filled
    }

    override fun close() = nfs.close()

    companion object {
        /** Finds, mounts and opens the file of [address]. */
        suspend fun open(address: NfsAddress, connectTimeout: Duration = 10.seconds, responseTimeout: Duration = 30.seconds): NfsClient {
            suspend fun connect(port: Int) = RpcConnection.open(address.host, port, address.uid, address.gid, connectTimeout, responseTimeout)

            var mountPort = address.mountPort
            var nfsPort = address.nfsPort
            if (mountPort == 0 || nfsPort == 0) {
                connect(NfsAddress.PORT_MAPPER).use { mapper ->
                    if (mountPort == 0) mountPort = portOf(mapper, NfsProtocol.MOUNT_PROGRAM, NfsProtocol.MOUNT_VERSION, "the mount service")
                    if (nfsPort == 0) nfsPort = portOf(mapper, NfsProtocol.NFS_PROGRAM, NfsProtocol.NFS_VERSION, "NFS version 3")
                }
            }

            val (root, rest) = connect(mountPort).use { mount -> mountExport(mount, address.path) }

            val nfs = connect(nfsPort)
            try {
                var handle = root
                for (part in rest) handle = lookup(nfs, handle, part)
                val (type, size) = attributes(nfs, handle)
                when (type) {
                    TYPE_REGULAR -> Unit
                    TYPE_DIRECTORY -> throw NfsStatusException(NfsStatus.ISDIR, "open")
                    else -> throw NfsRefusedException("the path names something that is not a file")
                }
                return NfsClient(nfs, handle, size, largestRead(nfs, root))
            } catch (failure: Throwable) {
                nfs.close()
                throw failure
            }
        }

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
        private suspend fun mountExport(mount: RpcConnection, path: String): Pair<ByteArray, List<String>> {
            val listed = runCatching { exports(mount) }.getOrDefault(emptyList())
                .filter { it == "/" || path == it.trimEnd('/') || path.startsWith(it.trimEnd('/') + "/") }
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
                    return handle to rest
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
            return type to reader.u64()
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
        private const val PROC_READ = 6
        private const val PROC_FSINFO = 19

        private const val TYPE_REGULAR = 1
        private const val TYPE_DIRECTORY = 2
        private const val FATTR3_SIZE = 84
        private const val MAX_HANDLE = 64
        private const val MAX_READ = 1_048_576
        private const val DEFAULT_READ = 65_536
    }
}
