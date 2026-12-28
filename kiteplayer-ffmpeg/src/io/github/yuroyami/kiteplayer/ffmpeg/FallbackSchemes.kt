package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.NetworkProxy
import io.github.yuroyami.kiteplayer.PlaybackError
import io.github.yuroyami.kiteplayer.PlaybackException
import io.github.yuroyami.kiteplayer.uri.FileUri
import kotlin.time.Duration

/**
 * The schemes FFmpeg's own protocols open in this build, in lower case: the URL fallback refuses
 * every other scheme before it opens anything. It must name exactly the protocols KiteFFmpeg is
 * built with, which `LiveSchemeTest` checks against the library. Empty on the web, where FFmpeg
 * has no file system and no sockets, so every address there needs a reader.
 */
internal expect val fallbackSchemes: Set<String>

/**
 * The schemes whose sender pushes media at the pace it plays. A source opened on one of them, with
 * no duration, is a real-time source. A `tcp://` stream is not one: TCP holds a sender back to the
 * pace the reader reads, so what has arrived says nothing about how late the picture is.
 */
internal val realTimeSchemes: Set<String> = setOf("udp", "rtp", "rtsp", "rtmp")

/**
 * The schemes that a Kotlin reader serves from a live sender, such as `srt://` through
 * kiteplayer-srt. A reader has no way to say that it is live, so its item's scheme says it.
 */
internal val realTimeReaderSchemes: Set<String> = setOf("srt")

/**
 * The scheme of [uri] as FFmpeg reads it, in lower case: the run of letters, digits, `+`, `-` and
 * `.` before the first colon. An address with none, and a one-letter scheme, which is a Windows
 * drive, is a path, whose scheme is `file`.
 */
internal fun fallbackScheme(uri: String): String {
    val end = uri.indexOfFirst { !it.isSchemeCharacter() }
    if (end < 2 || uri[end] != ':') return "file"
    return uri.substring(0, end).lowercase()
}

private fun Char.isSchemeCharacter(): Boolean =
    this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '+' || this == '-' || this == '.'

/**
 * The address the URL fallback hands FFmpeg for [uri]. FFmpeg compares a protocol's name exactly, so
 * the scheme goes in lower case. An `rtp://` address also carries [readTimeout] in its query,
 * unless it names one or [readTimeout] is null: FFmpeg's RTP reader waits for the first packet
 * through the protocol alone, which takes its timeout from the address and from no option. A
 * `file:` URI goes with its escapes decoded and the slash before a drive letter dropped, because
 * FFmpeg's file reader strips the `file:` and opens the rest as it stands (#655).
 */
internal fun fallbackAddress(uri: String, readTimeout: Duration? = URL_FALLBACK_READ_TIMEOUT): String {
    val scheme = fallbackScheme(uri)
    if (scheme == "file") {
        if (!uri.startsWith("file:", ignoreCase = true)) return uri
        return FileUri.localPath(uri)?.let { "file:$it" } ?: uri
    }
    val address = scheme + uri.substring(scheme.length)
    if (scheme != "rtp" || readTimeout == null) return address
    val query = address.substringAfter('?', "")
    if (query.split('&').any { it.startsWith("timeout=") }) return address
    val separator = if ('?' in address) "&" else "?"
    return "$address${separator}timeout=${readTimeout.inWholeMicroseconds}"
}

/**
 * Refuses [uri] when FFmpeg has no protocol for its scheme in this build, with
 * [PlaybackError.SchemeUnsupported], before anything is opened or sent.
 */
internal fun requireFallbackScheme(uri: String) {
    val scheme = fallbackScheme(uri)
    if (scheme in fallbackSchemes) return
    throw PlaybackException(PlaybackError.SchemeUnsupported(uri, scheme, schemeAdvice(scheme)))
}

/** What would open an address of [scheme], or null when there is nothing to say. */
private fun schemeAdvice(scheme: String): String? = when {
    fallbackSchemes.isEmpty() ->
        "A web page has no sockets and no file system of its own, so an address plays through " +
            "kiteplayer-network or a reader on the item"
    scheme == "https" -> "An https address plays through kiteplayer-network, or a reader on the item"
    scheme == "rtmps" || scheme == "rtsps" -> "It needs TLS, which FFmpeg here does not carry"
    scheme == "srt" -> "An srt address plays through kiteplayer-srt, which this app does not include"
    scheme == "smb" -> "An smb address plays through kiteplayer-smb, which this app does not include"
    scheme == "nfs" -> "An nfs address plays through kiteplayer-nfs, which this app does not include"
    else -> null
}

/** The schemes whose FFmpeg protocol stays on the device. */
private val localFallbackSchemes: Set<String> = setOf("file", "fd", "pipe", "data")

/**
 * [item] as it opens while a [proxy] is set (#1005, #703). What a SOCKS proxy carries through a [ProxyRelay] never comes here. An item with a reader is read through that
 * reader, and a local file opens as before. An `http` item goes through the proxy: FFmpeg's own
 * http reader takes it as its `http_proxy` option, and an HLS playlist hands that option on to
 * each segment it opens.
 *
 * Every other item that FFmpeg would open over its own network protocols fails with
 * [PlaybackError.ConfigurationInvalid] before anything is sent, because those protocols cannot go
 * through the proxy. So does a local file that may reach the network: an SDP file opens RTP, and an
 * item that sets `protocol_whitelist` may name any protocol. An `http` item fails too when it sets
 * `http_proxy` itself, or when the `no_proxy` environment variable is set, which FFmpeg reads to
 * connect past the proxy.
 *
 * @throws PlaybackException with [PlaybackError.ConfigurationInvalid] for such an item.
 */
@OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)
internal fun throughProxy(item: MediaItem, proxy: NetworkProxy): MediaItem {
    if (item.io != null) return item
    val scheme = fallbackScheme(item.uri)
    val detail = when {
        proxy.isSocks && scheme == "http" -> "FFmpeg's own http reader cannot go through a SOCKS proxy, and kiteplayer-network can"
        scheme == "http" && "http_proxy" in item.openOptions ->
            "MediaItem.openOptions sets http_proxy, and NetworkConfig.proxy sets it too"
        scheme == "http" && !processEnvironment("no_proxy").isNullOrBlank() ->
            "the no_proxy environment variable lets FFmpeg's own http reader connect past the proxy"
        scheme == "http" -> return item.copy(openOptions = item.openOptions + ("http_proxy" to ffmpegProxyAddress(proxy)))
        scheme !in localFallbackSchemes -> "FFmpeg's own $scheme reader cannot go through the proxy"
        "protocol_whitelist" in item.openOptions -> "an item that sets protocol_whitelist may connect past the proxy"
        "protocol_whitelist" in urlFallbackOptions(item.uri, emptyMap(), item.formatHint) ->
            "an SDP file opens RTP, which cannot go through the proxy"
        else -> return item
    }
    throw PlaybackException(PlaybackError.ConfigurationInvalid(detail))
}

/**
 * [proxy] as FFmpeg's `http_proxy` option takes it: `http://user:password@host:port`, with the port
 * always written, because FFmpeg finds no default port for a proxy. FFmpeg decodes the percent
 * escapes of the credentials before it sends them.
 */
internal fun ffmpegProxyAddress(proxy: NetworkProxy): String {
    val authority = proxy.address.substring(PROXY_SCHEME.length).removeSuffix("/")
    val bracket = authority.lastIndexOf(']')
    val hasPort = authority.lastIndexOf(':') > bracket && (bracket >= 0 || authority.count { it == ':' } == 1)
    val hostAndPort = if (hasPort) authority else "$authority:80"
    val login = proxy.username?.let { user ->
        percentEncoded(user) + (proxy.password?.let { ":" + percentEncoded(it) } ?: "") + "@"
    } ?: ""
    return "$PROXY_SCHEME$login$hostAndPort"
}

private const val PROXY_SCHEME = "http://"

/** [text] with every byte outside the unreserved set of RFC 3986 written as a percent escape. */
private fun percentEncoded(text: String): String = buildString {
    for (byte in text.encodeToByteArray()) {
        val c = byte.toInt() and 0xFF
        val char = c.toChar()
        if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' || char == '-' || char == '.' || char == '_' || char == '~') {
            append(char)
        } else {
            append('%')
            append(HEX[c shr 4])
            append(HEX[c and 0xF])
        }
    }
}

private const val HEX = "0123456789ABCDEF"

/** The value of the environment variable [name] of this process, or null. Null on the web. */
internal expect fun processEnvironment(name: String): String?
