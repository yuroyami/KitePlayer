package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.mp4.Fmp4
import io.github.yuroyami.kiteplayer.mp4.Fmp4Decrypt
import io.github.yuroyami.kiteplayer.mp4.Fmp4KeyMissingException
import io.github.yuroyami.kiteplayer.mp4.Fmp4UnsupportedException
import io.github.yuroyami.kiteplayer.spi.ItemKeys
import kotlin.concurrent.Volatile
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * The keys of one protected stream, [keys], as the HLS and DASH readers use them (#1514). [uri] is
 * the item's address, which the errors name. No error and no text of this class holds a key.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public class StreamKeys(private val keys: ItemKeys, private val uri: String) {
    /** The keys that are here, by id, as hexadecimal digits, for a reader that takes them as text. A secret. */
    public val listed: Map<String, String>
        get() = bytes.mapValues { (_, key) -> key.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') } }

    /** The keys met so far as bytes, by their ids. Replaced whole, so a read of it needs no lock. */
    @Volatile
    private var bytes: Map<String, ByteArray> = raw(keys.known)

    /** The first of [ids] that nobody has a key for, or null when there is a key for each. */
    public suspend fun missing(ids: Collection<String>): String? {
        val unknown = ids.filter { it !in bytes }
        if (unknown.isNotEmpty()) bytes = bytes + raw(keys.keysFor(unknown))
        return ids.firstOrNull { it !in bytes }
    }

    /**
     * [segment], one or more whole fragments of [tracks], with its samples plain. It is answered
     * itself when all of [tracks] are clear. Throws `DrmKeyMissing` for a key that nobody has.
     */
    public suspend fun plain(segment: ByteArray, tracks: List<Fmp4.Track>): ByteArray {
        while (true) {
            try {
                return Fmp4Decrypt.decrypt(segment, tracks, bytes, CommonEncryptionCiphers)
            } catch (failure: Fmp4KeyMissingException) {
                // A sample group can name an id that no manifest and no initialization did.
                missing(listOf(failure.keyId))?.let { throw keyMissing(it) }
            } catch (failure: Fmp4UnsupportedException) {
                throw unsupported(failure)
            }
        }
    }

    /** [plain] with the keys that are here now, for a caller that cannot wait. */
    public fun plainNow(segment: ByteArray, tracks: List<Fmp4.Track>): ByteArray = try {
        Fmp4Decrypt.decrypt(segment, tracks, bytes, CommonEncryptionCiphers)
    } catch (failure: Fmp4KeyMissingException) {
        throw keyMissing(failure.keyId)
    } catch (failure: Fmp4UnsupportedException) {
        throw unsupported(failure)
    }

    /** The error of a stream that needs the key [id]. */
    public fun keyMissing(id: String?): PlaybackException = PlaybackException(PlaybackError.DrmKeyMissing(uri, id))

    /** The error of a protection that the keys cannot take off. The message names the reason. */
    private fun unsupported(failure: Fmp4UnsupportedException) =
        PlaybackException(PlaybackError.DrmUnsupported(uri, "Common Encryption that this player cannot undo: ${failure.message}"))

    override fun toString(): String = "StreamKeys(${bytes.size})"

    private fun raw(hex: Map<String, String>): Map<String, ByteArray> =
        hex.mapValues { (_, key) -> ByteArray(key.length / 2) { key.substring(2 * it, 2 * it + 2).toInt(16).toByte() } }
}

/** True for a failure that says the media is protected and cannot play, which no retry and no other address changes. */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@KitePlayerInternalApi
public val Throwable.refusesProtection: Boolean
    get() = this is PlaybackException && (error is PlaybackError.DrmUnsupported || error is PlaybackError.DrmKeyMissing)
