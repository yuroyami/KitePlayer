package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.PostSwitches
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.VizTransition

/**
 * What a viewer chose in this state, as names and values in turn, for a saved composition (#1460).
 * [systemCalm] is the system's reduced motion: only a choice that differs from it is one to keep.
 */
internal fun AudioVizState.choices(systemCalm: Boolean): ArrayList<String> {
    val out = ArrayList<String>()
    fun put(name: String, value: Any) {
        out += name
        out += value.toString()
    }
    put("drawing", showing.name)
    put("palette", palette.name)
    put("directed", directed)
    put("visible", visible)
    put("fps", framesPerSecond)
    put("scale", quality.scale)
    put("dynamic", quality.dynamic)
    director.preferred?.let { put("transition", it.name) }
    if (reducedMotion != systemCalm) put("reducedMotion", reducedMotion)
    if (!switches.bloom) put("bloom", false)
    if (!switches.aberration) put("aberration", false)
    if (!switches.vignette) put("vignette", false)
    if (!switches.grain) put("grain", false)
    if (!switches.glitch) put("glitch", false)
    if (!switches.scanlines) put("scanlines", false)
    for (drawing in catalogue) for (param in drawing.params) {
        if (param.value != param.default) put(paramKey(drawing.name, param.name), param.value)
    }
    return out
}

/** Puts [saved], from [choices], back. A name that is gone in a newer version is passed over. */
internal fun AudioVizState.choose(saved: List<String>) {
    val kept = HashMap<String, String>()
    for (i in 0 until saved.size - 1 step 2) kept[saved[i]] = saved[i + 1]
    for (drawing in catalogue) for (param in drawing.params) {
        kept[paramKey(drawing.name, param.name)]?.toFloatOrNull()?.let { param.value = it }
    }
    catalogue.firstOrNull { it.name == kept["drawing"] }?.let { drawing = it }
    (VizPalette.entries + VizPalette.Artist).firstOrNull { it.name == kept["palette"] }?.let { palette = it }
    kept["directed"]?.let { directed = it.toBoolean() }
    kept["visible"]?.let { visible = it.toBoolean() }
    kept["fps"]?.toIntOrNull()?.let { if (it == 0 || it >= 10) framesPerSecond = it }
    kept["scale"]?.toFloatOrNull()?.let { quality.scale = it }
    kept["dynamic"]?.let { quality.dynamic = it.toBoolean() }
    kept["transition"]?.let { name -> director.preferred = VizTransition.entries.firstOrNull { it.name == name } }
    kept["reducedMotion"]?.let { reducedMotion = it.toBoolean() }
    switches = PostSwitches(
        bloom = "bloom" !in kept,
        aberration = "aberration" !in kept,
        vignette = "vignette" !in kept,
        grain = "grain" !in kept,
        glitch = "glitch" !in kept,
        scanlines = "scanlines" !in kept,
    )
}

private fun paramKey(drawing: String, param: String): String = "$drawing/$param"
