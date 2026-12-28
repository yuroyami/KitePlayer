package io.github.yuroyami.kiteplayer.smb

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
 * The reader of a file on an SMB share (#704): [RemoteFileMediaIo] over an [SmbClient], which has the
 * rules for its reads and for a connection that is lost.
 */
internal object SmbMediaIo {
    /**
     * Signs in to the server of [address] and opens its file, for a player whose stall limit is
     * [stall]. Fails with a [PlaybackException] whose error names the address without its user name or
     * password, and says why.
     */
    suspend fun open(address: SmbAddress, stall: Duration = DEFAULT_STALL): RemoteFileMediaIo {
        val silence = RemoteFileMediaIo.silenceLimit(stall)
        suspend fun connect() = SmbClient.open(address, connectTimeout = silence, responseTimeout = silence)
        return openOn(smbDispatcher) {
            val client = try {
                connect()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw PlaybackException(PlaybackError.SourceUnavailable(address.redacted, null, reasonOf(failure), whyOf(failure)))
            }
            RemoteFileMediaIo(client, address.redacted, smbDispatcher, RemoteFileMediaIo.reconnectLimit(stall), ::connect, ::classify, ::reasonOf)
        }
    }

    /** The stall limit of a caller that has no player. */
    private val DEFAULT_STALL = 30.seconds

    private fun classify(failure: Exception): RemoteFailure = when (failure) {
        is SmbStatusException, is SmbRefusedException -> RemoteFailure.Final
        is SmbTamperedException -> RemoteFailure.Stale
        else -> RemoteFailure.Lost
    }

    /** The typed reason of an open that failed (#1802). */
    internal fun whyOf(failure: Exception): SourceFailureReason = when (failure) {
        is SmbStatusException -> when (failure.status) {
            SmbClient.STATUS_LOGON_FAILURE, SmbClient.STATUS_ACCOUNT_DISABLED, SmbClient.STATUS_PASSWORD_EXPIRED, SmbClient.STATUS_ACCESS_DENIED -> SourceFailureReason.NotAllowed
            SmbClient.STATUS_BAD_NETWORK_NAME, SmbClient.STATUS_OBJECT_NAME_NOT_FOUND, SmbClient.STATUS_OBJECT_PATH_NOT_FOUND, SmbClient.STATUS_FILE_IS_A_DIRECTORY,
            SmbClient.STATUS_NOT_A_DIRECTORY -> SourceFailureReason.NotFound
            else -> SourceFailureReason.Other
        }
        is SmbTimeoutException -> SourceFailureReason.NoAnswer
        is MediaIoException -> failure.reason
        else -> SourceFailureReason.Other
    }

    /** [reasonOf] for a folder that was to be listed (#1566). */
    internal fun folderReasonOf(failure: Exception): String = when ((failure as? SmbStatusException)?.status) {
        SmbClient.STATUS_OBJECT_NAME_NOT_FOUND, SmbClient.STATUS_OBJECT_PATH_NOT_FOUND -> "the share has no folder at that path"
        SmbClient.STATUS_NOT_A_DIRECTORY -> "the path names a file, not a folder"
        SmbClient.STATUS_PATH_NOT_COVERED -> "the folder lies on another server behind a DFS link, which this reader does not follow"
        else -> reasonOf(failure)
    }

    /** Why an open or a read failed, in words, never with the password or the name of a class (#1323). */
    internal fun reasonOf(failure: Exception): String = when (failure) {
        is SmbStatusException -> when (failure.status) {
            SmbClient.STATUS_LOGON_FAILURE -> "the server refused the user name or password"
            SmbClient.STATUS_ACCOUNT_DISABLED -> "the server says the account is disabled"
            SmbClient.STATUS_PASSWORD_EXPIRED -> "the server says the password has expired"
            SmbClient.STATUS_ACCESS_DENIED -> "the server denied access to the ${failure.step}"
            SmbClient.STATUS_BAD_NETWORK_NAME -> "the server has no share of that name"
            SmbClient.STATUS_OBJECT_NAME_NOT_FOUND, SmbClient.STATUS_OBJECT_PATH_NOT_FOUND -> "the share has no file at that path"
            SmbClient.STATUS_FILE_IS_A_DIRECTORY -> "the path names a folder, not a file"
            SmbClient.STATUS_PATH_NOT_COVERED -> "the file lies on another server behind a DFS link, which this reader does not follow"
            else -> failure.message.orEmpty()
        }
        is SmbRefusedException, is SmbProtocolException, is SmbTamperedException, is SmbTimeoutException, is MediaIoException -> failure.message.orEmpty()
        else -> "the server's answer could not be read"
    }
}

/** The connection under this reader, for the tests. */
internal val RemoteFileMediaIo.smb: SmbClient? get() = current as? SmbClient

/** Finds the SMB reader through discovery, for `smb://` addresses only. */
internal class SmbMediaIoResolverProvider : MediaIoResolverProvider {
    override val id: String = "io.github.yuroyami.kiteplayer.smb"

    override fun create(): MediaIoResolver = MediaIoResolver { uri -> addressOf(uri)?.let { SmbMediaIo.open(it) } }

    /**
     * A resolver whose readers wait for the server as long as the player waits for a source (#1244).
     *
     * With a proxy set, an SMB connection would go past it, so an `smb://` address fails with
     * [PlaybackError.ConfigurationInvalid] and every other address is left to other providers
     * (#1005). The player refuses such an item before it asks any provider, and this resolver
     * refuses it again for a caller that asks it directly.
     */
    override fun createWith(context: OpenContext): MediaIoResolver =
        if (context.proxy == null) {
            MediaIoResolver { uri -> addressOf(uri)?.let { SmbMediaIo.open(it, context.stallTimeout) } }
        } else {
            MediaIoResolver { uri -> if (addressOf(uri) != null) refuseBehindProxy() else null }
        }

    private fun addressOf(uri: String): SmbAddress? = try {
        SmbAddress.parse(uri)
    } catch (malformed: IllegalArgumentException) {
        throw PlaybackException(PlaybackError.ConfigurationInvalid(malformed.message ?: "the smb address is malformed"))
    }

    private fun refuseBehindProxy(): Nothing =
        throw PlaybackException(PlaybackError.ConfigurationInvalid("an smb item cannot go through the proxy"))
}
