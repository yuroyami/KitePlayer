@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/** One asset an HLS interstitial's `X-ASSET-LIST` names, its address as the list wrote it (#1010). */
internal class ListedAsset(val uri: String, val durationUs: Long?)

/**
 * The assets of an HLS interstitial's asset list, `{"ASSETS": [{"URI": ..., "DURATION": ...}]}`, in
 * order (#1010), or null when [text] is not such a list or no entry of it names an asset. A list
 * without entries is an empty one: the server has nothing to play (#1481). An entry without a `URI`
 * string is left out, other members are ignored, and only the first [MAX_ASSETS] are kept.
 */
internal fun parseInterstitialAssetList(text: String): List<ListedAsset>? {
    val root = try {
        JsonText(text).document()
    } catch (_: IllegalArgumentException) {
        return null
    } as? Map<*, *> ?: return null
    val assets = root["ASSETS"] as? List<*> ?: return null
    if (assets.isEmpty()) return emptyList()
    return assets.asSequence().mapNotNull { entry ->
        val fields = entry as? Map<*, *> ?: return@mapNotNull null
        val uri = fields["URI"] as? String ?: return@mapNotNull null
        val seconds = (fields["DURATION"] as? Double)?.takeIf { it.isFinite() && it >= 0.0 }
        ListedAsset(uri, seconds?.let { (it * 1_000_000).toLong() })
    }.take(MAX_ASSETS).toList().takeIf { it.isNotEmpty() }
}

/** The player tries each asset that fails in turn, so a longer list would hold the main content back. */
private const val MAX_ASSETS = 100

/** The most bytes an asset list has. A real one has a few thousand. */
internal const val ASSET_LIST_BYTES: Int = 1 shl 20

/** A new id of one playback of an item, for the servers of its interstitials (#1481). */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal fun newInterstitialSession(): String = kotlin.uuid.Uuid.random().toString()

/** This `http` address with [name] set to [value] in its query, unless it names it already. Another address stays as it is. */
internal fun String.withQuery(name: String, value: String): String {
    if (!startsWith("http://", ignoreCase = true) && !startsWith("https://", ignoreCase = true)) return this
    val address = substringBefore('#')
    val query = address.substringAfter('?', "")
    if (query.split('&').any { it.substringBefore('=') == name }) return this
    val joint = if ('?' !in address) "?" else if (query.isEmpty() || query.endsWith('&')) "" else "&"
    return "$address$joint$name=$value" + substring(address.length)
}

/**
 * The JSON document [text] as maps, lists, strings, doubles, booleans and null, for a reader in
 * another module, such as that of a content steering file (#1426). It throws
 * [IllegalArgumentException] for a text that is not JSON.
 *
 * Not for Java callers. The JVM shows this function, and only Kotlin checks `KitePlayerInternalApi`.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun parseJsonText(text: String): Any? = JsonText(text).document()

private const val MAX_JSON_DEPTH = 256
private const val MAX_JSON_VALUES = 1 shl 21

/**
 * A reader of one JSON document into maps, lists, strings, doubles, booleans and null. Enough for
 * an asset list; it throws [IllegalArgumentException] at the first byte that is not JSON.
 */
private class JsonText(private val text: String) {
    private var at = 0
    private var depth = 0
    private var values = 0

    fun document(): Any? {
        val value = value()
        space()
        require(at == text.length) { "text after the document at $at" }
        return value
    }

    private fun space() {
        while (at < text.length && text[at].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) at++
    }

    private fun value(): Any? {
        space()
        require(at < text.length) { "the document ends early" }
        require(++values <= MAX_JSON_VALUES) { "the document has too many values" }
        return when (val c = text[at]) {
            '{', '[' -> {
                // Each level is a call, and a hostile text of brackets would run out of stack.
                require(++depth <= MAX_JSON_DEPTH) { "the document nests too deep" }
                (if (c == '{') obj() else array()).also { depth-- }
            }
            '"' -> string()
            't' -> word("true", true)
            'f' -> word("false", false)
            'n' -> word("null", null)
            else -> if (c == '-' || c.isDigit()) number() else throw IllegalArgumentException("unexpected '$c' at $at")
        }
    }

    private fun word(spelling: String, meaning: Any?): Any? {
        require(text.startsWith(spelling, at)) { "unexpected text at $at" }
        at += spelling.length
        return meaning
    }

    private fun obj(): Map<String, Any?> {
        at++
        val fields = LinkedHashMap<String, Any?>()
        space()
        if (at < text.length && text[at] == '}') {
            at++
            return fields
        }
        while (true) {
            space()
            require(at < text.length && text[at] == '"') { "a member name expected at $at" }
            val name = string()
            space()
            require(at < text.length && text[at] == ':') { "':' expected at $at" }
            at++
            fields[name] = value()
            space()
            require(at < text.length) { "the document ends early" }
            when (text[at++]) {
                ',' -> continue
                '}' -> return fields
                else -> throw IllegalArgumentException("',' or '}' expected at ${at - 1}")
            }
        }
    }

    private fun array(): List<Any?> {
        at++
        val items = ArrayList<Any?>()
        space()
        if (at < text.length && text[at] == ']') {
            at++
            return items
        }
        while (true) {
            items += value()
            space()
            require(at < text.length) { "the document ends early" }
            when (text[at++]) {
                ',' -> continue
                ']' -> return items
                else -> throw IllegalArgumentException("',' or ']' expected at ${at - 1}")
            }
        }
    }

    private fun string(): String {
        at++
        val out = StringBuilder()
        while (true) {
            require(at < text.length) { "a string runs to the end" }
            val c = text[at++]
            when (c) {
                '"' -> return out.toString()
                '\\' -> {
                    require(at < text.length) { "a string runs to the end" }
                    when (val escaped = text[at++]) {
                        '"', '\\', '/' -> out.append(escaped)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            require(at + 4 <= text.length) { "a short escape at $at" }
                            out.append(text.substring(at, at + 4).toInt(16).toChar())
                            at += 4
                        }
                        else -> throw IllegalArgumentException("unknown escape at ${at - 1}")
                    }
                }
                else -> out.append(c)
            }
        }
    }

    private fun number(): Double {
        val start = at
        while (at < text.length && text[at].let { it.isDigit() || it == '-' || it == '+' || it == '.' || it == 'e' || it == 'E' }) at++
        return text.substring(start, at).toDoubleOrNull() ?: throw IllegalArgumentException("a bad number at $start")
    }
}
