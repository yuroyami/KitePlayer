package io.github.yuroyami.kiteplayer.nfs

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
 * A file on an NFS export, read at any position (#1011). A seek only moves the position: the next
 * read asks the server for the bytes there, so seeking costs no more than reading. Reads go to the
 * server in blocks of up to 1 MiB, the largest the server takes, and a read inside the last block
 * is answered from it.
 *
 * A connection that fails during playback is opened again once, at the same position, before the
 * read fails.
 */
internal class NfsMediaIo private constructor(
    private val address: NfsAddress,
    private var client: NfsClient?,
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

    private suspend fun fill() = withContext(nfsDispatcher) {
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
                if (failure is NfsStatusException || failure is NfsRefusedException) {
                    throw MediaIoException("${address.redacted}: ${reasonOf(failure)}")
                }
                client?.close()
                client = null
                if (attempt++ >= 1) throw MediaIoException("${address.redacted}: ${reasonOf(failure)}")
            }
        }
    }

    private suspend fun reopen(): NfsClient {
        val opened = NfsClient.open(address)
        client = opened
        lastSize = opened.fileSize
        return opened
    }

    override suspend fun seek(position: Long) {
        require(position >= 0) { "cannot seek to $position" }
        this.position = position
    }

    /** The largest read the server takes, for the tests. */
    internal fun readChunk(): Int = client?.readChunk ?: 0

    override fun close() {
        if (closed) return
        closed = true
        client?.close()
        client = null
    }

    companion object {
        /**
         * Mounts the export of [address] and opens its file. Fails with a [PlaybackException] whose
         * error names the address by its host and file name, and says why in words.
         */
        suspend fun open(address: NfsAddress): NfsMediaIo = withContext(nfsDispatcher) {
            val client = try {
                NfsClient.open(address)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw PlaybackException(PlaybackError.SourceUnavailable(address.redacted, null, reasonOf(failure)))
            }
            NfsMediaIo(address, client)
        }

        /** Why an open or a read failed, in words. */
        internal fun reasonOf(failure: Exception): String = when (failure) {
            is NfsStatusException -> when (failure.status) {
                NfsStatus.NOENT -> if (failure.step == "mount") "the server has no export that holds that path" else "the export has no file at that path"
                NfsStatus.ISDIR -> "the path names a folder, not a file"
                NfsStatus.NOTDIR -> "a part of the path is a file, not a folder"
                NfsStatus.ACCES -> if (failure.step == "mount") {
                    "the server refused to mount the export for this device; it may be open only to some hosts, or need the insecure option"
                } else {
                    "the server denied access to the file for the user and group numbers the address claims"
                }
                NfsStatus.PERM ->
                    "the server refused the ${failure.step}; a Linux server refuses an app's requests unless the export has the insecure option"
                else -> failure.message.orEmpty()
            }
            is NfsRefusedException, is NfsProtocolException, is NfsTimeoutException, is MediaIoException -> failure.message.orEmpty()
            else -> failure::class.simpleName ?: "the connection failed"
        }
    }
}

/** Finds the NFS reader through discovery, for `nfs://` addresses only. */
internal class NfsMediaIoResolverProvider : MediaIoResolverProvider {
    override val id: String = "io.github.yuroyami.kiteplayer.nfs"

    override fun create(): MediaIoResolver = MediaIoResolver { uri -> addressOf(uri)?.let { NfsMediaIo.open(it) } }

    /**
     * With a proxy set, an NFS connection would go past it, so an `nfs://` address fails with
     * [PlaybackError.ConfigurationInvalid] and every other address is left to other providers
     * (#1005). The player refuses such an item before it asks any provider, and this resolver
     * refuses it again for a caller that asks it directly.
     */
    override fun createWith(context: OpenContext): MediaIoResolver? =
        if (context.proxy == null) null else MediaIoResolver { uri -> if (addressOf(uri) != null) refuseBehindProxy() else null }

    private fun addressOf(uri: String): NfsAddress? = try {
        NfsAddress.parse(uri)
    } catch (malformed: IllegalArgumentException) {
        throw PlaybackException(PlaybackError.ConfigurationInvalid(malformed.message ?: "the nfs address is malformed"))
    }

    private fun refuseBehindProxy(): Nothing =
        throw PlaybackException(PlaybackError.ConfigurationInvalid("an nfs item cannot go through the proxy"))
}
