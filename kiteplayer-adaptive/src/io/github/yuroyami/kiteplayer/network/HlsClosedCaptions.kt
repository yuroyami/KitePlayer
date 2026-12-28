@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import io.github.yuroyami.kiteplayer.spi.CaptionServiceInfo
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

private const val MEDIA_TAG = "#EXT-X-MEDIA:"

/** The mark that the DASH stand-in adds for captions laid out for a wide picture, which HLS has no word for. */
internal const val WIDE_CAPTIONS: String = "X-KITEPLAYER-WIDE"

/**
 * The `CLOSED-CAPTIONS` renditions of the main playlist [text], whose variants the player already chose from, so each one
 * is of the group that plays (#1643). `INSTREAM-ID` is `CC1` to `CC4` or `SERVICE1` to `SERVICE63`.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun hlsClosedCaptions(text: String, address: String): List<CaptionServiceInfo> {
    if ("CLOSED-CAPTIONS" !in text) return emptyList()
    val variables = HlsVariables.of(text, address)
    return hlsLines(text).filter { it.startsWith(MEDIA_TAG) }.mapNotNull { line ->
        val attributes = parseHlsAttributes(line.substringAfter(':')).mapValues { variables.replaceIn(it.value) }
        if (attributes["TYPE"] != "CLOSED-CAPTIONS") return@mapNotNull null
        val id = attributes["INSTREAM-ID"]?.trim().orEmpty()
        val digital = id.startsWith("SERVICE")
        val number = id.removePrefix(if (digital) "SERVICE" else "CC").toIntOrNull()?.takeIf { it in 1..if (digital) 63 else 4 } ?: return@mapNotNull null
        CaptionServiceInfo(
            digital, number, attributes["LANGUAGE"]?.takeIf { it.isNotBlank() }, attributes["NAME"]?.takeIf { it.isNotBlank() },
            easyReader = "public.easy-to-read" in attributes["CHARACTERISTICS"].orEmpty().split(','), wide = attributes[WIDE_CAPTIONS] == "YES",
        )
    }.distinctBy { it.digital to it.number }
}
