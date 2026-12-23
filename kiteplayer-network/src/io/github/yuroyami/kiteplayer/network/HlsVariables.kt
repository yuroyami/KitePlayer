package io.github.yuroyami.kiteplayer.network

/**
 * The variables of one HLS playlist (RFC 8216bis, 4.4.2.3), which a download puts into the
 * addresses it reads, as FFmpeg does when the playlist plays (#1283).
 */
internal class HlsVariables private constructor(private val values: Map<String, String>) {

    /** [text] with each variable replaced. A name that nothing defines stays as it is written. */
    fun replaceIn(text: String): String {
        if (values.isEmpty() || "{$" !in text) return text
        return REFERENCE.replace(text) { values[it.groupValues[1]] ?: it.value }
    }

    companion object {
        private const val TAG = "#EXT-X-DEFINE:"
        private val REFERENCE = Regex("""\{\$([A-Za-z0-9_-]+)\}""")

        /** Nothing defined. */
        val none = HlsVariables(emptyMap())

        /**
         * What the playlist [text] at [address] defines, by `NAME`, by `QUERYPARAM` from the query
         * of [address], and by `IMPORT` from its [master] playlist.
         */
        fun of(text: String, address: String, master: HlsVariables = none): HlsVariables {
            if (TAG !in text) return none
            val values = HashMap<String, String>()
            for (line in text.split('\n')) {
                if (!line.startsWith(TAG)) continue
                val attributes = parseHlsAttributes(line.substringAfter(':').trim())
                attributes["NAME"]?.let { name -> values[name] = attributes["VALUE"].orEmpty() }
                attributes["IMPORT"]?.let { name -> master.values[name]?.let { values[name] = it } }
                attributes["QUERYPARAM"]?.let { name -> queryValue(address, name)?.let { values[name] = it } }
            }
            return HlsVariables(values)
        }

        private fun queryValue(address: String, name: String): String? =
            address.substringBefore('#').substringAfter('?', "").split('&')
                .firstOrNull { it.substringBefore('=') == name && '=' in it }
                ?.substringAfter('=')
    }
}
