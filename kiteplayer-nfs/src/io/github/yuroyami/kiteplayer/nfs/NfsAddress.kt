package io.github.yuroyami.kiteplayer.nfs

/**
 * An `nfs://` address, read as `nfs://host[:port]/export/path/file[?uid=n&gid=n&mountport=n]` (#1011).
 *
 * The path holds the export and the file in it together, as libnfs and the system mounts write it.
 * The reader asks the server which exports it has and takes the longest one the path starts with.
 * The port, when the address names one, is the NFS service's, and `mountport` names the mount
 * service's; without them the reader asks the server's port mapper on port 111. `uid` and `gid` are
 * the user and group the requests claim, 65534 (nobody) unless the address names others. Any other
 * query part is refused, so a mistyped one does not pass unnoticed.
 */
internal class NfsAddress(
    val host: String,
    /** The NFS service's port, or 0 to ask the port mapper. */
    val nfsPort: Int,
    /** The mount service's port, or 0 to ask the port mapper. */
    val mountPort: Int,
    /** The path on the server, export and file together, starting with `/`. */
    val path: String,
    val uid: Int,
    val gid: Int,
) {
    /** The address as errors show it: the file's name only, as every source error does. */
    val redacted: String get() = "nfs://$host/${path.substringAfterLast('/')}"

    override fun toString(): String = redacted

    companion object {
        const val PORT_MAPPER: Int = 111
        const val NOBODY: Int = 65534

        /**
         * Reads [uri] as an `nfs://` address, or answers null when it is not one.
         *
         * @throws IllegalArgumentException when it is an `nfs` address that cannot be read, with
         *         a message that says why.
         */
        fun parse(uri: String): NfsAddress? {
            if (!uri.startsWith("nfs://", ignoreCase = true)) return null
            val rest = uri.substring("nfs://".length).substringBefore('#')
            val query = rest.substringAfter('?', "")
            val beforeQuery = rest.substringBefore('?')
            val slash = beforeQuery.indexOf('/')
            require(slash > 0) { "An nfs address names a host and a file" }
            val authority = beforeQuery.substring(0, slash)
            require('@' !in authority) { "An nfs address takes no user name: the user is the uid in its query" }
            val (host, port) = splitHostPort(authority)
            require(host.isNotEmpty()) { "An nfs address needs a host" }

            val segments = beforeQuery.substring(slash + 1).split('/').filter { it.isNotEmpty() }.map(::percentDecode)
            require(segments.isNotEmpty()) { "An nfs address names a file" }
            require(segments.none { it == "." || it == ".." }) { "An nfs address cannot step out of its export" }

            var uid = NOBODY
            var gid = NOBODY
            var mountPort = 0
            for (pair in query.split('&').filter { it.isNotEmpty() }) {
                val name = pair.substringBefore('=')
                val value = percentDecode(pair.substringAfter('=', ""))
                when (name) {
                    "uid" -> uid = id(value, "uid")
                    "gid" -> gid = id(value, "gid")
                    "mountport" -> mountPort = port(value)
                    else -> throw IllegalArgumentException("An nfs address takes uid, gid and mountport in its query, not $name")
                }
            }
            return NfsAddress(host, port, mountPort, "/" + segments.joinToString("/"), uid, gid)
        }

        private fun splitHostPort(text: String): Pair<String, Int> {
            if (text.startsWith('[')) {
                val close = text.indexOf(']')
                require(close > 0) { "An nfs address has an unclosed IPv6 host" }
                val after = text.substring(close + 1)
                return text.substring(1, close) to if (after.isEmpty()) 0 else port(after.removePrefix(":"))
            }
            val colon = text.lastIndexOf(':')
            if (colon < 0) return text to 0
            return text.substring(0, colon) to port(text.substring(colon + 1))
        }

        private fun port(text: String): Int =
            requireNotNull(text.toIntOrNull()?.takeIf { it in 1..65535 }) { "An nfs address needs a port from 1 to 65535" }

        private fun id(text: String, name: String): Int =
            requireNotNull(text.toLongOrNull()?.takeIf { it in 0..0xFFFFFFFFL }?.toInt()) { "An nfs address needs a $name from 0 to 4294967295" }

        private fun percentDecode(text: String): String {
            if ('%' !in text) return text
            val out = ByteArray(text.length)
            var size = 0
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (c == '%') {
                    require(i + 3 <= text.length) { "An nfs address has a broken percent escape" }
                    val value = text.substring(i + 1, i + 3).toIntOrNull(16)
                    requireNotNull(value) { "An nfs address has a broken percent escape" }
                    out[size++] = value.toByte()
                    i += 3
                } else {
                    for (b in c.toString().encodeToByteArray()) out[size++] = b
                    i++
                }
            }
            return out.decodeToString(0, size)
        }
    }
}
