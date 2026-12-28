package io.github.yuroyami.kiteplayer.smb

import io.github.yuroyami.kiteplayer.io.Connection
import io.github.yuroyami.kiteplayer.io.RemoteFile
import io.github.yuroyami.kiteplayer.io.ShareName
import io.github.yuroyami.kiteplayer.io.connectTcp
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
    private val host: String,
    private val responseTimeout: Duration,
    private val minimumDialect: Int,
    private val random: (Int) -> ByteArray,
) : RemoteFile {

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
    private val clientGuid = random(16)
    private var offered: List<Int> = emptyList()
    private var securityMode = SECURITY_SIGNING_ENABLED

    private val noncePrefix = random(4)
    private var nonceCounter = 0L

    private var fileId: ByteArray? = null

    /** The size of the open file, in bytes. */
    override var fileSize: Long = 0
        private set

    /** The largest read one request may ask for. */
    override val readChunk: Int get() = minOf(maxReadSize, MAX_READ)

    /**
     * The frame that arrives, and once a [read] returned, the answer that holds its bytes. One array
     * serves every reply, with room for the tag of an encrypted one behind it (#1342).
     */
    override var data: ByteArray = ByteArray(0)
        private set
    override var dataStart: Int = 0
        private set

    // How much of the current frame has arrived. A cancelled read leaves its frame half read here, and
    // the next request takes the rest before its own answer (#1472).
    private val frameHead = ByteArray(4)
    private var headRead = 0
    private var frameSize = 0
    private var frameRead = 0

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
        body.u16(1).u16(38).u32(0).u16(1).u16(32).u16(1).bytes(random(32))
        body.align(8)
        // Encryption: CCM first where GCM is missing, GCM first where the platform has it.
        val ciphers = if (platformGcm != null) listOf(CIPHER_AES_128_GCM, CIPHER_AES_128_CCM) else listOf(CIPHER_AES_128_CCM)
        body.u16(2).u16(2 + 2 * ciphers.size).u32(0).u16(ciphers.size)
        ciphers.forEach { body.u16(it) }

        val request = message(COMMAND_NEGOTIATE, body.toByteArray(), creditCharge = 0, sign = false)
        send(request)
        val response = receive(request.messageId, "negotiate")
        if (response.status != STATUS_SUCCESS && minimumDialect > SmbDialects.SMB_2_1) {
            throw SmbRefusedException("the server speaks no SMB version from ${dialectName(minimumDialect)} up, the lowest the address allows")
        }
        response.requireStatus(STATUS_SUCCESS)
        val r = response.whole()
        val b = HEADER_SIZE
        response.need(b + 64)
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
                if (at < 0 || at > r.size - 8) return@repeat
                val type = r.u16(at)
                val length = r.u16(at + 2)
                if (type == 2 && length >= 4 && at + 12 <= r.size) cipher = r.u16(at + 10)
                at += 8 + length
                at = (at + 7) and 7.inv()
            }
        } else if (dialect >= SmbDialects.SMB_3_0) {
            cipher = CIPHER_AES_128_CCM
        }
    }

    // Session setup

    private suspend fun signIn(user: String?, password: String, domain: String) {
        val ntlm = NtlmSignIn(user, password, domain, random(8))
        var sessionHash = preauthHash
        val first = message(COMMAND_SESSION_SETUP, sessionSetupBody(ntlm.negotiate()), sign = false)
        send(first)
        if (dialect == SmbDialects.SMB_3_1_1) sessionHash = sha512(sessionHash, first.bytes)
        val challenge = receive(first.messageId, "sign-in")
        if (challenge.status != STATUS_MORE_PROCESSING_REQUIRED) challenge.requireStatus(STATUS_SUCCESS)
        sessionId = challenge.sessionId
        if (dialect == SmbDialects.SMB_3_1_1) sessionHash = sha512(sessionHash, challenge.whole())

        val second = message(COMMAND_SESSION_SETUP, sessionSetupBody(ntlm.authenticate(securityBuffer(challenge))), sign = false)
        send(second)
        if (dialect == SmbDialects.SMB_3_1_1) sessionHash = sha512(sessionHash, second.bytes)
        val done = receive(second.messageId, "sign-in")
        done.requireStatus(STATUS_SUCCESS)
        if (ntlm.anonymous) return
        // A guest or null session has no key, so it could sign nothing that follows. A sign-in with
        // a password refuses it, whether the server chose it or a host on the way forged the flag.
        val flags = done.u16(HEADER_SIZE + 2)
        if ((flags and (SESSION_FLAG_IS_GUEST or SESSION_FLAG_IS_NULL)) != 0) {
            throw SmbRefusedException("the server signed in as a guest, not as the user, and a guest session cannot be signed; leave the user out of the address to play as a guest")
        }
        val key = ntlm.sessionKey ?: throw SmbProtocolException("the sign-in gave no session key")
        deriveKeys(key, sessionHash)
        // The server signs this reply with the new key, so the flags in it are trusted only after the check.
        verifySignature(done)
        if ((flags and SESSION_FLAG_ENCRYPT_DATA) != 0) startEncrypting()
    }

    private fun sessionSetupBody(token: ByteArray): ByteArray = LeWriter(24 + token.size)
        .u16(25).u8(0).u8(securityMode).u32(0).u32(0).u16(HEADER_SIZE + 24).u16(token.size).u64(0)
        .bytes(token)
        .toByteArray()

    private fun securityBuffer(response: Response): ByteArray {
        val offset = response.u16(HEADER_SIZE + 4)
        return response.copy(offset, offset + response.u16(HEADER_SIZE + 6))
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
        val response = receive(request.messageId, "share")
        response.requireStatus(STATUS_SUCCESS)
        treeId = response.treeId
        val shareFlags = response.u32(HEADER_SIZE + 4)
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
        val response = control(FSCTL_VALIDATE_NEGOTIATE_INFO, ByteArray(16) { -1 }, inputBytes, VALIDATE_NEGOTIATE_ANSWER_SIZE, "negotiation check")
        if (response.status != STATUS_SUCCESS) {
            throw SmbRefusedException("the server did not confirm the SMB ${dialectName(dialect)} negotiation (${statusName(response.status)})")
        }
        val r = response.whole()
        val outputOffset = response.u32(HEADER_SIZE + 32)
        val outputCount = response.u32(HEADER_SIZE + 36)
        if (outputCount < VALIDATE_NEGOTIATE_ANSWER_SIZE || outputOffset < HEADER_SIZE || outputOffset > r.size - VALIDATE_NEGOTIATE_ANSWER_SIZE) {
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

    /** One control request for [id], whose answer holds at most [answerSize] bytes. */
    private suspend fun control(code: Int, id: ByteArray, input: ByteArray, answerSize: Int, step: String): Response {
        val body = LeWriter(56 + input.size)
            .u16(57).u16(0).u32(code).bytes(id)
            .u32(HEADER_SIZE + 56).u32(input.size).u32(0)
            .u32(0).u32(0).u32(answerSize)
            .u32(IOCTL_IS_FSCTL).u32(0)
            .bytes(input)
        val request = message(COMMAND_IOCTL, body.toByteArray())
        send(request)
        return receive(request.messageId, step)
    }

    private suspend fun openFile(path: String) {
        val response = create(path, FILE_GENERIC_READ, FILE_NON_DIRECTORY_FILE, "file")
        fileSize = response.u64(HEADER_SIZE + 48)
        if (fileSize < 0) throw SmbProtocolException("the server gave the file a size of $fileSize bytes")
    }

    /** Opens what stands at [path] in the share, and keeps its id in [fileId]. */
    private suspend fun create(path: String, access: Int, options: Int, step: String): Response {
        val name = path.utf16le()
        val body = LeWriter(56 + name.size)
            .u16(57).u8(0).u8(0).u32(2).u64(0).u64(0)
            .u32(access).u32(0).u32(FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE)
            .u32(FILE_OPEN).u32(options)
            .u16(HEADER_SIZE + 56).u16(name.size).u32(0).u32(0)
            .bytes(name)
        // The body has at least one byte behind its fixed part, also for the share's own folder, which has no name.
        if (name.isEmpty()) body.u8(0)
        val request = message(COMMAND_CREATE, body.toByteArray())
        send(request)
        val response = receive(request.messageId, step)
        response.requireStatus(STATUS_SUCCESS)
        fileId = response.copy(HEADER_SIZE + 64, HEADER_SIZE + 80)
        return response
    }

    /** The next names of the open folder, as many as one answer holds, or null after the last (#1566). */
    suspend fun nextNames(): List<ShareName>? {
        val id = checkNotNull(fileId) { "no folder is open" }
        val all = "*".utf16le()
        val body = LeWriter(32 + all.size)
            .u16(33).u8(FILE_DIRECTORY_INFORMATION).u8(0).u32(0).bytes(id)
            .u16(HEADER_SIZE + 32).u16(all.size).u32(NAMES_ANSWER_SIZE)
            .bytes(all)
        val request = message(COMMAND_QUERY_DIRECTORY, body.toByteArray())
        send(request)
        val response = receive(request.messageId, "folder")
        if (response.status == STATUS_NO_MORE_FILES || response.status == STATUS_NO_SUCH_FILE) return null
        response.requireStatus(STATUS_SUCCESS)
        val start = response.u16(HEADER_SIZE + 2)
        val end = response.u32(HEADER_SIZE + 4).let { if (it in 0..NAMES_ANSWER_SIZE) start + it else throw SmbProtocolException("the server's list of names is malformed") }
        response.need(end)
        val names = ArrayList<ShareName>()
        var at = start
        while (at < end) {
            val next = response.u32(at)
            val nameSize = response.u32(at + 60)
            if (nameSize !in 0..end - at || at + 64 + nameSize > end) throw SmbProtocolException("the server's list of names is malformed")
            val name = response.copy(at + 64, at + 64 + nameSize).let { it.utf16le(0, it.size) }
            val changed = response.u64(at + 24)
            val folder = response.u32(at + 56) and FILE_ATTRIBUTE_DIRECTORY != 0
            if (name != "." && name != "..") {
                names += ShareName(name, folder, response.u64(at + 40).takeIf { it >= 0 }, if (changed <= 0) null else changed / 10_000 - MILLIS_FROM_1601_TO_1970)
            }
            if (next == 0) break
            if (next < 64 || next > end - at) throw SmbProtocolException("the server's list of names is malformed")
            at += next
        }
        return names
    }

    /** The shares of the server, asked on its pipe `srvsvc` (#1566). */
    suspend fun shares(): List<ShareName> {
        val pipe = Pipe()
        pipe.send(SmbShareList.bind())
        SmbShareList.checkBound(pipe.next())
        pipe.send(SmbShareList.request(host))
        var answer = ByteArray(0)
        while (true) {
            val piece = pipe.next()
            answer += SmbShareList.payload(piece)
            if (SmbShareList.isLast(piece)) return SmbShareList.shares(answer)
            if (answer.size > MAX_SHARE_LIST) throw SmbProtocolException("the server's list of shares has no end")
        }
    }

    /** The open pipe, which gives an answer in pieces of its own size, whatever one request brings back. */
    private inner class Pipe {
        private val id = checkNotNull(fileId) { "no pipe is open" }
        private var waiting = ByteArray(0)

        suspend fun send(message: ByteArray) {
            val response = control(FSCTL_PIPE_TRANSCEIVE, id, message, NAMES_ANSWER_SIZE, SHARE_LIST)
            take(response, response.u32(HEADER_SIZE + 32), HEADER_SIZE + 36)
        }

        suspend fun next(): ByteArray {
            while (true) {
                val size = SmbShareList.sizeOf(waiting)
                if (size != null && waiting.size >= size) {
                    val piece = waiting.copyOf(size)
                    waiting = waiting.copyOfRange(size, waiting.size)
                    return piece
                }
                val request = message(COMMAND_READ, readBody(id, 0, NAMES_ANSWER_SIZE))
                send(request)
                val response = receive(request.messageId, SHARE_LIST)
                take(response, response.u8(HEADER_SIZE + 2), HEADER_SIZE + 4)
            }
        }

        private fun take(response: Response, from: Int, sizeAt: Int) {
            // The answer goes on in the next read.
            if (response.status != STATUS_BUFFER_OVERFLOW) response.requireStatus(STATUS_SUCCESS)
            val size = response.u32(sizeAt)
            if (from < 0 || size !in 1..NAMES_ANSWER_SIZE) throw SmbProtocolException("the server's list of shares ends early")
            waiting += response.copy(from, from + size)
        }
    }

    private fun readBody(id: ByteArray, offset: Long, count: Int): ByteArray = LeWriter(49)
        .u16(49).u8(0x50).u8(0).u32(count).u64(offset).bytes(id)
        .u32(0).u32(0).u32(0).u16(0).u16(0).u8(0)
        .toByteArray()

    /** The server decides where the file ends, so one that has grown since the open reads on (#1482). */
    override suspend fun read(offset: Long, length: Int): Int {
        val id = checkNotNull(fileId) { "no file is open" }
        val count = minOf(length, readChunk)
        // A read past 64 KiB costs one credit for each 64 KiB, and the server grants what it grants.
        val charge = (count + 65_535) / 65_536
        val ask = if (charge <= credits) count else minOf(count, 65_536)
        val request = message(COMMAND_READ, readBody(id, offset, ask), creditCharge = (ask + 65_535) / 65_536)
        send(request)
        val response = receive(request.messageId, "read")
        if (response.status == STATUS_END_OF_FILE) return -1
        response.requireStatus(STATUS_SUCCESS)
        val dataOffset = response.u8(HEADER_SIZE + 2)
        val dataLength = response.u32(HEADER_SIZE + 4)
        if (dataLength !in 0..ask) throw SmbProtocolException("the server's read answer is malformed")
        response.need(dataOffset + dataLength)
        dataStart = response.start + dataOffset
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
    private fun verifySignature(response: Response) {
        val key = checkNotNull(signingKey)
        if ((response.flags and FLAG_SIGNED) == 0) throw SmbTamperedException("the server sent a reply without a signature in a signed session")
        // The signature covers the header with its own 16 bytes blank, so only the header is copied.
        val header = response.copy(0, HEADER_SIZE)
        val signature = header.copyOfRange(48, 64)
        header.fill(0, 48, 64)
        val from = response.start + HEADER_SIZE
        val to = response.start + response.size
        val expected = if (dialect == SmbDialects.SMB_2_1) hmacSha256(key, header, response.bytes, from, to).copyOf(16) else aesCmac(key, header, response.bytes, from, to)
        if (!sameBytes(expected, signature, 0)) throw SmbTamperedException("a reply from the server failed its signature check")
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

    /** Decrypts the frame in [data] where it stands, and answers the message inside it. */
    private fun unseal(step: String): Response {
        val frame = data
        if (frameSize < 52) throw SmbProtocolException("the server sent a short encrypted message")
        val key = decryptKey ?: throw SmbProtocolException("the server encrypted a message before the session had keys")
        val size = frame.u32(36)
        if (size < 0 || 52 + size != frameSize) throw SmbProtocolException("the server's encrypted message has the wrong size")
        if (frame.u64(44) != sessionId) throw SmbProtocolException("the server encrypted a message for another session")
        val nonce = frame.copyOfRange(20, 36)
        val aad = frame.copyOfRange(20, 52)
        // The cipher wants the tag behind the text, where the array has room for it.
        frame.copyInto(frame, 52 + size, 4, 20)
        if (!aead().openInPlace(key, nonce, aad, frame, 52, size)) throw SmbTamperedException("a message from the server failed its integrity check")
        return Response(frame, 52, size, step)
    }

    private fun aead(): AeadCipher = if (cipher == CIPHER_AES_128_GCM) checkNotNull(platformGcm) else AesCcm

    /**
     * One message, which stands in [bytes] from [start] on and stays there until the next request. A
     * number past its end fails with the [step] the message answers (#1323).
     */
    private class Response(val bytes: ByteArray, val start: Int, val size: Int, val step: String) {
        val status: Int get() = u32(8)
        val credits: Int get() = u16(14)
        val flags: Int get() = u32(16)
        val messageId: Long get() = u64(24)
        val treeId: Int get() = u32(36)
        val sessionId: Long get() = u64(40)

        fun requireStatus(expected: Int) {
            if (status != expected) throw SmbStatusException(status, step)
        }

        fun need(end: Int) {
            if (end > size) throw SmbProtocolException("the server's answer to the $step request is too short")
        }

        fun u8(at: Int): Int = at.also { need(it + 1) }.let { bytes.u8(start + it) }

        fun u16(at: Int): Int = at.also { need(it + 2) }.let { bytes.u16(start + it) }

        fun u32(at: Int): Int = at.also { need(it + 4) }.let { bytes.u32(start + it) }

        fun u64(at: Int): Long = at.also { need(it + 8) }.let { bytes.u64(start + it) }

        fun copy(from: Int, to: Int): ByteArray {
            need(to)
            return bytes.copyOfRange(start + from, start + to)
        }

        fun whole(): ByteArray = copy(0, size)
    }

    /**
     * The answer to [id], the [step] request. An interim "pending" answer waits on for the final one.
     * Once the session has a signing key, a plain answer must carry a valid signature, and once it
     * encrypts, every answer must be encrypted. The answer to a request whose caller is gone is
     * checked like any other and then dropped. A server that sends [MAX_PASSED_OVER] of those in a row
     * ends the connection.
     */
    private suspend fun receive(id: Long, step: String): Response {
        repeat(MAX_PASSED_OVER) {
            readFrame()
            val sealed = frameSize >= 4 && startsWith(data, 0, TRANSFORM_MAGIC)
            if (encrypting && !sealed) throw SmbProtocolException("the server sent a plain reply in an encrypted session")
            val response = if (sealed) unseal(step) else Response(data, 0, frameSize, step)
            if (response.size < HEADER_SIZE || !startsWith(response.bytes, response.start, SMB2_MAGIC)) {
                throw SmbProtocolException("the server sent something that is not an SMB 2 message")
            }
            // An oplock break carries this id. The reader asks for no oplock, so it ignores one.
            if (response.messageId == UNSOLICITED_ID) return@repeat
            // An interim answer is never signed (MS-SMB2 3.3.4.1.1), and the reader only waits on past it.
            val interim = (response.flags and FLAG_ASYNC) != 0 && response.status == STATUS_PENDING
            if (!sealed && !interim && signingKey != null) verifySignature(response)
            credits = minOf(credits + response.credits, MAX_CREDITS)
            if (response.messageId == id && !interim) return response
        }
        throw SmbProtocolException("the server sent $MAX_PASSED_OVER messages and none was the answer to the $step request")
    }

    private fun startsWith(bytes: ByteArray, at: Int, magic: ByteArray): Boolean = magic.indices.all { bytes[at + it] == magic[it] }

    /**
     * Reads the next frame into [data], going on where a cancelled read stopped. The buffer grows with the
     * bytes that arrive, not with the size the frame names.
     */
    private suspend fun readFrame() {
        var lastByte = TimeSource.Monotonic.markNow()
        suspend fun some(into: ByteArray, from: Int, to: Int): Int {
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = connection.read(into, from, to - from, POLL)
                if (count < 0) throw SmbProtocolException("the server closed the connection")
                if (count > 0) {
                    lastByte = TimeSource.Monotonic.markNow()
                    return count
                }
                // Silence, not the time of the whole answer: a slow link still delivers (#1244).
                if (lastByte.elapsedNow() > responseTimeout) throw SmbTimeoutException(responseTimeout)
            }
        }
        if (headRead < 4) {
            while (headRead < 4) headRead += some(frameHead, headRead, 4)
            if (frameHead[0].toInt() != 0) throw SmbProtocolException("the server sent a frame this reader does not know")
            frameSize = (frameHead.u8(1) shl 16) or (frameHead.u8(2) shl 8) or frameHead.u8(3)
            if (frameSize > MAX_FRAME) throw SmbProtocolException("the server sent a frame of $frameSize bytes")
            frameRead = 0
            val room = minOf(frameSize, FIRST_ROOM) + TAG_ROOM
            if (data.size < room) data = ByteArray(room)
        }
        while (frameRead < frameSize) {
            if (frameRead + TAG_ROOM == data.size) data = data.copyOf(minOf(frameSize + TAG_ROOM, data.size * 2))
            frameRead += some(data, frameRead, minOf(frameSize, data.size - TAG_ROOM))
        }
        headRead = 0
    }

    companion object {
        /**
         * Connects, signs in, joins the share and opens the file of [address]. A test gives [connect] a
         * recorded server, and [random] the numbers of the recording.
         */
        suspend fun open(
            address: SmbAddress,
            connectTimeout: Duration = 10.seconds,
            responseTimeout: Duration = 10.seconds,
            random: (Int) -> ByteArray = ::secureRandomBytes,
            connect: suspend (host: String, port: Int, timeout: Duration) -> Connection = ::connectTcp,
        ): SmbClient = signedIn(address, connectTimeout, responseTimeout, random, connect) {
            connectTree(address.host, address.share)
            openFile(address.path)
        }

        /**
         * As [open], for a folder: [nextNames] then gives what is in it. For an address with no share it
         * opens the pipe that [shares] asks.
         */
        suspend fun openFolder(
            address: SmbAddress,
            connectTimeout: Duration = 10.seconds,
            responseTimeout: Duration = 10.seconds,
            random: (Int) -> ByteArray = ::secureRandomBytes,
            connect: suspend (host: String, port: Int, timeout: Duration) -> Connection = ::connectTcp,
        ): SmbClient = signedIn(address, connectTimeout, responseTimeout, random, connect) {
            if (address.share.isEmpty()) {
                connectTree(address.host, "IPC$")
                val _ = create("srvsvc", PIPE_ACCESS, 0, SHARE_LIST)
            } else {
                connectTree(address.host, address.share)
                val _ = create(address.path, FILE_GENERIC_READ, FILE_DIRECTORY_FILE, "folder")
            }
        }

        private suspend fun signedIn(
            address: SmbAddress,
            connectTimeout: Duration,
            responseTimeout: Duration,
            random: (Int) -> ByteArray,
            connect: suspend (host: String, port: Int, timeout: Duration) -> Connection,
            open: suspend SmbClient.() -> Unit,
        ): SmbClient {
            val client = SmbClient(connect(address.host, address.port, connectTimeout), address.host, responseTimeout, address.minimumDialect, random)
            try {
                client.negotiate(requireSigning = address.user != null)
                client.signIn(address.user, address.password, address.domain)
                client.open()
                return client
            } catch (failure: Throwable) {
                client.close()
                throw failure
            }
        }

        private val POLL: Duration = 250.milliseconds
        private const val MAX_READ = 1_048_576

        /** Room for the largest answer to a read, and for the headers around it. */
        private const val MAX_FRAME = MAX_READ + 65_536
        private const val FIRST_ROOM = 65_536
        private const val MAX_PASSED_OVER = 1000
        private const val MAX_CREDITS = 65_535

        /** Room for a cipher's tag behind the frame. */
        private const val TAG_ROOM = 16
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
        const val COMMAND_QUERY_DIRECTORY: Int = 14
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
        const val FILE_DIRECTORY_FILE: Int = 0x1

        /** To read and to write, as a question on a pipe needs. */
        private const val PIPE_ACCESS = 0x0012019F
        private const val FSCTL_PIPE_TRANSCEIVE = 0x0011C017
        private const val FILE_DIRECTORY_INFORMATION = 1
        private const val FILE_ATTRIBUTE_DIRECTORY = 0x10

        /** What one credit pays for. */
        private const val NAMES_ANSWER_SIZE = 65_536
        private const val MAX_SHARE_LIST = 16 * 1024 * 1024
        private const val SHARE_LIST = "list of shares"
        private const val MILLIS_FROM_1601_TO_1970 = 11_644_473_600_000L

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
        const val STATUS_NOT_A_DIRECTORY: Int = 0xC0000103.toInt()
        private const val STATUS_NO_MORE_FILES = 0x80000006.toInt()
        private const val STATUS_NO_SUCH_FILE = 0xC000000F.toInt()
        private const val STATUS_BUFFER_OVERFLOW = 0x80000005.toInt()
        const val STATUS_NOT_SUPPORTED: Int = 0xC00000BB.toInt()
        const val STATUS_PATH_NOT_COVERED: Int = 0xC0000257.toInt()
    }
}

/** The server answered [status] to the [step] request. */
internal class SmbStatusException(val status: Int, val step: String) :
    Exception("the server answered ${statusName(status)} to the $step request")

/** The server asked for something this reader will not or cannot do. */
internal class SmbRefusedException(message: String) : Exception(message)

/** A reply did not match its signature or its cipher's tag, so something changed it on the way. */
internal class SmbTamperedException(message: String) : Exception(message)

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
    SmbClient.STATUS_NOT_A_DIRECTORY -> "STATUS_NOT_A_DIRECTORY"
    SmbClient.STATUS_NOT_SUPPORTED -> "STATUS_NOT_SUPPORTED"
    SmbClient.STATUS_PATH_NOT_COVERED -> "STATUS_PATH_NOT_COVERED"
    else -> "status 0x" + (status.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0').uppercase()
}
