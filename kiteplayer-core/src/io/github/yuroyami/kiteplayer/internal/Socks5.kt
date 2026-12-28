@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.NetworkProxy
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/** The proxy did not make the connection. The message has the reason and never the login. */
@KitePlayerInternalApi
@HiddenFromObjC
public class SocksRefusal(message: String, /** True when the proxy works and could not reach the server. */ public val serverUnreachable: Boolean = false) :
    Exception(message)

/** Where a SOCKS proxy is asked to connect to: a name that it looks up, or the 4 or 16 bytes of an address. */
@KitePlayerInternalApi
@HiddenFromObjC
public class SocksTarget private constructor(internal val kind: Int, internal val bytes: ByteArray) {
    public companion object {
        /** @throws SocksRefusal for a name that the protocol cannot carry. */
        @JvmSynthetic
        public fun name(host: String): SocksTarget {
            val bytes = host.encodeToByteArray()
            if (bytes.size !in 1..MOST_BYTES) throw SocksRefusal("a SOCKS proxy takes a host name of 1 to $MOST_BYTES bytes")
            return SocksTarget(KIND_NAME, byteArrayOf(bytes.size.toByte()) + bytes)
        }

        @JvmSynthetic
        public fun address(bytes: ByteArray): SocksTarget {
            require(bytes.size == 4 || bytes.size == 16) { "an address has 4 or 16 bytes, not ${bytes.size}" }
            return SocksTarget(if (bytes.size == 4) KIND_IPV4 else KIND_IPV6, bytes)
        }
    }
}

/**
 * Asks a SOCKS5 proxy (RFC 1928), over a connection to it that is open, to connect to [target] at [port], with the login of
 * [proxy] (RFC 1929) when it has one (#1577). After it, the connection is one to the server. [read] gives exactly as many bytes
 * as it is asked for, or throws.
 *
 * @throws SocksRefusal when the proxy does not do it.
 */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun socksConnect(proxy: NetworkProxy, target: SocksTarget, port: Int, read: (Int) -> ByteArray, write: (ByteArray) -> Unit) {
    val username = proxy.username
    write(if (username == null) byteArrayOf(VERSION, 1, NO_LOGIN) else byteArrayOf(VERSION, 2, NO_LOGIN, LOGIN))
    val method = read(2)
    if (method[0] != VERSION) throw SocksRefusal("the proxy does not speak SOCKS5")
    when {
        method[1] == NO_LOGIN -> Unit
        method[1] == LOGIN && username != null -> {
            val name = username.encodeToByteArray()
            val password = proxy.password.orEmpty().encodeToByteArray()
            write(byteArrayOf(LOGIN_VERSION, name.size.toByte()) + name + password.size.toByte() + password)
            if (read(2)[1] != 0.toByte()) throw SocksRefusal("the SOCKS proxy refused the login")
        }
        else -> throw SocksRefusal(if (username == null) "the SOCKS proxy asks for a login" else "the SOCKS proxy takes no user name and password")
    }
    write(byteArrayOf(VERSION, CONNECT, 0, target.kind.toByte()) + target.bytes + byteArrayOf((port shr 8).toByte(), port.toByte()))
    val answer = read(4)
    if (answer[0] != VERSION) throw SocksRefusal("the proxy does not speak SOCKS5")
    val code = answer[1].toInt() and 0xFF
    if (code != 0) {
        val reason = REASONS.getOrNull(code - 1) ?: "error $code"
        throw SocksRefusal("the SOCKS proxy did not connect: $reason", serverUnreachable = code in UNREACHABLE)
    }
    // The address that the proxy connects from, which nobody needs.
    val length = when (answer[3].toInt()) {
        KIND_IPV4 -> 4
        KIND_IPV6 -> 16
        KIND_NAME -> read(1)[0].toInt() and 0xFF
        else -> throw SocksRefusal("the SOCKS proxy gave an answer that makes no sense")
    }
    val _ = read(length + 2)
}

/** The most bytes that a name, a user name and a password have in the protocol, where one byte holds the length. */
internal const val MOST_BYTES = 255
private const val VERSION: Byte = 5
private const val LOGIN_VERSION: Byte = 1
private const val NO_LOGIN: Byte = 0
private const val LOGIN: Byte = 2
private const val CONNECT: Byte = 1
private const val KIND_IPV4 = 1
private const val KIND_NAME = 3
private const val KIND_IPV6 = 4
private val REASONS = listOf(
    "a failure of the proxy", "its rules do not allow the connection", "the network cannot be reached", "the host cannot be reached",
    "the server refused the connection", "the way was too long", "it cannot connect", "it does not take this kind of address",
)

/** The codes that say something of the server and not of the proxy. */
private val UNREACHABLE = 3..6
