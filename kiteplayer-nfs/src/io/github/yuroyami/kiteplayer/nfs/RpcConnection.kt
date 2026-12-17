package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.io.Connection
import io.github.yuroyami.kiteplayer.io.openTcp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * One TCP connection that carries ONC RPC calls (RFC 5531), one at a time, each framed with record
 * marking and sent with `AUTH_SYS` credentials for [uid] and [gid]. A reply whose transaction id is
 * not the call's is skipped.
 */
internal class RpcConnection private constructor(
    private val connection: Connection,
    private val uid: Int,
    private val gid: Int,
    private val responseTimeout: Duration,
) : AutoCloseable {
    private var xid = Random.nextInt()

    /**
     * Calls [procedure] of [program] at [version] with the encoded [arguments], and answers a
     * reader at the start of the results.
     *
     * @throws NfsRefusedException when the server refuses the call before running it.
     */
    suspend fun call(program: Int, version: Int, procedure: Int, arguments: ByteArray): XdrReader {
        val id = ++xid
        val credential = XdrWriter()
            .u32(0) // stamp
            .string(MACHINE_NAME)
            .u32(uid)
            .u32(gid)
            .u32(0) // no further groups
            .toByteArray()
        val call = XdrWriter(arguments.size + 96)
            .u32(0) // the record mark, written below
            .u32(id)
            .u32(MESSAGE_CALL)
            .u32(RPC_VERSION)
            .u32(program)
            .u32(version)
            .u32(procedure)
            .u32(AUTH_SYS).opaque(credential)
            .u32(AUTH_NONE).opaque(ByteArray(0))
            .toByteArray()
        val message = call + arguments
        val length = message.size - 4
        message[0] = ((length ushr 24) or 0x80).toByte()
        message[1] = (length ushr 16).toByte()
        message[2] = (length ushr 8).toByte()
        message[3] = length.toByte()
        connection.write(message, 0, message.size)

        val started = TimeSource.Monotonic.markNow()
        while (true) {
            val reply = readRecord(started)
            val reader = XdrReader(reply)
            if (reader.u32() != id) continue
            if (reader.u32() != MESSAGE_REPLY) throw NfsProtocolException("the server sent a call where a reply was due")
            when (reader.u32()) {
                REPLY_ACCEPTED -> {
                    reader.u32() // verifier flavour
                    reader.opaque(400)
                    when (val accepted = reader.u32()) {
                        ACCEPT_SUCCESS -> return reader
                        ACCEPT_PROGRAM_UNAVAILABLE -> throw NfsRefusedException("the server does not offer ${programName(program)}")
                        ACCEPT_PROGRAM_MISMATCH -> throw NfsRefusedException("the server does not offer version $version of ${programName(program)}")
                        ACCEPT_PROCEDURE_UNAVAILABLE -> throw NfsRefusedException("the server does not offer that request of ${programName(program)}")
                        else -> throw NfsRefusedException("the server could not run the request of ${programName(program)} ($accepted)")
                    }
                }
                REPLY_DENIED -> when (reader.u32()) {
                    REJECT_RPC_MISMATCH -> throw NfsRefusedException("the server does not speak ONC RPC version 2")
                    else -> {
                        val status = reader.u32()
                        throw NfsRefusedException(authMessage(status), status)
                    }
                }
                else -> throw NfsProtocolException("the server sent a reply this reader does not know")
            }
        }
    }

    /**
     * Reads one whole record, joining its fragments. The buffer doubles when it is full, so each
     * byte is copied a bounded number of times however small the fragments are (#1041).
     */
    private suspend fun readRecord(started: TimeSource.Monotonic.ValueTimeMark): ByteArray {
        var record = ByteArray(0)
        var length = 0
        val head = ByteArray(4)
        while (true) {
            readFully(head, 0, 4, started)
            val mark = XdrReader(head).u32()
            val size = mark and 0x7FFFFFFF
            if (size > MAX_RECORD - length) throw NfsProtocolException("the server sent a record of ${length.toLong() + size} bytes")
            if (length + size > record.size) {
                record = record.copyOf(maxOf(length + size, minOf(MAX_RECORD, record.size * 2)))
            }
            readFully(record, length, size, started)
            length += size
            if (mark and 0x80000000.toInt() != 0) return if (length == record.size) record else record.copyOf(length)
        }
    }

    private suspend fun readFully(into: ByteArray, offset: Int, count: Int, started: TimeSource.Monotonic.ValueTimeMark) {
        var filled = 0
        while (filled < count) {
            currentCoroutineContext().ensureActive()
            if (started.elapsedNow() > responseTimeout) throw NfsTimeoutException(responseTimeout)
            val read = connection.read(into, offset + filled, count - filled, POLL)
            if (read < 0) throw NfsProtocolException("the server closed the connection")
            filled += read
        }
    }

    override fun close() = connection.close()

    companion object {
        suspend fun open(host: String, port: Int, uid: Int, gid: Int, connectTimeout: Duration, responseTimeout: Duration): RpcConnection =
            RpcConnection(openTcp(host, port, connectTimeout), uid, gid, responseTimeout)

        private val POLL: Duration = 250.milliseconds
        private const val MAX_RECORD = 4 * 1024 * 1024
        private const val MACHINE_NAME = "kiteplayer"

        private const val MESSAGE_CALL = 0
        private const val MESSAGE_REPLY = 1
        private const val RPC_VERSION = 2
        private const val AUTH_NONE = 0
        private const val AUTH_SYS = 1
        private const val REPLY_ACCEPTED = 0
        private const val REPLY_DENIED = 1
        private const val ACCEPT_SUCCESS = 0
        private const val ACCEPT_PROGRAM_UNAVAILABLE = 1
        private const val ACCEPT_PROGRAM_MISMATCH = 2
        private const val ACCEPT_PROCEDURE_UNAVAILABLE = 3
        private const val REJECT_RPC_MISMATCH = 0

        /** AUTH_TOOWEAK: what a server that takes only privileged ports answers an ordinary one. */
        const val AUTH_TOO_WEAK: Int = 5

        private fun authMessage(status: Int): String = when (status) {
            AUTH_TOO_WEAK -> "the server takes requests only from a privileged port, which an app cannot use; export the share with the insecure option"
            1, 2 -> "the server refused the user and group numbers the request claims"
            else -> "the server refused the request's credentials ($status)"
        }

        private fun programName(program: Int): String = when (program) {
            NfsProtocol.PORT_MAPPER_PROGRAM -> "a port mapper"
            NfsProtocol.MOUNT_PROGRAM -> "the mount service"
            NfsProtocol.NFS_PROGRAM -> "NFS"
            else -> "program $program"
        }
    }
}
