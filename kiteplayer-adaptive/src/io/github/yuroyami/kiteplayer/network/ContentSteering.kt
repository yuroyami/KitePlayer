@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.MediaIo
import io.github.yuroyami.kiteplayer.Playlists
import io.github.yuroyami.kiteplayer.internal.parseJsonText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC
import kotlin.time.Duration.Companion.seconds

/**
 * What a content steering file says (#1426): the networks in the order the service wants them, how
 * long that holds, and where to ask next. HLS calls a network a pathway and names it in the
 * `PATHWAY-ID` of a variant, and DASH names it in the `serviceLocation` of a `BaseURL`.
 */
internal class SteeringFile(
    val pathways: List<String>,
    val ttlSeconds: Long?,
    val reloadUri: String?,
    /** The networks that the file makes from others (#1583). */
    val clones: List<PathwayClone> = emptyList(),
)

/** Reads [text], or answers null for one that is no steering file of version 1. */
internal fun parseSteeringFile(text: String): SteeringFile? {
    val root = try {
        parseJsonText(text.removePrefix("\uFEFF"))
    } catch (_: IllegalArgumentException) {
        null
    } as? Map<*, *> ?: return null
    if (root["VERSION"] != 1.0) return null
    val pathways = root["PATHWAY-PRIORITY"] as? List<*> ?: return null
    return SteeringFile(
        pathways = pathways.filterIsInstance<String>(),
        ttlSeconds = (root["TTL"] as? Double)?.takeIf { it.isFinite() && it > 0 }?.toLong(),
        reloadUri = root["RELOAD-URI"] as? String,
        clones = parsePathwayClones(root["PATHWAY-CLONES"]),
    )
}

/**
 * Asks a service which of its networks one stream is to be read from, and asks again as its answer
 * runs out (#1426). [start] asks before the stream opens. [touch] is called at each request of the
 * stream, and asks again when the last answer is older than its `TTL`. So a player that reads
 * nothing, such as a paused one, asks nothing, and nothing is left running by a player that ends.
 *
 * A request that fails, and a file that cannot be read, leave the stream where it is.
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class ContentSteering(
    /** The address of the steering file. */
    private var address: String,
    /** What the names of the query parameters start with, `_HLS_` or `_DASH_`. */
    private val prefix: String,
    /** The network the stream is read from now, which the server is told, or null. */
    private val pathway: suspend () -> String?,
    private val bitsPerSecond: () -> Long?,
    /** Opens an address, or answers null for one it does not take. */
    private val open: suspend (String) -> MediaIo?,
    /** Moves the stream to the first of these networks that it has, once the clones are among them. */
    private val steer: suspend (List<String>, List<PathwayClone>) -> Unit,
    private val elapsedMicros: () -> Long,
    lifetime: Job? = null,
) {
    private val scope = CoroutineScope(SupervisorJob(lifetime) + Dispatchers.Default)
    private val lock = Mutex()
    private var asking: Job? = null
    private var dueMicros = 0L
    private var ttlSeconds = DEFAULT_TTL_SECONDS
    private var order: List<String> = emptyList()
    private var clones: List<PathwayClone> = emptyList()

    /** Asks for the first time, and waits a moment for the answer, which still counts when it is late. */
    public suspend fun start() {
        val first = lock.withLock { ask() }
        // Off the caller's dispatcher, so that a test's virtual clock does not end the wait at once.
        withContext(Dispatchers.Default) { withTimeoutOrNull(FIRST_WAIT) { first.join() } }
    }

    /** Asks again, beside the caller, when the last answer ran out. */
    public suspend fun touch() {
        lock.withLock { if (asking?.isActive != true && elapsedMicros() >= dueMicros) ask() }
    }

    public fun close() {
        scope.cancel()
    }

    private fun ask(): Job = scope.launch { request() }.also { asking = it }

    private suspend fun request() {
        val asked = lock.withLock { address }
        var base = asked
        val file = try {
            val reader = open(withQuery(asked)) ?: throw IllegalArgumentException("not an http or https address")
            reader.use {
                base = it.location ?: asked
                parseSteeringFile(readBounded(it))
            } ?: throw IllegalArgumentException("not a steering file")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            KiteLog.log("KiteSteering", "the steering file could not be read (${failure.message}); the stream stays where it is")
            null
        }
        val wanted = lock.withLock {
            if (file != null) {
                ttlSeconds = (file.ttlSeconds ?: DEFAULT_TTL_SECONDS).coerceAtMost(MAX_TTL_SECONDS)
                file.reloadUri?.let { address = Playlists.resolve(base, it) }
            }
            dueMicros = elapsedMicros() + ttlSeconds * 1_000_000
            // Only a new order moves the stream, so one that left a dead network does not go back each time.
            file?.takeIf { it.pathways.isNotEmpty() && (it.pathways != order || it.clones != clones) }?.also {
                order = it.pathways
                clones = it.clones
            }
        }
        if (wanted != null) steer(wanted.pathways, wanted.clones)
    }

    private suspend fun withQuery(address: String): String {
        val bare = address.substringBefore('#')
        val query = listOfNotNull(
            pathway()?.let { "${prefix}pathway=${encoded(it)}" },
            bitsPerSecond()?.let { "${prefix}throughput=$it" },
        )
        if (query.isEmpty()) return bare
        return bare + (if ('?' in bare) "&" else "?") + query.joinToString("&")
    }

    private fun encoded(text: String): String = buildString {
        for (byte in text.encodeToByteArray()) {
            val c = (byte.toInt() and 0xFF).toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~") {
                append(c)
            } else {
                append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
            }
        }
    }

    private suspend fun readBounded(io: MediaIo): String {
        var bytes = ByteArray(8 * 1024)
        var count = 0
        while (true) {
            if (count == bytes.size) {
                require(count < MAX_FILE_BYTES) { "a steering file of more than $MAX_FILE_BYTES bytes" }
                bytes = bytes.copyOf(count * 2)
            }
            val read = io.read(bytes, count, bytes.size - count)
            if (read < 0) return bytes.decodeToString(0, count)
            count += read
        }
    }

    private companion object {
        val FIRST_WAIT = 3.seconds
        const val DEFAULT_TTL_SECONDS = 300L
        const val MAX_TTL_SECONDS = 86_400L
        const val MAX_FILE_BYTES = 256 * 1024
    }
}

/**
 * A reader that knows whether the media it opened was downloaded for offline playback (#680). Such a
 * stream is not steered (#1426), because only the network it was downloaded from is on the device.
 *
 * `KtorMediaIo` is one. It is a type for everybody, because a public class cannot implement a type
 * that is hidden from Objective-C.
 */
public interface DownloadedMedia {
    /** True when the media is read from the device, so its other networks are not there. */
    public val isDownloaded: Boolean
}

/**
 * A master playlist with an `EXT-X-CONTENT-STEERING` tag, which lets the service choose the network its
 * variants come from (#1426). One that names a single network counts too, because the service can add others (#1583).
 *
 * Not for Java callers. The JVM shows this type, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@KitePlayerInternalApi
public class HlsSteering(
    /** The address of the steering file, as the master writes it. */
    public val server: String,
    /** The master with the variants of one network, the one the stream starts on when the file cannot be read. */
    public val master: String,
    /** For each playlist of those variants, its place on every network. */
    public val backups: List<HlsBackup>,
)

/**
 * The content steering of the master playlist [text], or null when it has none and when a variable stands in the address, which only FFmpeg puts in.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun hlsSteering(text: String): HlsSteering? {
    val lines = hlsLines(text)
    val tag = lines.firstOrNull { it.startsWith("#EXT-X-CONTENT-STEERING:") } ?: return null
    val attributes = parseHlsAttributes(tag.substringAfter(':'))
    val server = attributes["SERVER-URI"]?.takeIf { it.isNotEmpty() && "{$" !in it } ?: return null
    val variants = hlsVariants(lines)
    val home = attributes["PATHWAY-ID"]?.takeIf { id -> variants.any { it.pathway == id } } ?: variants.firstOrNull()?.pathway ?: return null
    val (kept, others) = variants.partition { it.pathway == home }
    val backups = kept.flatMap { backupsOf(it, variants, lines, alone = true) }.distinctBy { it.primary }
    val dropped = others.flatMapTo(HashSet()) { listOf(it.tagLine, it.uriLine) }
    return HlsSteering(server, lines.filterIndexed { at, _ -> at !in dropped }.joinToString("\n"), backups)
}
