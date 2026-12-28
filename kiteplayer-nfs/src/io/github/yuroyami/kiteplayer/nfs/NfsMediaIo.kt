package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.MediaIoResolver
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.SourceFailureReason
import io.github.yuroyami.kiteplayer.io.MediaIoException
import io.github.yuroyami.kiteplayer.io.RemoteFailure
import io.github.yuroyami.kiteplayer.io.RemoteFileMediaIo
import io.github.yuroyami.kiteplayer.io.openOn
import io.github.yuroyami.kiteplayer.spi.MediaIoResolverProvider
import io.github.yuroyami.kiteplayer.spi.OpenContext
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The reader of a file on an NFS export (#1011): [RemoteFileMediaIo] over an [NfsClient], which has the
 * rules for its reads and for a connection that is lost.
 */
internal object NfsMediaIo {
    /**
     * Mounts the export of [address] and opens its file, for a player whose stall limit is [stall].
     * Fails with a [PlaybackException] whose error names the address by its host and file name, and
     * says why in words.
     */
    suspend fun open(address: NfsAddress, stall: Duration = DEFAULT_STALL): RemoteFileMediaIo {
        val silence = RemoteFileMediaIo.silenceLimit(stall)
        suspend fun connect() = NfsClient.open(address, connectTimeout = silence, responseTimeout = silence, patience = stall)
        // A server that starts again answers before its services are up, so a refusal is no last word then.
        suspend fun reconnect() = try {
            connect()
        } catch (refused: NfsRefusedException) {
            throw MediaIoException(refused.message.orEmpty())
        }
        return openOn(nfsDispatcher) {
            val client = try {
                connect()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw PlaybackException(PlaybackError.SourceUnavailable(address.redacted, null, reasonOf(failure), whyOf(failure)))
            }
            RemoteFileMediaIo(client, address.redacted, nfsDispatcher, RemoteFileMediaIo.reconnectLimit(stall), ::reconnect, ::classify, ::reasonOf)
        }
    }

    /** The stall limit of a caller that has no player. */
    private val DEFAULT_STALL = 30.seconds

    private fun classify(failure: Exception): RemoteFailure = when (failure) {
        // A server that started again may not know the handle, and a new lookup finds the file (#1263).
        is NfsStatusException -> if (failure.status == NfsStatus.STALE) RemoteFailure.Stale else RemoteFailure.Final
        is NfsRefusedException -> RemoteFailure.Final
        else -> RemoteFailure.Lost
    }

    /** The typed reason of an open that failed (#1802). */
    internal fun whyOf(failure: Exception): SourceFailureReason = when (failure) {
        is NfsStatusException -> when (failure.status) {
            NfsStatus.NOENT, NfsStatus.ISDIR, NfsStatus.NOTDIR -> SourceFailureReason.NotFound
            NfsStatus.ACCES, NfsStatus.PERM -> SourceFailureReason.NotAllowed
            else -> SourceFailureReason.Other
        }
        is NfsTimeoutException -> SourceFailureReason.NoAnswer
        is MediaIoException -> failure.reason
        else -> SourceFailureReason.Other
    }

    /** [reasonOf] for a folder that was to be listed (#1566). */
    internal fun folderReasonOf(failure: Exception): String = when {
        failure !is NfsStatusException || failure.step == "mount" -> reasonOf(failure)
        failure.status == NfsStatus.NOENT -> "the export has no folder at that path"
        failure.status == NfsStatus.NOTDIR && failure.step == FOLDER_STEP -> "the path names a file, not a folder"
        failure.status == NfsStatus.ACCES -> "the server denied access to the folder for the user and group numbers the address claims"
        else -> reasonOf(failure)
    }

    /** Why an open or a read failed, in words, never with the name of a class (#1323). */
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
        else -> "the server's answer could not be read"
    }
}

/** The connection under this reader, for the tests. */
internal val RemoteFileMediaIo.nfs: NfsClient? get() = current as? NfsClient

/** Finds the NFS reader through discovery, for `nfs://` addresses only. */
internal class NfsMediaIoResolverProvider : MediaIoResolverProvider {
    override val id: String = "io.github.yuroyami.kiteplayer.nfs"

    override fun create(): MediaIoResolver = MediaIoResolver { uri -> addressOf(uri)?.let { NfsMediaIo.open(it) } }

    /**
     * A resolver whose readers wait for the server as long as the player waits for a source (#1244).
     *
     * With a proxy set, an NFS connection would go past it, so an `nfs://` address fails with
     * [PlaybackError.ConfigurationInvalid] and every other address is left to other providers
     * (#1005). The player refuses such an item before it asks any provider, and this resolver
     * refuses it again for a caller that asks it directly.
     */
    override fun createWith(context: OpenContext): MediaIoResolver =
        if (context.proxy == null) {
            MediaIoResolver { uri -> addressOf(uri)?.let { NfsMediaIo.open(it, context.stallTimeout) } }
        } else {
            MediaIoResolver { uri -> if (addressOf(uri) != null) refuseBehindProxy() else null }
        }

    private fun addressOf(uri: String): NfsAddress? = try {
        NfsAddress.parse(uri)
    } catch (malformed: IllegalArgumentException) {
        throw PlaybackException(PlaybackError.ConfigurationInvalid(malformed.message ?: "the nfs address is malformed"))
    }

    private fun refuseBehindProxy(): Nothing =
        throw PlaybackException(PlaybackError.ConfigurationInvalid("an nfs item cannot go through the proxy"))
}
