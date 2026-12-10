package io.github.yuroyami.kiteplayer

/**
 * One HTTP proxy that every network request of the player goes through, for [NetworkConfig.proxy].
 *
 * The address is `http://host` or `http://host:port`, with no credentials, path or query in it. The
 * port is 80 when the address names none. The credentials go in [username] and [password].
 *
 * With a proxy set, every `http` and `https` request goes through it, and the player never
 * connects past it. A proxy that answers 407 gets a Basic login, except on Apple platforms, where
 * the automatic transport cannot send one and fails closed instead. An item that the proxy cannot
 * carry fails with [PlaybackError.ConfigurationInvalid]: an `rtmp`, `rtmps`, `rtsp`, `rtsps`,
 * `rtp`, `udp`, `tcp`, `srt`, `smb` or `nfs` item, and an item whose reader provider cannot carry the
 * proxy. A local file and a resource address still play. In a browser the proxy changes nothing,
 * and the player warns [PlaybackWarning.ProxyIgnored]. `docs/streaming.md` has the whole rule.
 *
 * [toString] prints the host and the port only, never the credentials.
 */
public class NetworkProxy @Throws(IllegalArgumentException::class) constructor(
    /** `http://host` or `http://host:port`. Only `http://` is taken. */
    public val address: String,
    /** The user name for the proxy, or null for a proxy that asks for none. */
    public val username: String? = null,
    /** The password for the proxy. Set only with [username]. */
    public val password: String? = null,
) {
    /** The host of [address], in the case it was written in. */
    internal val host: String

    /** The port of [address], or 80 when it names none. */
    internal val port: Int

    init {
        require(address.startsWith(SCHEME, ignoreCase = true)) { "a proxy address starts with http://" }
        val authority = address.substring(SCHEME.length).removeSuffix("/")
        require(authority.isNotEmpty()) { "a proxy address names a host" }
        require('@' !in authority) { "a proxy address holds no credentials; pass username and password" }
        require(authority.none { it == '/' || it == '?' || it == '#' }) { "a proxy address has no path or query" }
        val colon = authority.lastIndexOf(':')
        val bracketed = authority.startsWith('[')
        val portText = if (colon >= 0 && (!bracketed || authority.lastIndexOf(']') < colon)) authority.substring(colon + 1) else null
        host = if (portText != null) authority.substring(0, colon) else authority
        require(host.isNotEmpty()) { "a proxy address names a host" }
        port = if (portText == null) {
            DEFAULT_PORT
        } else {
            val number = portText.toIntOrNull()
            require(number != null && number in 1..65535) { "a proxy port is a number from 1 to 65535" }
            number
        }
        require(password == null || username != null) { "a proxy password needs a username" }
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
        const val SCHEME = "http://"
        const val DEFAULT_PORT = 80
    }
}
