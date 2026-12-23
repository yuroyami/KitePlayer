package io.github.yuroyami.kiteplayer.nfs

import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * An NFS server in memory, for the answers that no real server gives on request (#1263). It serves
 * the mount service and NFS version 3 on one port, exports `/media`, and knows its files by path.
 */
internal class ScriptedNfsServer : AutoCloseable {
    /** Below `/media`: a file's bytes, or a link's target as a String. Folders come from the paths. */
    val entries = LinkedHashMap<String, Any>()

    /** Asked before each NFS procedure: the status to answer in place of doing it, or null. */
    var refuse: (procedure: Int, path: String) -> Int? = { _, _ -> null }

    /** Lets a test cut an answer short or send nothing at all, by its procedure. */
    var answer: (procedure: Int, reply: ByteArray) -> ByteArray? = { _, reply -> reply }

    val calls = CopyOnWriteArrayList<Pair<Int, String>>()

    @Volatile
    var connections = 0
    private val listener = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()

    init {
        thread(isDaemon = true, name = "scripted-nfs") {
            while (!listener.isClosed) {
                val socket = runCatching { listener.accept() }.getOrNull() ?: break
                connections++
                sockets += socket
                thread(isDaemon = true, name = "scripted-nfs-client") {
                    try {
                        serve(socket)
                    } catch (_: IOException) {
                        // The client went away, or the test cut it off.
                    } finally {
                        socket.close()
                    }
                }
            }
        }
    }

    fun address(path: String): String = "nfs://127.0.0.1:${listener.localPort}/media/$path?mountport=${listener.localPort}"

    /** Breaks every connection, as a network that goes away does. */
    fun cut() = sockets.forEach { it.close() }

    override fun close() {
        listener.close()
        cut()
    }

    private fun serve(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        while (true) {
            val head = input.readInt()
            check(head < 0) { "the reader sends one fragment for each call" }
            val call = ByteArray(head and 0x7FFFFFFF).also { input.readFully(it) }
            val reader = XdrReader(call)
            val xid = reader.u32()
            reader.skip(8)
            val program = reader.u32()
            reader.skip(4)
            val procedure = reader.u32()
            repeat(2) {
                reader.skip(4)
                reader.opaque()
            }
            val body = XdrWriter().u32(xid).u32(1).u32(0).u32(0).opaque(ByteArray(0)).u32(0)
            if (program == NfsProtocol.MOUNT_PROGRAM) mount(procedure, body) else nfs(procedure, reader, body)
            val reply = answer(if (program == NfsProtocol.MOUNT_PROGRAM) -procedure else procedure, body.toByteArray()) ?: continue
            out.writeInt(reply.size or Int.MIN_VALUE)
            out.write(reply)
            out.flush()
        }
    }

    private fun mount(procedure: Int, reply: XdrWriter) {
        when (procedure) {
            5 -> reply.bool(true).string("/media").bool(false).bool(false)
            else -> reply.u32(NfsStatus.OK).opaque("/".encodeToByteArray()).u32(1).u32(1)
        }
    }

    private fun nfs(procedure: Int, reader: XdrReader, reply: XdrWriter) {
        val handle = reader.string()
        val path = if (procedure == LOOKUP) (handle.trimEnd('/') + "/" + reader.string()) else handle
        calls += procedure to path
        val refused = refuse(procedure, path)
        val entry = entries[path.removePrefix("/")]
        val isFolder = path == "/" || entries.keys.any { it.startsWith(path.removePrefix("/") + "/") }
        when {
            refused != null -> {
                reply.u32(refused)
                if (procedure != GETATTR) reply.bool(false)
            }
            procedure == LOOKUP -> if (entry == null && !isFolder) reply.u32(NfsStatus.NOENT).bool(false) else reply.u32(0).opaque(path.encodeToByteArray())
            procedure == GETATTR -> {
                reply.u32(0).u32(if (entry is String) 5 else if (isFolder) 2 else 1).u32(0).u32(1).u32(0).u32(0)
                reply.u64((entry as? ByteArray)?.size?.toLong() ?: 0L)
            }
            procedure == READLINK -> reply.u32(0).bool(false).string(entry as String)
            procedure == READ -> {
                val bytes = entry as ByteArray
                val from = minOf(reader.u64(), bytes.size.toLong()).toInt()
                val part = bytes.copyOfRange(from, minOf(bytes.size, from + reader.u32()))
                reply.u32(0).bool(false).u32(part.size).bool(from + part.size == bytes.size).opaque(part)
            }
            else -> reply.u32(0).bool(false).u32(1 shl 20)
        }
    }

    companion object {
        const val GETATTR = 1
        const val LOOKUP = 3
        const val READLINK = 5
        const val READ = 6
    }
}
