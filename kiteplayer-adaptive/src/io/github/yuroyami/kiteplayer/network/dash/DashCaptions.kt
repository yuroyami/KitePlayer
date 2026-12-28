package io.github.yuroyami.kiteplayer.network.dash

import io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo

/**
 * The closed captions that an `Accessibility` element of a picture's set names (#1643), as ANSI/SCTE 214-1 writes them:
 * `CC1=eng;CC3=spa` or only `eng;spa` for CEA-608, and `1=lang:eng;2=lang:spa,er:1,war:1` for CEA-708.
 */
internal object DashCaptions {
    private const val CEA_608 = "urn:scte:dash:cc:cea-608:2015"
    private const val CEA_708 = "urn:scte:dash:cc:cea-708:2015"

    fun read(scheme: String?, value: String?): List<CaptionServiceInfo> {
        val digital = when (scheme?.trim()?.lowercase()) {
            CEA_608 -> false
            CEA_708 -> true
            else -> return emptyList()
        }
        val entries = value.orEmpty().split(';').map { it.trim() }.filter { it.isNotEmpty() }
        return entries.mapIndexedNotNull { index, entry ->
            val named = entry.substringBefore('=', "").trim()
            val said = entry.substringAfter('=').trim()
            val bare = channel(entry)
            when {
                digital -> {
                    val number = if (named.isEmpty()) index + 1 else named.toIntOrNull() ?: return@mapIndexedNotNull null
                    if (number !in 1..63) return@mapIndexedNotNull null
                    val fields = said.split(',').associate { it.substringBefore(':', "lang").trim() to it.substringAfter(':').trim() }
                    CaptionServiceInfo(true, number, fields["lang"]?.ifEmpty { null }, easyReader = fields["er"] == "1", wide = fields["war"] == "1")
                }
                named.isNotEmpty() -> channel(named)?.let { CaptionServiceInfo(false, it, said.ifEmpty { null }) }
                bare != null -> CaptionServiceInfo(false, bare)
                // With no channels named, two languages are the first channel of each field.
                else -> (if (entries.size <= 2) 2 * index + 1 else index + 1).takeIf { it <= 4 }?.let { CaptionServiceInfo(false, it, said) }
            }
        }
    }

    private fun channel(name: String): Int? = name.uppercase().takeIf { it.length == 3 && it.startsWith("CC") }?.last()?.digitToIntOrNull()?.takeIf { it in 1..4 }
}
