package io.github.yuroyami.kiteplayer.smb

import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.io.MediaFolder
import io.github.yuroyami.kiteplayer.io.RemoteFileMediaIo
import io.github.yuroyami.kiteplayer.io.ShareFolder
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration.Companion.seconds

/**
 * A folder of an SMB share, such as `smb://anna:secret@nas.local/media/films` (#1566). An address with no share, such as
 * `smb://anna:secret@nas.local`, gives the shares of the server.
 *
 * ```kotlin
 * for (entry in SmbFolder("smb://nas.local/media").entries()) println("${entry.name} ${entry.size}")
 * player.openQueue(SmbFolder("smb://nas.local/media/Show").items())
 * ```
 *
 * The address, the login and the rules of the connection are those of a file that plays. Each entry has an address with
 * the same login in it, so it plays as it is; do not show it on the screen. Each reading connects anew and closes the
 * connection at its end. [MediaFolder.parts] gives a long folder in parts of some hundred names.
 *
 * A server's hidden shares, whose names end in `$`, and its printers are left out.
 *
 * A folder that cannot be read fails with a [PlaybackException] whose error says why, and never holds the login. With a
 * proxy in the player's settings this connection still goes straight to the server.
 *
 * @throws IllegalArgumentException when [address] is no `smb` address.
 */
@Throws(IllegalArgumentException::class)
public fun SmbFolder(address: String): MediaFolder {
    requireNotNull(SmbAddress.parse(address, folder = true)) { "An SMB folder needs an smb address" }
    return ShareFolder(address, smbDispatcher) { inner, found ->
        val parsed = checkNotNull(SmbAddress.parse(inner, folder = true))
        val silence = RemoteFileMediaIo.silenceLimit(PATIENCE)
        try {
            SmbClient.openFolder(parsed, connectTimeout = silence, responseTimeout = silence).use { client ->
                if (parsed.share.isEmpty()) {
                    found(client.shares())
                } else {
                    while (true) found(client.nextNames() ?: break)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw PlaybackException(PlaybackError.SourceUnavailable(parsed.redacted, null, SmbMediaIo.folderReasonOf(failure), SmbMediaIo.whyOf(failure)))
        }
    }
}

/** As long as a player waits for a source. */
private val PATIENCE = 30.seconds
