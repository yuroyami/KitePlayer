package io.github.yuroyami.kiteplayer.srt

import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * An `srt://` address, read with the option names and units of FFmpeg's SRT reader, so an address
 * written for FFmpeg plays the same way here.
 *
 * - `mode`: `caller` dials the sender, `listener` waits for it. With no mode, an address with no
 *   host listens and any other one calls, as `srt-live-transmit` does.
 * - `passphrase`: 10 to 79 characters. It turns on decryption.
 * - `pbkeylen`: the key length in bytes, 16, 24 or 32, for a caller that brings the key. A listener
 *   takes the sender's.
 * - `latency` or `rcvlatency`: how long a lost packet may take to arrive again, in microseconds.
 * - `streamid`: the stream to ask a server for, as a caller.
 * - `connect_timeout`: how long a caller waits for the sender, in milliseconds.
 *
 * For a listener, the host is the local address to wait on, or every address when it is empty.
 */
internal class SrtAddress(
    val host: String,
    val port: Int,
    val listener: Boolean,
    val passphrase: String?,
    val keyLength: Int,
    val latency: Duration,
    val streamId: String?,
    val connectTimeout: Duration,
) {
    companion object {
        val DEFAULT_LATENCY: Duration = 120.milliseconds
        val DEFAULT_CONNECT_TIMEOUT: Duration = 3.seconds

        /** Reads [uri], or answers null when it is not an `srt://` address. Throws on a bad option. */
        fun parse(uri: String): SrtAddress? {
            if (!uri.startsWith("srt://", ignoreCase = true)) return null
            val rest = uri.substring("srt://".length)
            val queryStart = rest.indexOf('?')
            val authority = (if (queryStart < 0) rest else rest.substring(0, queryStart)).substringBefore('/').removePrefix("@")
            val options = if (queryStart < 0) emptyMap() else parseQuery(rest.substring(queryStart + 1))

            val (host, portText) = splitHostPort(authority)
            val port = requireNotNull(portText.toIntOrNull()?.takeIf { it in 1..65535 }) {
                "An srt address needs a port from 1 to 65535: $portText"
            }
            val listener = when (val mode = options["mode"]?.lowercase()) {
                null -> host.isEmpty()
                "caller" -> false
                "listener" -> true
                else -> throw IllegalArgumentException("SRT mode $mode is not supported; use caller or listener")
            }
            require(listener || host.isNotEmpty()) { "An SRT caller needs the host of the sender" }
            val passphrase = options["passphrase"]?.takeIf { it.isNotEmpty() }
            require(passphrase == null || passphrase.length in 10..79) { "An SRT passphrase has 10 to 79 characters" }
            val keyLength = options["pbkeylen"]?.let { text ->
                requireNotNull(text.toIntOrNull()?.takeIf { it == 0 || it == 16 || it == 24 || it == 32 }) {
                    "SRT pbkeylen is 16, 24 or 32: $text"
                }
            }?.takeIf { it != 0 } ?: 16
            val latency = (options["rcvlatency"] ?: options["latency"])?.let { text ->
                requireNotNull(text.toLongOrNull()?.takeIf { it >= 0 }) { "SRT latency is a count of microseconds: $text" }.microseconds
            } ?: DEFAULT_LATENCY
            val connectTimeout = options["connect_timeout"]?.let { text ->
                requireNotNull(text.toLongOrNull()?.takeIf { it > 0 }) { "SRT connect_timeout is a count of milliseconds: $text" }.milliseconds
            } ?: DEFAULT_CONNECT_TIMEOUT
            return SrtAddress(
                host = host,
                port = port,
                listener = listener,
                passphrase = passphrase,
                keyLength = keyLength,
                latency = latency,
                streamId = options["streamid"]?.takeIf { it.isNotEmpty() },
                connectTimeout = connectTimeout,
            )
        }

        private fun splitHostPort(authority: String): Pair<String, String> {
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                require(close > 0) { "An IPv6 host in an srt address needs a closing bracket" }
                return authority.substring(1, close) to authority.substring(close + 1).removePrefix(":")
            }
            val colon = authority.lastIndexOf(':')
            require(colon >= 0) { "An srt address needs a port" }
            return authority.substring(0, colon) to authority.substring(colon + 1)
        }

        private fun parseQuery(query: String): Map<String, String> = query.split('&')
            .filter { it.isNotEmpty() }
            .associate { pair ->
                val equals = pair.indexOf('=')
                if (equals < 0) percentDecode(pair).lowercase() to "" else
                    percentDecode(pair.substring(0, equals)).lowercase() to percentDecode(pair.substring(equals + 1))
            }

        /** Decodes `%XX` escapes as UTF-8 bytes. A `+` stays a `+`, because a passphrase may hold one. */
        private fun percentDecode(text: String): String {
            if ('%' !in text) return text
            val source = text.encodeToByteArray()
            val out = ByteArray(source.size)
            var count = 0
            var i = 0
            while (i < source.size) {
                val byte = source[i]
                if (byte == '%'.code.toByte()) {
                    val value = if (i + 2 < source.size) source.decodeToString(i + 1, i + 3).toIntOrNull(16) else null
                    requireNotNull(value) { "A bad escape in an srt address near position $i" }
                    out[count++] = value.toByte()
                    i += 3
                } else {
                    out[count++] = byte
                    i++
                }
            }
            return out.decodeToString(0, count)
        }
    }
}
