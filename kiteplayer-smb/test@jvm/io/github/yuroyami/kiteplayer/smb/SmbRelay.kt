package io.github.yuroyami.kiteplayer.smb

import java.io.DataInputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * A TCP relay on loopback between the reader and a server on [targetPort], as a host on the
 * network would sit. It passes each SMB frame on whole, after [toServer] or [toClient] may change
 * it. A frame is the 4-byte length header and the message after it; the functions get the message.
 */
internal class SmbRelay(
    private val targetPort: Int,
    private val toServer: (ByteArray) -> ByteArray = { it },
    private val toClient: (ByteArray) -> ByteArray = { it },
) : AutoCloseable {
    private val listener = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()
    val port: Int get() = listener.localPort

    init {
        thread(isDaemon = true, name = "smb-relay") {
            while (!listener.isClosed) {
                val client = runCatching { listener.accept() }.getOrNull() ?: break
                val server = Socket(InetAddress.getLoopbackAddress(), targetPort)
                sockets += client
                sockets += server
                pump(client, server, toServer)
                pump(server, client, toClient)
            }
        }
    }

    /** [address] of the server, through this relay. */
    fun route(address: String): String = address.replace(":$targetPort/", ":$port/")

    private fun pump(from: Socket, to: Socket, change: (ByteArray) -> ByteArray) = thread(isDaemon = true, name = "smb-relay-pump") {
        try {
            val input = DataInputStream(from.getInputStream())
            val output: OutputStream = to.getOutputStream()
            while (true) {
                val head = ByteArray(4)
                input.readFully(head)
                val size = ((head[1].toInt() and 0xFF) shl 16) or ((head[2].toInt() and 0xFF) shl 8) or (head[3].toInt() and 0xFF)
                val message = ByteArray(size)
                input.readFully(message)
                val changed = change(message)
                head[1] = (changed.size ushr 16).toByte()
                head[2] = (changed.size ushr 8).toByte()
                head[3] = changed.size.toByte()
                output.write(head + changed)
                output.flush()
            }
        } catch (_: EOFException) {
        } catch (_: java.io.IOException) {
        } finally {
            closeQuietly(from)
            closeQuietly(to)
        }
    }

    override fun close() {
        listener.close()
        sockets.forEach(::closeQuietly)
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: java.io.IOException) {
        }
    }

    companion object {
        /** True when [message] is a plain SMB 2 message, not an encrypted one. */
        fun plain(message: ByteArray): Boolean =
            message.size >= SmbClient.HEADER_SIZE && message[0] == 0xFE.toByte() && message[1] == 'S'.code.toByte()

        fun command(message: ByteArray): Int = message.u16(12)

        fun status(message: ByteArray): Int = message.u32(8)
    }
}
