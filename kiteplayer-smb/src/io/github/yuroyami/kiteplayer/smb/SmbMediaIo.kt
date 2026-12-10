package io.github.yuroyami.kiteplayer.smb

import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.io.MediaIoException
import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * A file on an SMB share, read at any position (#704). A seek only moves the position: the next
 * read asks the server for the bytes there, so seeking costs no more than reading. Reads go to the
 * server in blocks of up to 1 MiB, the largest the server takes, and a read inside the last block
 * is answered from it.
 *
 * A connection that fails during playback is opened again once, at the same position, before the
 * read fails.
 */
internal class SmbMediaIo private constructor(
    private val address: SmbAddress,
    private var client: SmbClient?,
) : MediaIo {
    private var position = 0L
    private var closed = false

    private var block = ByteArray(0)
    private var blockStart = 0L
    private var blockLength = 0

    /** The file's size when it was last opened. */
    private var lastSize = client?.fileSize ?: 0L

    override val size: Long get() = lastSize

    override val seekable: Boolean get() = true

    override val location: String? get() = null

    override suspend fun read(into: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        check(!closed) { "the reader is closed" }
        if (position >= lastSize) return -1
        if (position < blockStart || position >= blockStart + blockLength) fill()
        if (blockLength <= 0) return -1
        val from = (position - blockStart).toInt()
        val count = minOf(length, blockLength - from)
        block.copyInto(into, offset, from, from + count)
        position += count
        return count
    }

    private suspend fun fill() = withContext(smbDispatcher) {
        var attempt = 0
        while (true) {
            try {
                val active = client ?: reopen()
                if (block.size < active.readChunk) block = ByteArray(active.readChunk)
                val count = active.read(position, block, 0, active.readChunk)
                blockStart = position
                blockLength = maxOf(count, 0)
                return@withContext
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is SmbStatusException) throw MediaIoException("${address.redacted}: ${failure.message}")
                client?.close()
                client = null
                if (attempt++ >= 1) throw MediaIoException("${address.redacted}: ${failure.message ?: "the read failed"}")
            }
        }
    }

    private suspend fun reopen(): SmbClient {
        val opened = SmbClient.open(address)
        client = opened
        lastSize = opened.fileSize
        return opened
    }

    override suspend fun seek(position: Long) {
        require(position >= 0) { "cannot seek to $position" }
        this.position = position
    }

    /** The cipher the connection encrypts with, or 0 while it does not, for the tests. */
    internal fun encryptionCipher(): Int = client?.encryptionCipher ?: 0

    /** The dialect the connection speaks, for the tests. */
    internal fun dialect(): Int = client?.dialect ?: 0

    override fun close() {
        if (closed) return
        closed = true
        client?.close()
        client = null
    }

    companion object {
        /**
         * Signs in to the server of [address] and opens its file. Fails with a [PlaybackException]
         * whose error names the address without its user name or password, and says why.
         */
        suspend fun open(address: SmbAddress): SmbMediaIo = withContext(smbDispatcher) {
            val client = try {
                SmbClient.open(address)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw PlaybackException(PlaybackError.SourceUnavailable(address.redacted, null, reasonOf(failure)))
            }
            SmbMediaIo(address, client)
        }

        /** Why an open failed, in words, never with the password or the cause's own text about it. */
        internal fun reasonOf(failure: Exception): String = when (failure) {
            is SmbStatusException -> when (failure.status) {
                SmbClient.STATUS_LOGON_FAILURE -> "the server refused the user name or password"
                SmbClient.STATUS_ACCOUNT_DISABLED -> "the server says the account is disabled"
                SmbClient.STATUS_PASSWORD_EXPIRED -> "the server says the password has expired"
                SmbClient.STATUS_ACCESS_DENIED -> "the server denied access to the ${failure.step}"
                SmbClient.STATUS_BAD_NETWORK_NAME -> "the server has no share of that name"
                SmbClient.STATUS_OBJECT_NAME_NOT_FOUND, SmbClient.STATUS_OBJECT_PATH_NOT_FOUND -> "the share has no file at that path"
                SmbClient.STATUS_FILE_IS_A_DIRECTORY -> "the path names a folder, not a file"
                else -> failure.message.orEmpty()
            }
            is SmbRefusedException, is SmbProtocolException, is SmbTimeoutException, is MediaIoException -> failure.message.orEmpty()
            else -> failure::class.simpleName ?: "the connection failed"
        }
    }
}

/** Finds the SMB reader through discovery, for `smb://` addresses only. */
internal class SmbMediaIoResolverProvider : MediaIoResolverProvider {
    override val id: String = "io.github.yuroyami.kiteplayer.smb"

    override fun create(): MediaIoResolver = MediaIoResolver { uri -> addressOf(uri)?.let { SmbMediaIo.open(it) } }

    /**
     * With a proxy set, an SMB connection would go past it, so an `smb://` address fails with
     * [PlaybackError.ConfigurationInvalid] and every other address is left to other providers
     * (#1005). The player refuses such an item before it asks any provider, and this resolver
     * refuses it again for a caller that asks it directly.
     */
    override fun createWith(context: OpenContext): MediaIoResolver? =
        if (context.proxy == null) null else MediaIoResolver { uri -> if (addressOf(uri) != null) refuseBehindProxy() else null }

    private fun addressOf(uri: String): SmbAddress? = try {
        SmbAddress.parse(uri)
    } catch (malformed: IllegalArgumentException) {
        throw PlaybackException(PlaybackError.ConfigurationInvalid(malformed.message ?: "the smb address is malformed"))
    }

    private fun refuseBehindProxy(): Nothing =
        throw PlaybackException(PlaybackError.ConfigurationInvalid("an smb item cannot go through the proxy"))
}
