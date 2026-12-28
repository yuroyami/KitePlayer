package io.github.yuroyami.kiteplayer.smb

import io.github.yuroyami.kiteplayer.io.ShareName

/**
 * The question for the shares of a server, `NetrShareEnum` of MS-SRVS at level 1, as it travels over the pipe `srvsvc`
 * with DCE/RPC version 5 (C706). Only what that one question needs.
 */
internal object SmbShareList {
    private const val PDU_REQUEST = 0
    private const val PDU_RESPONSE = 2
    private const val PDU_FAULT = 3
    private const val PDU_BIND = 11
    private const val PDU_BIND_ACK = 12
    private const val FIRST_AND_LAST = 3
    private const val LAST = 2
    private const val HEADER = 16
    private const val RESPONSE_HEADER = 24
    private const val FRAGMENT = 4280
    private const val SHARE_ENUM = 15

    /** The interface `srvsvc` version 3.0, and NDR version 2.0, the way to write its values. */
    private val SRVSVC = "c84f324b7016d30112785a47bf6ee188".hexToByteArray()
    private val NDR = "045d888aeb1cc9119fe808002b104860".hexToByteArray()

    private fun pdu(type: Int, call: Int, body: LeWriter): ByteArray = LeWriter(HEADER + body.size)
        .u8(5).u8(0).u8(type).u8(FIRST_AND_LAST).u32(0x10).u16(HEADER + body.size).u16(0).u32(call)
        .bytes(body.toByteArray()).toByteArray()

    fun bind(): ByteArray = pdu(
        PDU_BIND, 1,
        LeWriter().u16(FRAGMENT).u16(FRAGMENT).u32(0).u32(1)
            .u16(0).u16(1).bytes(SRVSVC).u32(3).bytes(NDR).u32(2),
    )

    fun request(host: String): ByteArray {
        val server = "\\\\$host\u0000"
        val body = LeWriter(128).u32(0).u16(0).u16(SHARE_ENUM)
            // The server's name, behind a pointer.
            .u32(0x20000).u32(server.length).u32(0).u32(server.length).bytes(server.utf16le()).align(4)
            // Level 1, with an empty list to fill.
            .u32(1).u32(1).u32(0x20004).u32(0).u32(0)
            // As much as there is, from the start.
            .u32(-1).u32(0)
        return pdu(PDU_REQUEST, 2, body)
    }

    /** The size of the piece that starts [bytes], or null while its header is not whole. */
    fun sizeOf(bytes: ByteArray): Int? {
        if (bytes.size < HEADER) return null
        val size = bytes.u16(8)
        if (bytes.u8(0) != 5 || size < HEADER) throw SmbProtocolException("the server's list of shares is malformed")
        return size
    }

    fun checkBound(piece: ByteArray) {
        if (piece.u8(2) != PDU_BIND_ACK) throw SmbRefusedException("the server gives no list of its shares")
    }

    /** What a piece of the answer holds. */
    fun payload(piece: ByteArray): ByteArray {
        val type = piece.u8(2)
        if (type == PDU_FAULT) throw SmbRefusedException("the server gives no list of its shares")
        val end = piece.size - piece.u16(10)
        if (type != PDU_RESPONSE || end < RESPONSE_HEADER) throw SmbProtocolException("the server's list of shares is malformed")
        return piece.copyOfRange(RESPONSE_HEADER, end)
    }

    fun isLast(piece: ByteArray): Boolean = piece.u8(3) and LAST != 0

    /** The shares with files in them, without those that the server hides. */
    fun shares(answer: ByteArray): List<ShareName> {
        val reader = Ndr(answer)
        if (answer.size >= 4) {
            when (val status = answer.u32(answer.size - 4)) {
                0 -> Unit
                ERROR_ACCESS_DENIED -> throw SmbStatusException(SmbClient.STATUS_ACCESS_DENIED, "list of shares")
                else -> throw SmbRefusedException("the server gives no list of its shares (error $status)")
            }
        }
        reader.u32()
        reader.u32()
        if (reader.u32() == 0) return emptyList()
        val count = reader.u32()
        if (reader.u32() == 0 || count == 0) return emptyList()
        // An entry takes 12 bytes, so a count past that is no count.
        if (reader.u32() != count || count < 0 || count > answer.size / 12) throw SmbProtocolException("the server's list of shares is malformed")
        class Entry(val named: Boolean, val type: Int, val remarked: Boolean)

        val entries = List(count) { Entry(reader.u32() != 0, reader.u32(), reader.u32() != 0) }
        val found = ArrayList<ShareName>()
        for (entry in entries) {
            val name = if (entry.named) reader.string() else ""
            if (entry.remarked) reader.string()
            if (entry.type == DISK && name.isNotEmpty() && !name.endsWith('$')) found += ShareName(name, isFolder = true, size = null, changedAtMillis = null)
        }
        return found
    }

    private const val DISK = 0
    private const val ERROR_ACCESS_DENIED = 5

    private class Ndr(private val bytes: ByteArray) {
        private var at = 0

        private fun take(count: Int): Int {
            if (count < 0 || count > bytes.size - at) throw SmbProtocolException("the server's list of shares ends early")
            return at.also { at += count }
        }

        fun u32(): Int = bytes.u32(take(4))

        fun string(): String {
            u32()
            u32()
            val length = u32()
            if (length < 0 || length > bytes.size / 2) throw SmbProtocolException("the server's list of shares ends early")
            val from = take(length * 2)
            // The next value starts at a multiple of four.
            at = minOf(bytes.size, (at + 3) and 3.inv())
            return bytes.utf16le(from, length * 2).trimEnd('\u0000')
        }
    }
}
