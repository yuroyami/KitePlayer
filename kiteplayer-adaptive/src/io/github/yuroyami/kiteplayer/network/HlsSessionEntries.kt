package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.HlsSessionData
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.Playlists
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

private const val TAG = "#EXT-X-SESSION-DATA:"

/**
 * The entries of the main playlist [text] read at [address], in its order (#1590), with the variables of the playlist filled in.
 * One with no id, or with neither a value nor an address, says nothing and is left out.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun hlsSessionData(text: String, address: String): List<HlsSessionData> {
    if (TAG !in text) return emptyList()
    val variables = HlsVariables.of(text, address)
    return hlsLines(text).filter { it.startsWith(TAG) }.mapNotNull { line ->
        val attributes = parseHlsAttributes(line.substringAfter(':')).mapValues { variables.replaceIn(it.value) }
        val value = attributes["VALUE"]
        val uri = attributes["URI"]?.takeIf { it.isNotBlank() }
        val id = attributes["DATA-ID"]?.takeIf { it.isNotBlank() && (value != null || uri != null) } ?: return@mapNotNull null
        HlsSessionData(id, value, attributes["LANGUAGE"], uri?.let { Playlists.resolve(address, it) }, attributes["FORMAT"])
    }
}
