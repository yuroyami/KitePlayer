@file:OptIn(ExperimentalObjCRefinement::class, KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.internal.MOST_BYTES
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/**
 * One proxy that every network request of the player goes through, for [NetworkConfig.proxy]: an HTTP proxy, or a
 * SOCKS5 one (#1577), as SSH and Tor give.
 *
 * The address is `http://host:port`, `socks5://host:port` or `socks5h://host:port`, with no credentials, path or query in it. The
 * port is 80 when an `http` address names none, and 1080 for the others. The credentials go in [username] and [password].
 * With `socks5` the device looks up the address of a server, and with `socks5h` the proxy does, so
 * the names never leave the device by another way. Tor needs that.
 *
 * With a proxy set, every `http` and `https` request goes through it, and the player never
 * connects past it. The proxy gets the login when it asks for one, except on Apple platforms, where
 * the automatic transport cannot send one and fails closed instead. A SOCKS proxy also carries `rtmp`, `tcp`, and `rtsp` with its
 * media over TCP. An item that the proxy cannot
 * carry fails with [PlaybackError.ConfigurationInvalid]: an `rtmps`, `rtsps`,
 * `rtp`, `udp`, `srt`, `smb` or `nfs` item, an `rtmp`, `rtsp` or `tcp` item with an HTTP proxy, and an item whose reader provider cannot carry the
 * proxy. A local file and a resource address still play. In a browser the proxy changes nothing,
 * and the player warns [PlaybackWarning.ProxyIgnored]. `docs/streaming.md` has the whole rule.
 *
 * [toString] prints the host and the port only, never the credentials.
 */
public class NetworkProxy @Throws(IllegalArgumentException::class) constructor(
    /** `http://`, `socks5://` or `socks5h://`, the host, and a port when it is not the usual one. */
    public val address: String,
    /** The user name for the proxy, or null for a proxy that asks for none. */
    public val username: String? = null,
    /** The password for the proxy. Set only with [username]. */
    public val password: String? = null,
) {
    /** The host of [address], in the case it was written in. */
    @KitePlayerInternalApi
    @HiddenFromObjC
    @get:JvmSynthetic
    public val host: String

    /** The port of [address], or the usual one of its scheme when it names none. */
    @KitePlayerInternalApi
    @HiddenFromObjC
    @get:JvmSynthetic
    public val port: Int

    /** Whether this is a SOCKS5 proxy, and not an HTTP one. */
    @KitePlayerInternalApi
    @HiddenFromObjC
    @get:JvmSynthetic
    public val isSocks: Boolean

    /** Whether the proxy looks up the names of servers. */
    @KitePlayerInternalApi
    @HiddenFromObjC
    @get:JvmSynthetic
    public val looksUpNames: Boolean

    init {
        val scheme = SCHEMES.firstOrNull { address.startsWith(it, ignoreCase = true) }
        require(scheme != null) { "a proxy address starts with http://, socks5:// or socks5h://" }
        isSocks = scheme != HTTP
        looksUpNames = scheme == SOCKS_WITH_NAMES
        val authority = address.substring(scheme.length).removeSuffix("/")
        require(authority.isNotEmpty()) { "a proxy address names a host" }
        require('@' !in authority) { "a proxy address holds no credentials; pass username and password" }
        require(authority.none { it == '/' || it == '?' || it == '#' }) { "a proxy address has no path or query" }
        val colon = authority.lastIndexOf(':')
        val bracketed = authority.startsWith('[')
        val portText = if (colon >= 0 && (!bracketed || authority.lastIndexOf(']') < colon)) authority.substring(colon + 1) else null
        host = if (portText != null) authority.substring(0, colon) else authority
        require(host.isNotEmpty()) { "a proxy address names a host" }
        port = if (portText == null) {
            if (isSocks) DEFAULT_SOCKS_PORT else DEFAULT_PORT
        } else {
            val number = portText.toIntOrNull()
            require(number != null && number in 1..65535) { "a proxy port is a number from 1 to 65535" }
            number
        }
        require(password == null || username != null) { "a proxy password needs a username" }
        if (isSocks && username != null) {
            require(username.encodeToByteArray().size in 1..MOST_BYTES) { "the user name of a SOCKS proxy has 1 to $MOST_BYTES bytes" }
            require(password.orEmpty().encodeToByteArray().size <= MOST_BYTES) { "the password of a SOCKS proxy has at most $MOST_BYTES bytes" }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is NetworkProxy) return false
        return address == other.address &&
            username == other.username &&
            password == other.password
    }

    override fun hashCode(): Int {
        var result = address.hashCode()
        result = 31 * result + username.hashCode()
        result = 31 * result + password.hashCode()
        return result
    }

    /** The host and the port only, so a log never holds the credentials. */
    override fun toString(): String = "NetworkProxy(host=$host, port=$port)"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        address: String = this.address,
        username: String? = this.username,
        password: String? = this.password,
    ): NetworkProxy = NetworkProxy(
        address = address,
        username = username,
        password = password,
    )

    private companion object {
        const val HTTP = "http://"
        const val SOCKS_WITH_NAMES = "socks5h://"
        val SCHEMES = listOf(HTTP, "socks5://", SOCKS_WITH_NAMES)
        const val DEFAULT_PORT = 80
        const val DEFAULT_SOCKS_PORT = 1080
    }
}
