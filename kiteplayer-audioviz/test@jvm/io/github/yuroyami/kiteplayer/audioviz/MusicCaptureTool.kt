package io.github.yuroyami.kiteplayer.audioviz

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import io.github.yuroyami.kiteplayer.audioviz.RenderHarness.Song
import io.github.yuroyami.kiteplayer.audioviz.viz.RenderQuality
import io.github.yuroyami.kiteplayer.audioviz.viz.VisualizerSurface
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizPalette
import org.junit.Assume.assumeTrue
import java.io.File
import kotlin.test.Test

/**
 * Renders before and after stills of drawings from the test songs, through the real surface, for
 * looking at rather than for asserting (#1051). Every still comes from a fresh player and a fresh
 * drawing, so the same step of the same song gives the same picture on every run.
 *
 * It skips unless `VIZ_CAPTURE` names drawings, so the gate and the normal test run leave it out:
 *
 * ```
 * VIZ_CAPTURE=all VIZ_LABEL=before VIZ_CAPTURE_OUT="$HOME/.claude/notes/kiteplayer-audioviz-remaster/captures" \
 *     ./kotlin test -m kiteplayer-audioviz -p jvm --include-classes='*MusicCaptureTool'
 * VIZ_CAPTURE=Bars VIZ_LABEL=after VIZ_PALETTES=Prism,Artist ./kotlin test -m kiteplayer-audioviz -p jvm --include-classes='*MusicCaptureTool'
 * ```
 *
 * - `VIZ_CAPTURE`: catalogue names or entry class names, comma separated, or `all`.
 * - `VIZ_LABEL`: the first word of each file name, such as `before` or `after`. `capture` by default.
 * - `VIZ_PALETTES`: palette names, comma separated. Prism by default. Render an old drawing in
 *   Prism, and a new drawing in Prism and in Artist.
 * - `VIZ_LONG=1`: adds a still at 16 s, from 23 s of the drum loop.
 * - `VIZ_CAPTURE_OUT`: the root folder. Images land in `<root>/<EntryClass>/`. The default root is
 *   `build/captures/music` in the module.
 *
 * The stills, each from its own run:
 *
 * - `<label>-<palette>-416x234-s39.png` and `-s78.png`: the drum loop (`Song.Lively`).
 * - `<label>-<palette>-calm-416x234-s78.png`: the calm pad (`Song.Calm`).
 * - `<label>-<palette>-phone-216x384-s50.png`: the drum loop on a portrait phone.
 * - `<label>-<palette>-416x234-s480.png`: the drum loop at 16 s, with `VIZ_LONG=1`.
 *
 * A run steps at 30 frames a second: step n reads `player.next(1 / 30 s)` and renders at
 * (n + 1) × 33,333,333 ns. The player hears 3 s of the song before step 0. Each still has a
 * `.txt` sidecar with the timestamp of every step, and `music-manifest.txt` records each run.
 */
class MusicCaptureTool {

    private class Case(val name: String, val song: Song, val seconds: Float, val width: Int, val height: Int, val step: Int)

    @Test
    fun renderMusicStills() {
        val wanted = System.getenv("VIZ_CAPTURE")
        assumeTrue("Set VIZ_CAPTURE to drawing names or 'all' to render stills from the test songs", wanted != null)
        useSkiaGraphics()
        val label = System.getenv("VIZ_LABEL")?.takeIf { it.isNotBlank() } ?: "capture"
        val palettes = (System.getenv("VIZ_PALETTES") ?: "Prism").split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .mapNotNull { name -> VizPalette.entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: run { println("no palette $name"); null } }
        val cases = buildList {
            add(Case("416x234-s39", Song.Lively, 9f, 416, 234, 39))
            add(Case("416x234-s78", Song.Lively, 9f, 416, 234, 78))
            add(Case("calm-416x234-s78", Song.Calm, 9f, 416, 234, 78))
            add(Case("phone-216x384-s50", Song.Lively, 9f, 216, 384, 50))
            if (System.getenv("VIZ_LONG") == "1") add(Case("416x234-s480", Song.Lively, 23f, 416, 234, 480))
        }
        for (drawing in CaptureOutput.choose(checkNotNull(wanted))) {
            val folder = CaptureOutput.folderFor(drawing, "build/captures/music")
            val manifest = File(folder, "music-manifest.txt")
            for (palette in palettes) for (case in cases) {
                val stem = "$label-${palette.name.lowercase()}-${case.name}"
                val fresh = VizCatalog.create().first { it.name == drawing.name }
                val started = System.nanoTime()
                val times = render(fresh, case, palette, File(folder, "$stem.png"))
                File(folder, "$stem.txt").writeText(times)
                manifest.appendText(
                    CaptureOutput.manifest(
                        listOf(
                            "tool" to "MusicCaptureTool",
                            "still" to "$stem.png",
                            "drawing" to "${drawing.name} (${CaptureOutput.entryClass(drawing)})",
                            "backend" to "ImageComposeScene with VisualizerSurface",
                            "resolution" to "${case.width}x${case.height} at density 1",
                            "quality" to "RenderQuality(1f, dynamic = false)",
                            "post" to "on",
                            "motion" to "surface guard, reduced motion off",
                            "seed" to "default (fresh catalogue instance)",
                            "palette" to palette.name,
                            "parameters" to CaptureOutput.parameters(fresh),
                            "event source" to "SongPlayer with the real analyser, RenderHarness.player(Song.${case.song}, ${case.seconds}f)",
                            "sample rate" to "48000 Hz audio, 30 steps a second",
                            "time origin" to "3 s of the song heard before step 0, step n renders at (n + 1) x 33333333 ns",
                            "step" to case.step.toString(),
                        ),
                    ) + "\n",
                )
                println("music ${drawing.name} $stem in ${(System.nanoTime() - started) / 1_000_000} ms -> ${folder.absolutePath}")
            }
        }
    }

    /** Renders one case from a fresh player, writes the still at its step, and answers the timestamp lines. */
    private fun render(drawing: io.github.yuroyami.kiteplayer.audioviz.viz.Visualization, case: Case, palette: VizPalette, file: File): String {
        val player = RenderHarness.player(case.song, case.seconds)
        var current = player.latest
        val times = StringBuilder("step render_ns frame_pts_us\n")
        val scene = ImageComposeScene(case.width, case.height, Density(1f), content = {
            VisualizerSurface(
                visualization = drawing,
                frame = { current },
                palette = palette,
                modifier = Modifier.fillMaxSize(),
                post = true,
                quality = RenderQuality(1f, dynamic = false),
            )
        })
        try {
            for (step in 0..case.step) {
                current = player.next(1f / 30f)
                val nanos = (step + 1L) * 33_333_333L
                times.append(step).append(' ').append(nanos).append(' ').append(current.ptsMicros).append('\n')
                val image = scene.render(nanos)
                try {
                    if (step == case.step) CaptureOutput.write(image.toComposeImageBitmap().toAwtImage(), file)
                } finally {
                    image.close()
                }
            }
        } finally {
            scene.close()
        }
        return times.toString()
    }
}
