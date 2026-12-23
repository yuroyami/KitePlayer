package io.github.yuroyami.kiteplayer.smb

/**
 * NTLMv2 sign-in, carried in SPNEGO as SMB sends it (MS-NLMP, RFC 4178). Two round trips: the
 * client's NEGOTIATE, the server's CHALLENGE, and the client's AUTHENTICATE. A guest signs in
 * anonymously, with empty responses and no session key.
 *
 * The client does not ask for key exchange, so the session key is the NTLMv2 session base key,
 * and it sends no MIC, which a server asks for only when the client offered one.
 */
internal class NtlmSignIn(
    private val user: String?,
    private val password: String,
    private val domain: String,
    private val clientChallenge: ByteArray = secureRandomBytes(8),
    private val now: () -> Long = ::fileTimeNow,
) {
    /** The session key once [authenticate] has run, or null for a guest. */
    var sessionKey: ByteArray? = null
        private set

    val anonymous: Boolean get() = user == null

    /** The first token: SPNEGO's NegTokenInit around an NTLM NEGOTIATE. */
    fun negotiate(): ByteArray = Spnego.init(negotiateMessage())

    /** The second token: SPNEGO's NegTokenResp around an NTLM AUTHENTICATE, answering the server's [token]. */
    fun authenticate(token: ByteArray): ByteArray {
        val challenge = Spnego.responseToken(token) ?: throw SmbProtocolException("the server sent no NTLM challenge")
        return Spnego.response(authenticateMessage(challenge))
    }

    internal fun negotiateMessage(): ByteArray = LeWriter(40)
        .bytes(SIGNATURE).u32(1).u32(OFFERED_FLAGS)
        .u16(0).u16(0).u32(32)
        .u16(0).u16(0).u32(32)
        .toByteArray()

    internal fun authenticateMessage(challenge: ByteArray): ByteArray {
        if (challenge.size < 48 || !challenge.copyOf(8).contentEquals(SIGNATURE) || challenge.u32(8) != 2) {
            throw SmbProtocolException("the server's NTLM challenge is malformed")
        }
        val serverFlags = challenge.u32(20)
        val serverChallenge = challenge.copyOfRange(24, 32)
        val infoLength = challenge.u16(40)
        val infoOffset = challenge.u32(44)
        if (infoOffset < 0 || infoOffset + infoLength > challenge.size) throw SmbProtocolException("the server's NTLM target information is malformed")
        val targetInfo = challenge.copyOfRange(infoOffset, infoOffset + infoLength)

        var flags = OFFERED_FLAGS and serverFlags or NTLMSSP_NEGOTIATE_UNICODE
        val lm: ByteArray
        val nt: ByteArray
        val userBytes: ByteArray
        val domainBytes: ByteArray
        if (user == null) {
            flags = flags or NTLMSSP_ANONYMOUS
            lm = ByteArray(1)
            nt = ByteArray(0)
            userBytes = ByteArray(0)
            domainBytes = ByteArray(0)
        } else {
            val hash = ntowfV2(password, user, domain)
            val timestamp = timestampOf(targetInfo) ?: now()
            val blob = LeWriter(32 + targetInfo.size)
                .u8(1).u8(1).u16(0).u32(0).u64(timestamp).bytes(clientChallenge).u32(0)
                .bytes(targetInfo).u32(0)
                .toByteArray()
            val proof = hmacMd5(hash, serverChallenge, blob)
            nt = proof + blob
            lm = hmacMd5(hash, serverChallenge, clientChallenge) + clientChallenge
            sessionKey = hmacMd5(hash, proof)
            userBytes = user.utf16le()
            domainBytes = domain.utf16le()
        }
        val workstation = ByteArray(0)
        val header = 64
        val out = LeWriter(header + lm.size + nt.size + userBytes.size + domainBytes.size)
        var offset = header
        out.bytes(SIGNATURE).u32(3)
        fun field(length: Int) {
            out.u16(length).u16(length).u32(offset)
            offset += length
        }
        field(lm.size)
        field(nt.size)
        field(domainBytes.size)
        field(userBytes.size)
        field(workstation.size)
        field(0)
        out.u32(flags)
        out.bytes(lm).bytes(nt).bytes(domainBytes).bytes(userBytes).bytes(workstation)
        return out.toByteArray()
    }

    companion object {
        private val SIGNATURE = "NTLMSSP".encodeToByteArray() + 0

        const val NTLMSSP_NEGOTIATE_UNICODE: Int = 0x00000001
        const val NTLMSSP_REQUEST_TARGET: Int = 0x00000004
        const val NTLMSSP_NEGOTIATE_SIGN: Int = 0x00000010
        const val NTLMSSP_NEGOTIATE_NTLM: Int = 0x00000200
        const val NTLMSSP_ANONYMOUS: Int = 0x00000800
        const val NTLMSSP_NEGOTIATE_ALWAYS_SIGN: Int = 0x00008000
        const val NTLMSSP_NEGOTIATE_EXTENDED_SESSIONSECURITY: Int = 0x00080000
        const val NTLMSSP_NEGOTIATE_TARGET_INFO: Int = 0x00800000
        const val NTLMSSP_NEGOTIATE_128: Int = 0x20000000
        const val NTLMSSP_NEGOTIATE_56: Int = 0x80000000.toInt()

        val OFFERED_FLAGS: Int = NTLMSSP_NEGOTIATE_UNICODE or NTLMSSP_REQUEST_TARGET or NTLMSSP_NEGOTIATE_SIGN or
            NTLMSSP_NEGOTIATE_NTLM or NTLMSSP_NEGOTIATE_ALWAYS_SIGN or NTLMSSP_NEGOTIATE_EXTENDED_SESSIONSECURITY or
            NTLMSSP_NEGOTIATE_TARGET_INFO or NTLMSSP_NEGOTIATE_128 or NTLMSSP_NEGOTIATE_56

        /**
         * NTOWFv2: HMAC-MD5 keyed with the MD4 of the password, over the upper-case user and the domain.
         * Each letter is raised on its own, as Windows and Samba do, so `ß` stays and does not become
         * `SS` (#1483).
         */
        fun ntowfV2(password: String, user: String, domain: String): ByteArray =
            hmacMd5(md4(password.utf16le()), (user.map { it.uppercaseChar() }.joinToString("") + domain).utf16le())

        /** MsvAvTimestamp from the server's target information, which NTLMv2 must then use. */
        private fun timestampOf(info: ByteArray): Long? {
            var at = 0
            while (at + 4 <= info.size) {
                val id = info.u16(at)
                val length = info.u16(at + 2)
                if (id == 0) return null
                if (id == 7 && length == 8 && at + 12 <= info.size) return info.u64(at + 4)
                at += 4 + length
            }
            return null
        }
    }
}

/** Now as a Windows FILETIME: hundreds of nanoseconds since 1601. */
internal fun fileTimeNow(): Long = (kotlin.time.Clock.System.now().toEpochMilliseconds() + 11_644_473_600_000L) * 10_000L

/** The two SPNEGO tokens an NTLM sign-in needs, and the reading of the server's answer (RFC 4178). */
internal object Spnego {
    private val SPNEGO_OID = byteArrayOf(0x2b, 0x06, 0x01, 0x05, 0x05, 0x02)
    private val NTLMSSP_OID = byteArrayOf(0x2b, 0x06, 0x01, 0x04, 0x01, 0x82.toByte(), 0x37, 0x02, 0x02, 0x0a)

    fun init(mechToken: ByteArray): ByteArray {
        val mechTypes = der(0xa0, der(0x30, der(0x06, NTLMSSP_OID)))
        val token = der(0xa2, der(0x04, mechToken))
        return der(0x60, der(0x06, SPNEGO_OID) + der(0xa0, der(0x30, mechTypes + token)))
    }

    fun response(responseToken: ByteArray): ByteArray = der(0xa1, der(0x30, der(0xa2, der(0x04, responseToken))))

    /**
     * The responseToken of the server's NegTokenResp, or null when it has none. A server may also
     * answer with a bare NTLM message, which is taken as it is.
     */
    fun responseToken(token: ByteArray): ByteArray? {
        if (token.size >= 8 && token.copyOf(7).decodeToString() == "NTLMSSP") return token
        val outer = element(token, 0) ?: return null
        if (outer.tag != 0xa1) return null
        val sequence = element(token, outer.contentStart) ?: return null
        if (sequence.tag != 0x30) return null
        var at = sequence.contentStart
        while (at < sequence.end) {
            val field = element(token, at) ?: return null
            if (field.tag == 0xa2) {
                val octets = element(token, field.contentStart) ?: return null
                if (octets.tag != 0x04) return null
                return token.copyOfRange(octets.contentStart, octets.end)
            }
            at = field.end
        }
        return null
    }

    private class Element(val tag: Int, val contentStart: Int, val end: Int)

    private fun element(bytes: ByteArray, at: Int): Element? {
        if (at + 2 > bytes.size) return null
        val tag = bytes.u8(at)
        val first = bytes.u8(at + 1)
        var start = at + 2
        val length = if (first < 0x80) {
            first
        } else {
            val count = first and 0x7f
            if (count == 0 || count > 3 || start + count > bytes.size) return null
            var value = 0
            repeat(count) { value = (value shl 8) or bytes.u8(start++) }
            value
        }
        if (start + length > bytes.size) return null
        return Element(tag, start, start + length)
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val length = content.size
        val head = when {
            length < 0x80 -> byteArrayOf(tag.toByte(), length.toByte())
            length < 0x100 -> byteArrayOf(tag.toByte(), 0x81.toByte(), length.toByte())
            length < 0x10000 -> byteArrayOf(tag.toByte(), 0x82.toByte(), (length ushr 8).toByte(), length.toByte())
            else -> byteArrayOf(tag.toByte(), 0x83.toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte())
        }
        return head + content
    }
}

/** The server broke the protocol, or answered in a way this reader does not follow. */
internal class SmbProtocolException(message: String) : Exception(message)
