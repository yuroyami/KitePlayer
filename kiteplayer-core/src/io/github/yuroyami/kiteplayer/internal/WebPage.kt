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
    val text = head.decodeToString(0, minOf(head.size, WEB_PAGE_HEAD)).lowercase()
    var at = 0
    while (true) {
        while (at < text.length && (text[at].isWhitespace() || text[at] == '\uFEFF')) at++
        val end = when {
            text.startsWith("<?", at) -> "?>"
            text.startsWith("<!--", at) -> "-->"
            else -> break
        }
        val past = text.indexOf(end, at)
        if (past < 0) return false
        at = past + end.length
    }
    return PAGE_MARKS.any { text.startsWith(it, at) }
}

/** What the first tag of a page can be. Later tags prove nothing: a TTML file has a head and a body too. */
private val PAGE_MARKS = listOf("<!doctype html", "<html", "<head", "<body")
