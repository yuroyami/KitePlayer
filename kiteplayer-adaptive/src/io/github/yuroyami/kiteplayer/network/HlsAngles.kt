@file:OptIn(kotlin.experimental.ExperimentalObjCRefinement::class)

package io.github.yuroyami.kiteplayer.network

import io.github.yuroyami.kiteplayer.CameraAngle
import io.github.yuroyami.kiteplayer.KitePlayerInternalApi
import kotlin.jvm.JvmSynthetic
import kotlin.native.HiddenFromObjC

/*
 * The camera angles of an HLS stream (#1592). A master playlist lists them as renditions of the picture, in
 * `EXT-X-MEDIA` tags of the type VIDEO, and each variant names a group of them. FFmpeg would read every rendition
 * all the time. So each rendition of another camera is written as one more variant here, and each variant says in an
 * attribute of the player's own which camera it shows. The stand-in of a DASH stream is written that way at once.
 */

/** The place of the camera that a variant shows, among the cameras of the stream. */
internal const val ANGLE: String = "X-KITE-ANGLE"
internal const val ANGLE_NAME: String = "X-KITE-ANGLE-NAME"
internal const val ANGLE_LANGUAGE: String = "X-KITE-ANGLE-LANGUAGE"

/** What the camera is for, words with a comma between them. */
internal const val ANGLE_ROLES: String = "X-KITE-ANGLE-ROLES"

/** The attributes of a variant that shows the camera [index], with a comma before each. */
internal fun angleAttributes(index: Int, name: String?, language: String?, roles: List<String>): String = buildString {
    fun quoted(text: String) = text.replace('"', '\'').replace('\n', ' ').replace('\r', ' ')
    append(",$ANGLE=$index")
    if (name != null) append(",$ANGLE_NAME=\"${quoted(name)}\"")
    if (language != null) append(",$ANGLE_LANGUAGE=\"${quoted(language)}\"")
    if (roles.isNotEmpty()) append(",$ANGLE_ROLES=\"${quoted(roles.joinToString(","))}\"")
}

/** The cameras that [variants] show, in order, or empty when they all show one. */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun hlsCameraAngles(variants: List<HlsVariant>): List<CameraAngle> = variants.filter { it.angle != null }
    .distinctBy { it.angle }.sortedBy { it.angle }
    .map { variant ->
        CameraAngle(
            index = variant.angle!!,
            name = variant.attributes[ANGLE_NAME],
            language = variant.attributes[ANGLE_LANGUAGE],
            roles = variant.attributes[ANGLE_ROLES].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
        )
    }
    .takeIf { it.size > 1 }.orEmpty()

/**
 * The master playlist [text] with each picture rendition of another camera as a variant of its own, after the others, so
 * the place of each variant stays the same. Any other playlist comes back as it is.
 *
 * The camera that a variant shows is the rendition of its group that has no address, or the variant's own address, or else
 * the default one. Two groups name the same camera by the same name and language.
 */
@HiddenFromObjC
@JvmSynthetic
@KitePlayerInternalApi
public fun withHlsAngles(text: String): String {
    if ("TYPE=VIDEO" !in text || "$ANGLE=" in text) return text
    val lines = hlsLines(text)
    val variants = hlsVariants(lines)
    val renditions = HashMap<Int, Map<String, String>>()
    lines.forEachIndexed { at, line ->
        if (line.startsWith("#EXT-X-MEDIA:")) parseHlsAttributes(line.substringAfter(':')).takeIf { it["TYPE"] == "VIDEO" }?.let { renditions[at] = it }
    }
    val groups = renditions.entries.sortedBy { it.key }.map { it.value }.groupBy { it["GROUP-ID"] }.mapValues { it.value.take(MOST_ANGLES) }
    fun key(rendition: Map<String, String>) = rendition["NAME"] to rendition["LANGUAGE"]
    fun address(variant: HlsVariant) = lines[variant.uriLine].trim()

    /** The rendition that [variant] itself shows, or null when its group does not say. */
    fun shownBy(variant: HlsVariant, group: List<Map<String, String>>) =
        group.firstOrNull { it["URI"].isNullOrBlank() } ?: group.firstOrNull { it["URI"] == address(variant) } ?: group.firstOrNull { it["DEFAULT"] == "YES" }

    // A variant whose group does not name its own picture shows a camera of its own, with no name.
    val angles = LinkedHashMap<Pair<String?, String?>, Int>()
    val described = HashMap<Pair<String?, String?>, Map<String, String>>()
    fun angleOf(key: Pair<String?, String?>, rendition: Map<String, String>?): Int? {
        val number = angles[key] ?: if (angles.size < MOST_ANGLES) angles.size.also { angles[key] = it } else return null
        if (rendition != null && key !in described) described[key] = rendition
        return number
    }
    val unnamed = null to null
    val pictures = variants.map { it.attributes["VIDEO"]?.let(groups::get).orEmpty() }
    val own = variants.mapIndexed { at, variant ->
        if (pictures[at].isEmpty()) return@mapIndexed null
        val shown = shownBy(variant, pictures[at])
        angleOf(shown?.let(::key) ?: unnamed, shown)
    }
    class Added(val variant: HlsVariant, val angle: Int, val address: String)
    val added = ArrayList<Added>()
    val listed = HashSet<Triple<String, Int, String?>>()
    variants.forEachIndexed { at, variant ->
        val shown = shownBy(variant, pictures[at])
        for (rendition in pictures[at]) {
            val address = rendition["URI"]?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (rendition === shown || address == address(variant)) continue
            if (added.size == MOST_ADDED) break
            val angle = angleOf(key(rendition), rendition) ?: continue
            // Variants with one picture and another sound name one group.
            if (listed.add(Triple(address, angle, variant.attributes["AUDIO"]))) added += Added(variant, angle, address)
        }
    }
    if (angles.size < 2) return text
    val keys = angles.keys.toList()

    fun attributes(angle: Int): String {
        val key = keys[angle]
        val roles = described[key]?.get("CHARACTERISTICS").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return angleAttributes(angle, key.first, key.second, roles)
    }
    val out = ArrayList<String>()
    val tags = variants.withIndex().associate { (at, variant) -> variant.tagLine to (own[at] ?: 0) }
    lines.forEachIndexed { at, line ->
        if (at in renditions) return@forEachIndexed
        out += tags[at]?.let { line.trimEnd() + attributes(it) } ?: line
    }
    while (out.lastOrNull()?.isBlank() == true) out.removeAt(out.lastIndex)
    for (one in added) {
        // The id of a variant names its own playlist.
        out += withoutAttribute(lines[one.variant.tagLine].trimEnd(), "STABLE-VARIANT-ID") + attributes(one.angle)
        out += one.address
    }
    return out.joinToString("\n") + "\n"
}

/** More cameras, or more variants made for them, are no film but a playlist that wants to keep the player busy. */
private const val MOST_ANGLES = 32
private const val MOST_ADDED = 400

/** The tag [line] without the attribute [name], whose value is quoted. */
private fun withoutAttribute(line: String, name: String): String {
    val at = line.indexOf("$name=\"")
    if (at <= 0 || line[at - 1] != ',' && line[at - 1] != ':') return line
    val end = line.indexOf('"', at + name.length + 2).let { if (it < 0) line.length else it + 1 }
    return if (line[at - 1] == ',') line.removeRange(at - 1, end) else line.removeRange(at, minOf(end + 1, line.length))
}
