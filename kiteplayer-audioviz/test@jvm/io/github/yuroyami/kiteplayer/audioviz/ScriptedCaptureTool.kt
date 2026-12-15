package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import io.github.yuroyami.kiteplayer.audioviz.RenderHarness.toBufferedImage
import io.github.yuroyami.kiteplayer.audioviz.viz.RenderQuality
import io.github.yuroyami.kiteplayer.audioviz.viz.VisualizerSurface
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import org.junit.Assume.assumeTrue
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * Renders each drawing at a scripted musical moment, the same way on every run, for looking at
 * rather than for asserting (#1051). The music is built by hand by [CueFrames] from the drawing's
 * [Cue] in [CaptureCues], so a before and an after picture differ only by the drawing.
 *
 * It skips unless `VIZ_CUE` names drawings, so the gate and the normal test run leave it out:
 *
 * ```
 * VIZ_CUE="Bars" ./kotlin test -m kiteplayer-audioviz -p jvm --include-classes='*ScriptedCaptureTool'
 * VIZ_CUE=all VIZ_CUE_VARIANTS=all VIZ_CAPTURE_OUT="$HOME/.claude/notes/kiteplayer-audioviz-remaster/captures" \
 *     ./kotlin test -m kiteplayer-audioviz -p jvm --include-classes='*ScriptedCaptureTool'
 * ```
 *
 * - `VIZ_CUE`: catalogue names or entry class names, comma separated, or `all`.
 * - `VIZ_CUE_VARIANTS`: `base` (the default), `mirror` (bands and trace the other way), `noevents`
 *   (band bumps only), `nobump` (events only), a variant of the drawing's cue such as `drop`, or `all`.
 * - `VIZ_CUE_RUNS`: `material` (the render harness with the motion and light allowances at 1),
 *   `guarded` (the real surface with its flash guard and finishing pass), or both (the default).
 * - `VIZ_SIZE`: `WIDTHxHEIGHT`, 416x234 by default. A shader drawing renders on the processor here,
 *   so a large size is slow.
 * - `VIZ_PALETTE`: a palette name. The default is Artist once it exists, and Prism before.
 * - `VIZ_CAPTURE_OUT`: the root folder. Images land in `<root>/<EntryClass>/`. The default root is
 *   `build/captures/scripted` in the module.
 *
 * Each run writes the frames H - 1 s, H - 1, H, H + 1, H + 3, H + 12, H + 30, H + 60, H + 120 and
 * H + 240, plus the cue's checkpoints, as `cue-<variant>-<run>-H<offset>.png`. Each frame also gets a
 * 160 × 90 copy and a greyscale copy without alpha. `cue-manifest.txt` records how every run was made.
 */
class ScriptedCaptureTool {

    @Test
    fun renderScriptedMoments() {
        val wanted = System.getenv("VIZ_CUE")
        assumeTrue("Set VIZ_CUE to drawing names or 'all' to render scripted moments", wanted != null)
        useSkiaGraphics()
        val size = (System.getenv("VIZ_SIZE") ?: "416x234").split("x").map { it.trim().toInt() }
        val palette = CaptureOutput.palette(System.getenv("VIZ_PALETTE"), VizPalette.Artist)
        val runs = (System.getenv("VIZ_CUE_RUNS") ?: "material,guarded").split(",").map { it.trim() }
        val variantNames = (System.getenv("VIZ_CUE_VARIANTS") ?: "base").split(",").map { it.trim() }
        for (drawing in CaptureOutput.choose(checkNotNull(wanted))) {
            val cue = CaptureCues.of(drawing.name)
            if (cue == null) {
                println("no cue for ${drawing.name}")
                continue
            }
            val folder = CaptureOutput.folderFor(drawing, "build/captures/scripted")
            val manifest = File(folder, "cue-manifest.txt")
            for ((variant, frames) in variantsOf(cue, variantNames)) {
                for (run in runs) {
                    val fresh = VizCatalog.create().first { it.name == drawing.name }
                    val started = System.nanoTime()
                    val saved = capture(fresh, frames, run, size[0], size[1], palette, variant, folder)
                    manifest.appendText(
                        CaptureOutput.manifest(
                            listOf(
                                "tool" to "ScriptedCaptureTool",
                                "drawing" to "${drawing.name} (${CaptureOutput.entryClass(drawing)})",
                                "variant" to variant,
                                "run" to run,
                                "backend" to if (run == "guarded") "ImageComposeScene with VisualizerSurface" else "RenderHarness.forEachFrameOf on CanvasDrawScope",
                                "resolution" to "${size[0]}x${size[1]} at density 1",
                                "quality" to if (run == "guarded") "RenderQuality(1f, dynamic = false)" else "full canvas",
                                "post" to if (run == "guarded") "on" else "off",
                                "motion" to if (run == "guarded") "surface guard, reduced motion off" else "motion and light allowances at 1",
                                "seed" to "default (fresh catalogue instance)",
                                "palette" to palette.name,
                                "parameters" to CaptureOutput.parameters(fresh),
                                "event source" to "scripted: CueFrames, events once on the first frame at or after their time",
                                "sample rate" to "60 frames a second, no audio",
                                "time origin" to "frame j shows t = j / 60 s, H is frame ${frames.keyFrame}",
                                "frames" to saved.joinToString(" "),
                            ),
                        ) + "\n",
                    )
                    println("cue ${drawing.name} $variant $run: ${saved.size} frames in ${(System.nanoTime() - started) / 1_000_000} ms -> ${folder.absolutePath}")
                }
            }
        }
    }

    /** One run's input: the frame builder and the key frame. */
    private class Frames(val keyFrame: Int, val checkpoints: List<Float>, val build: () -> CueFrames)

    private fun variantsOf(cue: Cue, names: List<String>): List<Pair<String, Frames>> {
        fun of(c: Cue, mirrored: Boolean = false, events: Boolean = true, bumps: Boolean = true) =
            Frames(c.keyFrame, c.checkpoints) { CueFrames(c, mirrored, events, bumps) }
        val every = LinkedHashMap<String, Frames>()
        every["base"] = of(cue)
        every["mirror"] = of(cue, mirrored = true)
        every["noevents"] = of(cue, events = false)
        every["nobump"] = of(cue, bumps = false)
        for ((name, other) in cue.variants) every[name] = of(other)
        if (names == listOf("all")) return every.toList()
        return names.mapNotNull { name -> every[name]?.let { name to it } ?: run { println("no variant $name for ${cue.name}"); null } }
    }

    /** Renders one run and writes its chosen frames. Answers the offsets it wrote. */
    private fun capture(
        drawing: Visualization,
        frames: Frames,
        run: String,
        width: Int,
        height: Int,
        palette: VizPalette,
        variant: String,
        folder: File,
    ): List<String> {
        val key = frames.keyFrame
        val offsets = (listOf(-60, -1, 0, 1, 3, 12, 30, 60, 120, 240) + frames.checkpoints.map { Math.round(it * 60f) })
            .distinct().sorted()
        val wanted = offsets.associateBy { key + it }
        val last = wanted.keys.max()
        val source = frames.build()
        val saved = ArrayList<String>()
        fun keep(step: Int, image: BufferedImage) {
            val offset = wanted[step] ?: return
            val label = "H" + (if (offset < 0) "-" else "+") + Math.abs(offset).toString().padStart(3, '0')
            val stem = "cue-$variant-$run-$label"
            CaptureOutput.write(image, File(folder, "$stem.png"))
            CaptureOutput.write(CaptureOutput.scaled(image, 160, 90), File(folder, "$stem-160x90.png"))
            CaptureOutput.write(CaptureOutput.greyscale(image), File(folder, "$stem-grey.png"))
            saved += label
        }
        if (run == "guarded") {
            var current = source.frame(0)
            val scene = ImageComposeScene(width, height, Density(1f), content = {
                VisualizerSurface(
                    visualization = drawing,
                    frame = { current },
                    palette = palette,
                    modifier = Modifier.fillMaxSize(),
                    quality = RenderQuality(1f, dynamic = false),
                )
            })
            try {
                for (step in 0..last) {
                    if (step > 0) current = source.frame(step)
                    val image = scene.render((step + 1L) * 16_666_667L)
                    try {
                        if (step in wanted) keep(step, image.toComposeImageBitmap().toAwtImage())
                    } finally {
                        image.close()
                    }
                }
            } finally {
                scene.close()
            }
        } else {
            RenderHarness.forEachFrameOf(
                drawing, width, height, last + 1, palette,
                source = { step -> source.frame(step) },
            ) { bitmap, step -> if (step in wanted) keep(step, bitmap.toBufferedImage()) }
        }
        return saved
    }
}

/** Output folders, file writing and manifest lines shared by [ScriptedCaptureTool] and [MusicCaptureTool]. */
internal object CaptureOutput {

    /** The drawing's class name, which names its capture folder: `NeonLoFi` for Night Drive. */
    fun entryClass(drawing: Visualization): String = drawing::class.simpleName ?: drawing.name

    /** `<root>/<EntryClass>`, where the root is `VIZ_CAPTURE_OUT` or [default]. A leading `~/` is the home folder. */
    fun folderFor(drawing: Visualization, default: String): File {
        val root = System.getenv("VIZ_CAPTURE_OUT")?.takeIf { it.isNotBlank() }?.let {
            if (it.startsWith("~/")) System.getProperty("user.home") + it.substring(1) else it
        } ?: default
        return File(root, entryClass(drawing)).apply { mkdirs() }
    }

    /** Fresh drawings by catalogue name or entry class name, comma separated, or the whole catalogue for `all`. */
    fun choose(names: String): List<Visualization> {
        val catalogue = VizCatalog.create()
        val list = names.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        if (list == listOf("all")) return catalogue
        return list.mapNotNull { wanted ->
            catalogue.firstOrNull { it.name.equals(wanted, ignoreCase = true) || entryClass(it).equals(wanted, ignoreCase = true) }
                ?: run { println("no drawing named $wanted"); null }
        }
    }

    fun palette(name: String?, default: VizPalette): VizPalette = named(name) ?: default

    /** A built-in palette by name, or Artist by "Artist" or its full name, or null. */
    fun named(name: String?): VizPalette? = when {
        name == null -> null
        name.equals("Artist", ignoreCase = true) || name.equals(VizPalette.Artist.name, ignoreCase = true) -> VizPalette.Artist
        else -> VizPalette.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    fun parameters(drawing: Visualization): String =
        drawing.params.joinToString(", ") { "${it.name}=${it.value}" }.ifEmpty { "none" }

    /** A block of `key: value` lines, after the machine and version lines. */
    fun manifest(fields: List<Pair<String, String>>): String = buildString {
        for ((key, value) in environment + fields) append(key).append(": ").append(value).append('\n')
    }

    private val environment: List<Pair<String, String>> by lazy {
        listOf(
            "commit" to commit(),
            "kotlin stdlib" to KotlinVersion.CURRENT.toString(),
            "skia" to (runCatching {
                File(org.jetbrains.skia.Image::class.java.protectionDomain.codeSource.location.toURI()).name
            }.getOrNull() ?: "unknown"),
            "os" to "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}",
            "java" to System.getProperty("java.version"),
        )
    }

    /** The checkout's commit, marked when the module has uncommitted changes. */
    private fun commit(): String {
        fun git(vararg args: String): String? = runCatching {
            val process = ProcessBuilder("git", *args).redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().readText().trim()
            if (process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0) text else null
        }.getOrNull()
        val head = git("rev-parse", "--short", "HEAD") ?: return "unknown"
        val dirty = git("status", "--porcelain", "--", ".")?.isNotEmpty() == true
        return if (dirty) "$head with uncommitted changes" else head
    }

    fun write(image: BufferedImage, file: File) {
        file.parentFile.mkdirs()
        ImageIO.write(image, "png", file)
    }

    fun scaled(image: BufferedImage, width: Int, height: Int): BufferedImage {
        val out = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(image, 0, 0, width, height, null)
        g.dispose()
        return out
    }

    /** The picture as opaque greyscale, by Rec. 709 luma. */
    fun greyscale(image: BufferedImage): BufferedImage {
        val out = BufferedImage(image.width, image.height, BufferedImage.TYPE_BYTE_GRAY)
        val raster = out.raster
        for (y in 0 until image.height) for (x in 0 until image.width) {
            val p = image.getRGB(x, y)
            val luma = 0.2126f * (p shr 16 and 0xFF) + 0.7152f * (p shr 8 and 0xFF) + 0.0722f * (p and 0xFF)
            raster.setSample(x, y, 0, luma.toInt().coerceIn(0, 255))
        }
        return out
    }
}
