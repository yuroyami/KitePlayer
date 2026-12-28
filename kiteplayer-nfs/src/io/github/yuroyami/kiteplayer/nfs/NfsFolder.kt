package io.github.yuroyami.kiteplayer.nfs

import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.io.MediaFolder
import io.github.yuroyami.kiteplayer.io.RemoteFileMediaIo
import io.github.yuroyami.kiteplayer.io.ShareFolder
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration.Companion.seconds

/**
 * A folder of an NFS version 3 export, such as `nfs://nas.local/volume1/media` (#1566). An address with no path, such as
 * `nfs://nas.local`, gives the exports of the server, or what is in its export `/` when it has one.
 *
 * ```kotlin
 * for (entry in NfsFolder("nfs://nas.local/volume1/media").entries()) println("${entry.name} ${entry.size}")
 * player.openQueue(NfsFolder("nfs://nas.local/volume1/media/Show?uid=1000&gid=100").items())
 * ```
 *
 * The address, its user and group numbers and the rules of the connection are those of a file that plays, and each entry
 * has an address with the same numbers in it. Each reading connects anew and closes the connection at its end.
 * [MediaFolder.parts] gives a long folder in parts of some hundred names.
 *
 * A symbolic link stands for what it leads to, and one that leads to nothing or out of the export is left out, as is
 * everything that is neither a file nor a folder.
 *
 * A folder that cannot be read fails with a [PlaybackException] whose error says why. With a proxy in the player's
 * settings this connection still goes straight to the server.
 *
 * @throws IllegalArgumentException when [address] is no `nfs` address.
 */
@Throws(IllegalArgumentException::class)
public fun NfsFolder(address: String): MediaFolder {
    requireNotNull(NfsAddress.parse(address, folder = true)) { "An NFS folder needs an nfs address" }
    return ShareFolder(address, nfsDispatcher) { inner, found ->
        val parsed = checkNotNull(NfsAddress.parse(inner, folder = true))
        val silence = RemoteFileMediaIo.silenceLimit(PATIENCE)
        try {
            NfsClient.list(parsed, connectTimeout = silence, responseTimeout = silence, patience = PATIENCE, found = found)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw PlaybackException(PlaybackError.SourceUnavailable(parsed.redacted, null, NfsMediaIo.folderReasonOf(failure), NfsMediaIo.whyOf(failure)))
        }
    }
}

/** As long as a player waits for a source. */
private val PATIENCE = 30.seconds
