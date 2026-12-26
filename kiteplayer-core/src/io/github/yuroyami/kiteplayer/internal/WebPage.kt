@file:OptIn(ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/** How many first bytes [isWebPage] needs at most. */
@KitePlayerInternalApi
@HiddenFromObjC
public const val WEB_PAGE_HEAD: Int = 512

/**
 * Whether [head], the first bytes of an answer, begin a web page, such as the login page that a hotel
 * network sends in place of every file (#1872). The type that the server states is no proof, because
 * some servers send segments as `text/html`. A TTML file and a manifest begin with `<` too, and are none.
 */
@KitePlayerInternalApi
@HiddenFromObjC
@JvmSynthetic
public fun isWebPage(head: ByteArray): Boolean {
    var at = if (head.size >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) 3 else 0
    while (at < head.size && (head[at] == ' '.code.toByte() || head[at] in 9..13)) at++
    if (at == head.size || head[at] != '<'.code.toByte()) return false
    val text = head.decodeToString(at, minOf(head.size, at + WEB_PAGE_HEAD)).lowercase()
    return PAGE_MARKS.any { it in text }
}

private val PAGE_MARKS = listOf("<!doctype html", "<html", "<head>", "<body")
