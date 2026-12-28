package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkProxy

/** A way through a SOCKS proxy for one item that FFmpeg reads over TCP (#1577). FFmpeg connects to [port] on this device. */
internal interface ProxyRelay : AutoCloseable {
    val port: Int

    /** Why the last connection to the server failed, or null. */
    val failure: String?
}

/** Opens a [ProxyRelay] to [server] through [proxy], or null where there are no sockets. */
internal expect fun openProxyRelay(server: StreamServer, proxy: NetworkProxy): ProxyRelay?

/** The server that a stream address names, with the rest of the address around it. */
internal class StreamServer(val scheme: String, val login: String, val host: String, val port: Int, private val shown: String, val rest: String) {
    /** The address of the same stream at [port] of this device. */
    fun through(port: Int): String = "$scheme://$login$LOOPBACK:$port$rest"

    /** What an RTMP server is told of the address that the player opens, which the address of the relay would spoil. */
    fun rtmpAddress(): String = "$scheme://$shown/${rtmpApp(rest)}"
}

internal const val LOOPBACK = "127.0.0.1"
private val DEFAULT_PORTS = mapOf("rtmp" to 1935, "rtsp" to 554)

/** The schemes of FFmpeg that a SOCKS proxy carries: each speaks over TCP to one server. */
internal val socksSchemes: Set<String> = setOf("rtmp", "rtsp", "tcp")

/** The server of [uri], or null when it names none, or no port where the scheme has no usual one. */
internal fun streamServer(uri: String): StreamServer? {
    val scheme = fallbackScheme(uri)
    val from = scheme.length + "://".length
    if (!uri.startsWith("://", scheme.length)) return null
    val end = uri.indexOfAny(charArrayOf('/', '?', '#'), from).let { if (it < 0) uri.length else it }
    val authority = uri.substring(from, end)
    val login = authority.substring(0, authority.lastIndexOf('@') + 1)
    val shown = authority.substring(login.length)
    val bracket = shown.lastIndexOf(']')
    val colon = shown.lastIndexOf(':').takeIf { it > bracket } ?: shown.length
    val host = shown.substring(0, colon).removeSurrounding("[", "]")
    val port = if (colon == shown.length) DEFAULT_PORTS[scheme] else shown.substring(colon + 1).toIntOrNull()
    if (host.isEmpty() || port == null || port !in 1..65535) return null
    return StreamServer(scheme, login, host, port, shown, uri.substring(end))
}

/** The application of an RTMP address whose path and query are [rest], cut as FFmpeg's `rtmp_open` cuts it. */
internal fun rtmpApp(rest: String): String {
    val path = rest.removePrefix("/")
    if ("slist=" in rest.substringAfter('?', "")) return path
    if (path.startsWith("ondemand/")) return "ondemand"
    val first = path.indexOf('/')
    if (first < 0) return path
    val second = path.indexOf('/', first + 1)
    val colon = path.indexOf(':', first + 1)
    return path.substring(0, if (second < 0 || colon in 0..<second) first else second)
}

/** Why [item] of one of [socksSchemes] cannot go through a SOCKS proxy, or null when it can. */
@OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
internal fun socksRefusal(item: MediaItem): String? {
    val options = item.openOptions
    val transport = options["rtsp_transport"]
    val listens = LISTEN_OPTIONS.any { it in options } || "listen" in options["rtsp_flags"].orEmpty() ||
        "listen" in item.uri.substringAfter('?', "").split('&', '=')
    return when {
        listens -> "an item that waits for its sender cannot go through a SOCKS proxy"
        fallbackScheme(item.uri) == "rtsp" && transport != null && transport != "tcp" ->
            "MediaItem.openOptions sets rtsp_transport to $transport, and a SOCKS proxy carries RTSP only over tcp"
        else -> null
    }
}

private val LISTEN_OPTIONS = listOf("listen", "rtmp_listen", "listen_timeout")

/** [item] as FFmpeg opens it at [relay], which goes to [server]. */
@OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
internal fun throughRelay(item: MediaItem, server: StreamServer, relay: ProxyRelay): MediaItem {
    val options = when (server.scheme) {
        "rtsp" -> mapOf("rtsp_transport" to "tcp")
        "rtmp" -> if ("rtmp_tcurl" in item.openOptions) emptyMap() else mapOf("rtmp_tcurl" to server.rtmpAddress())
        else -> emptyMap()
    }
    return item.copy(uri = server.through(relay.port), openOptions = item.openOptions + options)
}

/**
 * Finds a reply that sends an RTSP client to another server, in the bytes of one connection from the server. FFmpeg follows such a
 * reply by itself, past any proxy, so the relay must not hand it on (#1577).
 *
 * The stream is a run of messages, each with a head of lines and maybe a body, and of blocks of media, which begin with `$`.
 */
internal class RtspRedirects {
    private var skip = 0
    private val head = StringBuilder()
    private val block = ByteArray(BLOCK_HEAD)
    private var blockSize = 0

    /** Whether [bytes], up to [length], end the head of a reply that sends the client away. Nothing of them may go on then. */
    fun sendsAway(bytes: ByteArray, length: Int): Boolean {
        var at = 0
        while (at < length) {
            if (skip > 0) {
                val now = minOf(skip, length - at)
                skip -= now
                at += now
                continue
            }
            val byte = bytes[at++]
            if (blockSize > 0 || head.isEmpty() && byte == BLOCK) {
                block[blockSize++] = byte
                if (blockSize == BLOCK_HEAD) {
                    skip = (block[2].toInt() and 0xFF shl 8) or (block[3].toInt() and 0xFF)
                    blockSize = 0
                }
                continue
            }
            val char = (byte.toInt() and 0xFF).toChar()
            if (head.isEmpty() && (char == '\r' || char == '\n')) continue
            if (char == '\r') continue
            val ends = char == '\n' && head.endsWith('\n')
            val _ = head.append(char)
            // A head that never ends is no RTSP, and what it hides cannot be told.
            if (head.length > MOST_HEAD) return true
            if (!ends) continue
            val lines = head.lines()
            head.clear()
            if (lines.any { it.substringBefore(':').trim().equals("Location", ignoreCase = true) } || STATUS.containsMatchIn(lines[0])) return true
            skip = lines.firstNotNullOfOrNull { line ->
                line.substringAfter(':').trim().toIntOrNull()?.takeIf { line.substringBefore(':').trim().equals("Content-Length", ignoreCase = true) }
            }?.coerceAtLeast(0) ?: 0
        }
        return false
    }

    private companion object {
        const val BLOCK = '$'.code.toByte()
        const val BLOCK_HEAD = 4
        const val MOST_HEAD = 1 shl 16
        val STATUS = Regex("^RTSP/\\S+\\s+3")
    }
}
