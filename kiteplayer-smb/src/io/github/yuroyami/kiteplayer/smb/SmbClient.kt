package io.github.yuroyami.kiteplayer.smb

import io.github.yuroyami.kiteplayer.io.Connection
import io.github.yuroyami.kiteplayer.io.openTcp
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One SMB 2 or 3 connection with one signed-in session, one share and one file open for reading
 * (#704). Every call runs one request and waits for its answer, so the caller runs one at a time,
 * on a thread that may block: the socket calls block. A wait checks the coroutine every quarter of
 * a second, so cancelling the caller ends it.
 *
 * A session signed in with a password trusts no reply that it cannot check. The client checks the
 * signature of every reply, the final sign-in reply included, and refuses a plain reply once the
 * session encrypts. On SMB 3.0 and 3.0.2 it also asks the server to confirm the negotiation, so a
 * host between the two cannot lower the dialect without the open failing. A guest session has no
 * key, so none of this protects it.
 */
internal class SmbClient private constructor(
    private val connection: Connection,
    private val responseTimeout: Duration,
    private val minimumDialect: Int,
) : AutoCloseable {

    private var messageId = 0L
    private var credits = 1
    private var sessionId = 0L
    private var treeId = 0

    var dialect: Int = 0
        private set
    private var serverSecurityMode = 0
    private var serverCapabilities = 0
    private var serverGuid = ByteArray(16)
    private var maxReadSize = 65_536
    private var cipher = 0

    private var signingKey: ByteArray? = null
    private var encryptKey: ByteArray? = null
    private var decryptKey: ByteArray? = null
    private var encrypting = false

    /** The 3.1.1 preauthentication hash, first of the connection, then of the session. */
    private var preauthHash = ByteArray(64)

    /** What the negotiate request said, which the negotiation check repeats. */
    private val clientGuid = secureRandomBytes(16)
    private var offered: List<Int> = emptyList()
    private var securityMode = SECURITY_SIGNING_ENABLED

    private val noncePrefix = secureRandomBytes(4)
    private var nonceCounter = 0L

    private var fileId: ByteArray? = null

    /** The size of the open file, in bytes. */
    var fileSize: Long = 0
        private set

    /** The largest read one request may ask for. */
    val readChunk: Int get() = minOf(maxReadSize, MAX_READ)

    /** The cipher the session encrypts with, or 0 while it does not. */
    val encryptionCipher: Int get() = if (encrypting) cipher else 0

    // Negotiate

    /**
     * Offers the dialects from [minimumDialect] up. With [requireSigning], the client says that it
     * requires signing, so the server signs its final sign-in reply on every dialect.
     */
    private suspend fun negotiate(requireSigning: Boolean) {
        offered = SmbDialects.OFFERED.filter { it >= minimumDialect }
        securityMode = if (requireSigning) SECURITY_SIGNING_ENABLED or SECURITY_SIGNING_REQUIRED else SECURITY_SIGNING_ENABLED
        val body = LeWriter(256)
        body.u16(36).u16(offered.size).u16(securityMode).u16(0)
        body.u32(CLIENT_CAPABILITIES)
        body.bytes(clientGuid)
        val contextOffsetAt = body.size
        body.u32(0).u16(0).u16(0)
        offered.forEach { body.u16(it) }
        body.align(8)
        // Negotiate contexts are offset from the start of the SMB2 header, which is 64 bytes and keeps the alignment.
        body.putU32(contextOffsetAt, HEADER_SIZE + body.size)
        body.putU16(contextOffsetAt + 4, 2)
        // Preauthentication integrity: SHA-512 with a 32-byte salt.
        body.u16(1).u16(38).u32(0).u16(1).u16(32).u16(1).bytes(secureRandomBytes(32))
        body.align(8)
        // Encryption: CCM first where GCM is missing, GCM first where the platform has it.
        val ciphers = if (platformGcm != null) listOf(CIPHER_AES_128_GCM, CIPHER_AES_128_CCM) else listOf(CIPHER_AES_128_CCM)
        body.u16(2).u16(2 + 2 * ciphers.size).u32(0).u16(ciphers.size)
        ciphers.forEach { body.u16(it) }

        val request = message(COMMAND_NEGOTIATE, body.toByteArray(), creditCharge = 0, sign = false)
        send(request)
        val response = receive(request.messageId)
        if (response.status != STATUS_SUCCESS && minimumDialect > SmbDialects.SMB_2_1) {
            throw SmbRefusedException("the server speaks no SMB version from ${dialectName(minimumDialect)} up, the lowest the address allows")
        }
        response.requireStatus(STATUS_SUCCESS, "negotiate")
        val r = response.bytes
        val b = HEADER_SIZE
        serverSecurityMode = r.u16(b + 2)
        dialect = r.u16(b + 4)
        if (dialect !in offered) throw SmbProtocolException("the server chose SMB ${dialectName(dialect)}, which this reader did not offer")
        serverGuid = r.copyOfRange(b + 8, b + 24)
        serverCapabilities = r.u32(b + 24)
        maxReadSize = r.u32(b + 32).takeIf { it > 0 } ?: 65_536
        if (dialect == SmbDialects.SMB_3_1_1) {
            preauthHash = sha512(sha512(preauthHash, request.bytes), r)
            val count = r.u16(b + 6)
            var at = r.u32(b + 60)
            repeat(count) {
                if (at + 8 > r.size) return@repeat
                val type = r.u16(at)
                val length = r.u16(at + 2)
                if (type == 2 && length >= 4) cipher = r.u16(at + 10)
                at += 8 + length
                at = (at + 7) and 7.inv()
            }
        } else if (dialect >= SmbDialects.SMB_3_0) {
            cipher = CIPHER_AES_128_CCM
        }
    }

    // Session setup

    private suspend fun signIn(user: String?, password: String, domain: String) {
        val ntlm = NtlmSignIn(user, password, domain)
        var sessionHash = preauthHash
        val first = message(COMMAND_SESSION_SETUP, sessionSetupBody(ntlm.negotiate()), sign = false)
        send(first)
        if (dialect == SmbDialects.SMB_3_1_1) sessionHash = sha512(sessionHash, first.bytes)
        val challenge = receive(first.messageId)
        if (challenge.status != STATUS_MORE_PROCESSING_REQUIRED) challenge.requireStatus(STATUS_SUCCESS, "sign-in")
        sessionId = challenge.sessionId
        if (dialect == SmbDialects.SMB_3_1_1) sessionHash = sha512(sessionHash, challenge.bytes)

        val second = message(COMMAND_SESSION_SETUP, sessionSetupBody(ntlm.authenticate(securityBuffer(challenge))), sign = false)
        send(second)
        if (dialect == SmbDialects.SMB_3_1_1) sessionHash = sha512(sessionHash, second.bytes)
        val done = receive(second.messageId)
        done.requireStatus(STATUS_SUCCESS, "sign-in")
        if (ntlm.anonymous) return
        // A guest or null session has no key, so it could sign nothing that follows. A sign-in with
        // a password refuses it, whether the server chose it or a host on the way forged the flag.
        val flags = done.bytes.u16(HEADER_SIZE + 2)
        if ((flags and (SESSION_FLAG_IS_GUEST or SESSION_FLAG_IS_NULL)) != 0) {
            throw SmbRefusedException("the server signed in as a guest, not as the user, and a guest session cannot be signed; leave the user out of the address to play as a guest")
        }
        val key = ntlm.sessionKey ?: throw SmbProtocolException("the sign-in gave no session key")
        deriveKeys(key, sessionHash)
        // The server signs this reply with the new key, so the flags in it are trusted only after the check.
        verifySignature(done.bytes)
        if ((flags and SESSION_FLAG_ENCRYPT_DATA) != 0) startEncrypting()
    }

    private fun sessionSetupBody(token: ByteArray): ByteArray = LeWriter(24 + token.size)
        .u16(25).u8(0).u8(securityMode).u32(0).u32(0).u16(HEADER_SIZE + 24).u16(token.size).u64(0)
        .bytes(token)
        .toByteArray()

    private fun securityBuffer(response: Response): ByteArray {
        val r = response.bytes
        val offset = r.u16(HEADER_SIZE + 4)
        val length = r.u16(HEADER_SIZE + 6)
        if (offset + length > r.size) throw SmbProtocolException("the server's sign-in answer is malformed")
        return r.copyOfRange(offset, offset + length)
    }

    private fun deriveKeys(sessionKey: ByteArray, sessionHash: ByteArray) {
        val key = sessionKey.copyOf(16)
        when {
            dialect == SmbDialects.SMB_2_1 -> signingKey = key
            dialect == SmbDialects.SMB_3_1_1 -> {
                signingKey = smbKdf(key, "SMBSigningKey".encodeToByteArray() + 0, sessionHash)
                encryptKey = smbKdf(key, "SMBC2SCipherKey".encodeToByteArray() + 0, sessionHash)
                decryptKey = smbKdf(key, "SMBS2CCipherKey".encodeToByteArray() + 0, sessionHash)
            }
            else -> {
                signingKey = smbKdf(key, "SMB2AESCMAC".encodeToByteArray() + 0, "SmbSign".encodeToByteArray() + 0)
                encryptKey = smbKdf(key, "SMB2AESCCM".encodeToByteArray() + 0, "ServerIn ".encodeToByteArray() + 0)
                decryptKey = smbKdf(key, "SMB2AESCCM".encodeToByteArray() + 0, "ServerOut".encodeToByteArray() + 0)
            }
        }
    }

    private fun startEncrypting() {
        if (encrypting) return
        if (encryptKey == null) throw SmbRefusedException("the share asks for encryption, which a guest session cannot give")
        when (cipher) {
            CIPHER_AES_128_CCM -> Unit
            CIPHER_AES_128_GCM -> if (platformGcm == null) throw SmbRefusedException("the server encrypts only with AES-128-GCM, which this platform does not have")
            else -> throw SmbRefusedException("the server asks for encryption with no cipher this reader has")
        }
        encrypting = true
    }

    // Tree and file

    private suspend fun connectTree(host: String, share: String) {
        val path = "\\\\$host\\$share".utf16le()
        val request = message(COMMAND_TREE_CONNECT, LeWriter(8 + path.size).u16(9).u16(0).u16(HEADER_SIZE + 8).u16(path.size).bytes(path).toByteArray())
        send(request)
        val response = receive(request.messageId)
        response.requireStatus(STATUS_SUCCESS, "share")
        treeId = response.treeId
        val shareFlags = response.bytes.u32(HEADER_SIZE + 4)
        if ((shareFlags and SHARE_FLAG_ENCRYPT_DATA) != 0) startEncrypting()
        if (signingKey != null && (dialect == SmbDialects.SMB_3_0 || dialect == SmbDialects.SMB_3_0_2)) validateNegotiation()
    }

    /**
     * FSCTL_VALIDATE_NEGOTIATE_INFO of MS-SMB2 3.2.5.5: the client repeats its negotiate request in
     * a signed or encrypted request, and the server answers what it chose. SMB 3.1.1 needs no such
     * check, because its keys come from a hash of the negotiation. SMB 2.1 has none at all, so a
     * caller that must not run on it raises the lowest dialect.
     */
    private suspend fun validateNegotiation() {
        val input = LeWriter(24 + 2 * offered.size)
            .u32(CLIENT_CAPABILITIES).bytes(clientGuid).u16(securityMode).u16(offered.size)
        offered.forEach { input.u16(it) }
        val inputBytes = input.toByteArray()
        val body = LeWriter(56 + inputBytes.size)
            .u16(57).u16(0).u32(FSCTL_VALIDATE_NEGOTIATE_INFO).bytes(ByteArray(16) { -1 })
            .u32(HEADER_SIZE + 56).u32(inputBytes.size).u32(0)
            .u32(0).u32(0).u32(VALIDATE_NEGOTIATE_ANSWER_SIZE)
            .u32(IOCTL_IS_FSCTL).u32(0)
            .bytes(inputBytes)
        val request = message(COMMAND_IOCTL, body.toByteArray())
        send(request)
        val response = receive(request.messageId)
        if (response.status != STATUS_SUCCESS) {
            throw SmbRefusedException("the server did not confirm the SMB ${dialectName(dialect)} negotiation (${statusName(response.status)})")
        }
        val r = response.bytes
        val outputOffset = r.u32(HEADER_SIZE + 32)
        val outputCount = r.u32(HEADER_SIZE + 36)
        if (outputCount < VALIDATE_NEGOTIATE_ANSWER_SIZE || outputOffset < HEADER_SIZE || outputOffset + VALIDATE_NEGOTIATE_ANSWER_SIZE > r.size) {
            throw SmbProtocolException("the server's answer to the negotiation check is malformed")
        }
        val matches = r.u32(outputOffset) == serverCapabilities &&
            r.copyOfRange(outputOffset + 4, outputOffset + 20).contentEquals(serverGuid) &&
            r.u16(outputOffset + 20) == serverSecurityMode &&
            r.u16(outputOffset + 22) == dialect
        if (!matches) {
            throw SmbRefusedException("the server's negotiation differs from the one this reader received, so a host between them changed it")
        }
    }

    private suspend fun openFile(path: String) {
        val name = path.utf16le()
        val body = LeWriter(56 + name.size)
            .u16(57).u8(0).u8(0).u32(2).u64(0).u64(0)
            .u32(FILE_GENERIC_READ).u32(0).u32(FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE)
            .u32(FILE_OPEN).u32(FILE_NON_DIRECTORY_FILE)
            .u16(HEADER_SIZE + 56).u16(name.size).u32(0).u32(0)
            .bytes(name)
        val request = message(COMMAND_CREATE, body.toByteArray())
        send(request)
        val response = receive(request.messageId)
        response.requireStatus(STATUS_SUCCESS, "file")
        fileSize = response.bytes.u64(HEADER_SIZE + 48)
        fileId = response.bytes.copyOfRange(HEADER_SIZE + 64, HEADER_SIZE + 80)
    }

    /**
     * Reads up to [length] bytes of the file at [offset] into [into], at most [readChunk] of them.
     * Answers how many arrived, or -1 at the end of the file.
     */
    suspend fun read(offset: Long, into: ByteArray, at: Int, length: Int): Int {
        val id = checkNotNull(fileId) { "no file is open" }
        if (offset >= fileSize) return -1
        val count = minOf(length, readChunk).toLong().coerceAtMost(fileSize - offset).toInt()
        if (count <= 0) return -1
        // A read past 64 KiB costs one credit for each 64 KiB, and the server grants what it grants.
        val charge = (count + 65_535) / 65_536
        val ask = if (charge <= credits) count else minOf(count, 65_536)
        val body = LeWriter(49)
            .u16(49).u8(0x50).u8(0).u32(ask).u64(offset).bytes(id)
            .u32(0).u32(0).u32(0).u16(0).u16(0).u8(0)
        val request = message(COMMAND_READ, body.toByteArray(), creditCharge = (ask + 65_535) / 65_536)
        send(request)
        val response = receive(request.messageId)
        if (response.status == STATUS_END_OF_FILE) return -1
        response.requireStatus(STATUS_SUCCESS, "read")
        val r = response.bytes
        val dataOffset = r.u8(HEADER_SIZE + 2)
        val dataLength = r.u32(HEADER_SIZE + 4)
        if (dataLength < 0 || dataOffset + dataLength > r.size || dataLength > ask) throw SmbProtocolException("the server's read answer is malformed")
        r.copyInto(into, at, dataOffset, dataOffset + dataLength)
        return if (dataLength == 0) -1 else dataLength
    }

    /**
     * Closes the socket. The server closes the file and ends the session when the connection goes,
     * so a reader that is closed sends nothing more and never waits.
     */
    override fun close() {
        connection.close()
    }

    // Messages

    private class Request(val messageId: Long, val bytes: ByteArray)

    private fun message(command: Int, body: ByteArray, creditCharge: Int = 1, sign: Boolean = true): Request {
        val id = messageId
        messageId += maxOf(1, creditCharge)
        credits -= maxOf(1, creditCharge)
        val header = LeWriter(HEADER_SIZE + body.size)
        header.bytes(SMB2_MAGIC).u16(64).u16(creditCharge).u32(0).u16(command).u16(CREDITS_ASKED)
        header.u32(0).u32(0).u64(id).u32(0).u32(if (command == COMMAND_TREE_CONNECT) 0 else treeId).u64(sessionId).zeros(16)
        header.bytes(body)
        val bytes = header.toByteArray()
        val key = signingKey
        if (sign && key != null && !encrypting) {
            bytes.putU32(16, bytes.u32(16) or FLAG_SIGNED)
            signatureOf(key, bytes).copyInto(bytes, 48)
        }
        return Request(id, bytes)
    }

    /** The signature of [message], whose signature field holds zeros. */
    private fun signatureOf(key: ByteArray, message: ByteArray): ByteArray =
        if (dialect == SmbDialects.SMB_2_1) hmacSha256(key, message).copyOf(16) else aesCmac(key, message)

    /**
     * Checks the signature of a plain reply, as MS-SMB2 3.2.5.1.3 asks. A reply that is not signed,
     * or whose signature differs, ends the connection: it may come from a host between the player
     * and the server.
     */
    private fun verifySignature(message: ByteArray) {
        val key = checkNotNull(signingKey)
        if ((message.u32(16) and FLAG_SIGNED) == 0) throw SmbProtocolException("the server sent a reply without a signature in a signed session")
        val blank = message.copyOf()
        blank.fill(0, 48, 64)
        if (!sameBytes(signatureOf(key, blank), message, 48)) throw SmbProtocolException("a reply from the server failed its signature check")
    }

    private fun send(request: Request) {
        val payload = if (encrypting) seal(request.bytes) else request.bytes
        val framed = ByteArray(4 + payload.size)
        framed[1] = (payload.size ushr 16).toByte()
        framed[2] = (payload.size ushr 8).toByte()
        framed[3] = payload.size.toByte()
        payload.copyInto(framed, 4)
        connection.write(framed, 0, framed.size)
    }

    private fun seal(message: ByteArray): ByteArray {
        val nonce = ByteArray(16)
        noncePrefix.copyInto(nonce)
        nonce.putU64(4, nonceCounter++)
        if (cipher == CIPHER_AES_128_CCM) nonce.fill(0, 11, 16) else nonce.fill(0, 12, 16)
        val header = ByteArray(52)
        TRANSFORM_MAGIC.copyInto(header)
        nonce.copyInto(header, 20)
        header.putU32(36, message.size)
        header[42] = 1
        header.putU64(44, sessionId)
        val aad = header.copyOfRange(20, 52)
        val key = checkNotNull(encryptKey)
        val sealed = aead().seal(key, nonce, aad, message)
        sealed.copyInto(header, 4, sealed.size - 16, sealed.size)
        return header + sealed.copyOf(sealed.size - 16)
    }

    private fun unseal(frame: ByteArray): ByteArray {
        if (frame.size < 52) throw SmbProtocolException("the server sent a short encrypted message")
        val key = decryptKey ?: throw SmbProtocolException("the server encrypted a message before the session had keys")
        val size = frame.u32(36)
        if (size < 0 || 52 + size != frame.size) throw SmbProtocolException("the server's encrypted message has the wrong size")
        val nonce = frame.copyOfRange(20, 36)
        val aad = frame.copyOfRange(20, 52)
        if (frame.u64(44) != sessionId) throw SmbProtocolException("the server encrypted a message for another session")
        val sealed = frame.copyOfRange(52, frame.size) + frame.copyOfRange(4, 20)
        return aead().open(key, nonce, aad, sealed) ?: throw SmbProtocolException("a message from the server failed its integrity check")
    }

    private fun aead(): AeadCipher = if (cipher == CIPHER_AES_128_GCM) checkNotNull(platformGcm) else AesCcm

    private class Response(val bytes: ByteArray) {
        val status: Int get() = bytes.u32(8)
        val command: Int get() = bytes.u16(12)
        val credits: Int get() = bytes.u16(14)
        val flags: Int get() = bytes.u32(16)
        val messageId: Long get() = bytes.u64(24)
        val treeId: Int get() = bytes.u32(36)
        val sessionId: Long get() = bytes.u64(40)

        fun requireStatus(expected: Int, step: String) {
            if (status != expected) throw SmbStatusException(status, step)
        }
    }

    /**
     * The answer to [id]. An interim "pending" answer waits on for the final one. Once the session
     * has a signing key, a plain answer must carry a valid signature, and once it encrypts, every
     * answer must be encrypted.
     */
    private suspend fun receive(id: Long, timeout: Duration = responseTimeout): Response {
        val started = TimeSource.Monotonic.markNow()
        while (true) {
            val frame = readFrame(started, timeout)
            val sealed = frame.size >= 4 && frame.copyOf(4).contentEquals(TRANSFORM_MAGIC)
            if (encrypting && !sealed) throw SmbProtocolException("the server sent a plain reply in an encrypted session")
            val plain = if (sealed) unseal(frame) else frame
            if (plain.size < HEADER_SIZE || !plain.copyOf(4).contentEquals(SMB2_MAGIC)) {
                throw SmbProtocolException("the server sent something that is not an SMB 2 message")
            }
            val response = Response(plain)
            // An oplock break carries this id. The reader asks for no oplock, so it ignores one.
            if (response.messageId == UNSOLICITED_ID) continue
            // An interim answer is never signed (MS-SMB2 3.3.4.1.1), and the reader only waits on past it.
            val interim = (response.flags and FLAG_ASYNC) != 0 && response.status == STATUS_PENDING
            if (!sealed && !interim && signingKey != null) verifySignature(plain)
            credits += response.credits
            if (response.messageId != id || interim) continue
            return response
        }
    }

    private suspend fun readFrame(started: TimeSource.Monotonic.ValueTimeMark, timeout: Duration): ByteArray {
        val head = ByteArray(4)
        readFully(head, started, timeout)
        if (head[0].toInt() != 0) throw SmbProtocolException("the server sent a frame this reader does not know")
        val size = (head.u8(1) shl 16) or (head.u8(2) shl 8) or head.u8(3)
        val frame = ByteArray(size)
        readFully(frame, started, timeout)
        return frame
    }

    private suspend fun readFully(into: ByteArray, started: TimeSource.Monotonic.ValueTimeMark, timeout: Duration) {
        var filled = 0
        while (filled < into.size) {
            currentCoroutineContext().ensureActive()
            if (started.elapsedNow() > timeout) throw SmbTimeoutException(timeout)
            val count = connection.read(into, filled, into.size - filled, POLL)
            if (count < 0) throw SmbProtocolException("the server closed the connection")
            filled += count
        }
    }

    companion object {
        /** Connects, signs in, joins the share and opens the file of [address]. */
        suspend fun open(address: SmbAddress, connectTimeout: Duration = 10.seconds, responseTimeout: Duration = 30.seconds): SmbClient {
            val client = SmbClient(openTcp(address.host, address.port, connectTimeout), responseTimeout, address.minimumDialect)
            try {
                client.negotiate(requireSigning = address.user != null)
                client.signIn(address.user, address.password, address.domain)
                client.connectTree(address.host, address.share)
                client.openFile(address.path)
                return client
            } catch (failure: Throwable) {
                client.close()
                throw failure
            }
        }

        private val POLL: Duration = 250.milliseconds
        private const val MAX_READ = 1_048_576
        private const val CREDITS_ASKED = 64

        const val HEADER_SIZE: Int = 64
        private val SMB2_MAGIC = byteArrayOf(0xFE.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte())
        private val TRANSFORM_MAGIC = byteArrayOf(0xFD.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte())

        const val COMMAND_NEGOTIATE: Int = 0
        const val COMMAND_SESSION_SETUP: Int = 1
        const val COMMAND_TREE_CONNECT: Int = 3
        const val COMMAND_CREATE: Int = 5
        const val COMMAND_READ: Int = 8
        const val COMMAND_IOCTL: Int = 11
        private const val UNSOLICITED_ID = -1L

        const val FLAG_ASYNC: Int = 0x2
        const val FLAG_SIGNED: Int = 0x8
        const val SECURITY_SIGNING_ENABLED: Int = 0x1
        const val SECURITY_SIGNING_REQUIRED: Int = 0x2
        const val CAP_LARGE_MTU: Int = 0x4
        const val CAP_ENCRYPTION: Int = 0x40
        private const val CLIENT_CAPABILITIES = CAP_LARGE_MTU or CAP_ENCRYPTION
        const val FSCTL_VALIDATE_NEGOTIATE_INFO: Int = 0x00140204
        private const val IOCTL_IS_FSCTL = 1
        private const val VALIDATE_NEGOTIATE_ANSWER_SIZE = 24
        const val SESSION_FLAG_IS_GUEST: Int = 0x1
        const val SESSION_FLAG_IS_NULL: Int = 0x2
        const val SESSION_FLAG_ENCRYPT_DATA: Int = 0x4
        const val SHARE_FLAG_ENCRYPT_DATA: Int = 0x8000

        const val CIPHER_AES_128_CCM: Int = 1
        const val CIPHER_AES_128_GCM: Int = 2

        const val FILE_GENERIC_READ: Int = 0x00120089
        const val FILE_SHARE_READ: Int = 1
        const val FILE_SHARE_WRITE: Int = 2
        const val FILE_SHARE_DELETE: Int = 4
        const val FILE_OPEN: Int = 1
        const val FILE_NON_DIRECTORY_FILE: Int = 0x40

        const val STATUS_SUCCESS: Int = 0
        const val STATUS_PENDING: Int = 0x00000103
        const val STATUS_MORE_PROCESSING_REQUIRED: Int = 0xC0000016.toInt()
        const val STATUS_END_OF_FILE: Int = 0xC0000011.toInt()
        const val STATUS_LOGON_FAILURE: Int = 0xC000006D.toInt()
        const val STATUS_ACCESS_DENIED: Int = 0xC0000022.toInt()
        const val STATUS_OBJECT_NAME_NOT_FOUND: Int = 0xC0000034.toInt()
        const val STATUS_OBJECT_PATH_NOT_FOUND: Int = 0xC000003A.toInt()
        const val STATUS_BAD_NETWORK_NAME: Int = 0xC00000CC.toInt()
        const val STATUS_FILE_IS_A_DIRECTORY: Int = 0xC00000BA.toInt()
        const val STATUS_ACCOUNT_DISABLED: Int = 0xC0000072.toInt()
        const val STATUS_PASSWORD_EXPIRED: Int = 0xC0000071.toInt()
        const val STATUS_NOT_SUPPORTED: Int = 0xC00000BB.toInt()
    }
}

/** The server answered [status] to the [step] request. */
internal class SmbStatusException(val status: Int, val step: String) :
    Exception("the server answered ${statusName(status)} to the $step request")

/** The server asked for something this reader will not or cannot do. */
internal class SmbRefusedException(message: String) : Exception(message)

/** The server did not answer within [timeout]. */
internal class SmbTimeoutException(val timeout: Duration) : Exception("the server did not answer within $timeout")

internal fun statusName(status: Int): String = when (status) {
    SmbClient.STATUS_LOGON_FAILURE -> "STATUS_LOGON_FAILURE"
    SmbClient.STATUS_ACCESS_DENIED -> "STATUS_ACCESS_DENIED"
    SmbClient.STATUS_OBJECT_NAME_NOT_FOUND -> "STATUS_OBJECT_NAME_NOT_FOUND"
    SmbClient.STATUS_OBJECT_PATH_NOT_FOUND -> "STATUS_OBJECT_PATH_NOT_FOUND"
    SmbClient.STATUS_BAD_NETWORK_NAME -> "STATUS_BAD_NETWORK_NAME"
    SmbClient.STATUS_FILE_IS_A_DIRECTORY -> "STATUS_FILE_IS_A_DIRECTORY"
    SmbClient.STATUS_ACCOUNT_DISABLED -> "STATUS_ACCOUNT_DISABLED"
    SmbClient.STATUS_PASSWORD_EXPIRED -> "STATUS_PASSWORD_EXPIRED"
    SmbClient.STATUS_NOT_SUPPORTED -> "STATUS_NOT_SUPPORTED"
    else -> "status 0x" + (status.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0').uppercase()
}
