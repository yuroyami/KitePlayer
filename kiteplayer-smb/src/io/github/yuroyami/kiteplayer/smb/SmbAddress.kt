package io.github.yuroyami.kiteplayer.smb

/**
 * An `smb://` address: `smb://[[domain;]user[:password]@]host[:port]/share/path/to/file[?minversion=v]`.
 *
 * - The user name, the password, the share and the path are percent-encoded UTF-8, so a password
 *   with `@`, `:` or `/` in it is written `%40`, `%3A` or `%2F`.
 * - With no user, the reader signs in as a guest. A user with no password signs in with an empty
 *   one.
 * - The domain is the user's domain or workgroup. With none, the server's own is used.
 * - The port is 445 unless the address names another.
 * - The first segment of the path is the share, and the rest is the file inside it.
 * - `minversion` is the lowest SMB version the reader offers: `2.1` (the default), `3.0`, `3.0.2` or
 *   `3.1.1`. Any other query part is refused, so a mistyped one does not pass unnoticed.
 *
 * The password lives in this value only, and [toString] leaves it out, so neither a log line nor an
 * error ever shows it. The player cuts every address in its errors down to the file name too.
 */
internal class SmbAddress(
    val host: String,
    val port: Int,
    val domain: String,
    val user: String?,
    val password: String,
    val share: String,
    /** The file inside the share, with backslashes between its parts, as SMB names it. */
    val path: String,
    /** The lowest dialect the reader offers and accepts. */
    val minimumDialect: Int = SmbDialects.SMB_2_1,
) {
    /** The address with no user name and no password, for messages. */
    val redacted: String get() = "smb://${hostForUri()}${if (port == DEFAULT_PORT) "" else ":$port"}/$share/${path.replace('\\', '/')}"

    private fun hostForUri(): String = if (':' in host) "[$host]" else host

    override fun toString(): String = redacted

    companion object {
        const val DEFAULT_PORT: Int = 445

        /** Reads [uri], or answers null when it is not an `smb://` address. Throws on a malformed one. */
        fun parse(uri: String): SmbAddress? {
            if (!uri.startsWith("smb://", ignoreCase = true)) return null
            val afterScheme = uri.substring("smb://".length).substringBefore('#')
            val rest = afterScheme.substringBefore('?')
            var minimumDialect = SmbDialects.SMB_2_1
            for (pair in afterScheme.substringAfter('?', "").split('&').filter { it.isNotEmpty() }) {
                val name = pair.substringBefore('=')
                val value = pair.substringAfter('=', "")
                require(name == "minversion") { "An smb address takes only minversion in its query, not $name" }
                minimumDialect = requireNotNull(SmbDialects.named(value)) { "An smb address takes minversion 2.1, 3.0, 3.0.2 or 3.1.1, not $value" }
            }
            val slash = rest.indexOf('/')
            require(slash > 0) { "An smb address names a host, a share and a file" }
            val authority = rest.substring(0, slash)
            val at = authority.lastIndexOf('@')
            val userInfo = if (at < 0) null else authority.substring(0, at)
            val hostPort = if (at < 0) authority else authority.substring(at + 1)

            val (host, port) = splitHostPort(hostPort)
            require(host.isNotEmpty()) { "An smb address needs a host" }

            var domain = ""
            var user: String? = null
            var password = ""
            if (userInfo != null) {
                val colon = userInfo.indexOf(':')
                val name = percentDecode(if (colon < 0) userInfo else userInfo.substring(0, colon))
                password = if (colon < 0) "" else percentDecode(userInfo.substring(colon + 1))
                val separator = name.indexOf(';')
                if (separator >= 0) {
                    domain = name.substring(0, separator)
                    user = name.substring(separator + 1)
                } else {
                    user = name
                }
                if (user.isEmpty()) user = null
            }

            val segments = rest.substring(slash + 1).split('/').filter { it.isNotEmpty() }.map(::percentDecode)
            require(segments.size >= 2) { "An smb address names a share and a file in it" }
            require(segments.none { it == "." || it == ".." }) { "An smb address cannot step out of its share" }
            return SmbAddress(host, port, domain, user, password, segments[0], segments.drop(1).joinToString("\\"), minimumDialect)
        }

        private fun splitHostPort(text: String): Pair<String, Int> {
            if (text.startsWith('[')) {
                val close = text.indexOf(']')
                require(close > 0) { "An smb address has an unclosed IPv6 host" }
                val host = text.substring(1, close)
                val after = text.substring(close + 1)
                return host to if (after.isEmpty()) DEFAULT_PORT else port(after.removePrefix(":"))
            }
            val colon = text.lastIndexOf(':')
            if (colon < 0) return text to DEFAULT_PORT
            return text.substring(0, colon) to port(text.substring(colon + 1))
        }

        private fun port(text: String): Int =
            requireNotNull(text.toIntOrNull()?.takeIf { it in 1..65535 }) { "An smb address needs a port from 1 to 65535" }

        private fun percentDecode(text: String): String {
            if ('%' !in text) return text
            val bytes = ArrayList<Byte>(text.length)
            var index = 0
            while (index < text.length) {
                val c = text[index]
                if (c == '%') {
                    require(index + 3 <= text.length) { "An smb address has a broken percent escape" }
                    val value = text.substring(index + 1, index + 3).toIntOrNull(16)
                    requireNotNull(value) { "An smb address has a broken percent escape" }
                    bytes += value.toByte()
                    index += 3
                } else {
                    c.toString().encodeToByteArray().forEach { bytes += it }
                    index++
                }
            }
            return bytes.toByteArray().decodeToString()
        }
    }
}
