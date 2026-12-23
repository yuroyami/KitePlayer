package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.shader.NeonLoFi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.yuroyami.kiteplayer.audioviz.viz.PostSwitches
import io.github.yuroyami.kiteplayer.audioviz.viz.SurfaceMemory
import io.github.yuroyami.kiteplayer.audioviz.viz.Visualization
import io.github.yuroyami.kiteplayer.audioviz.viz.VizSurface
import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import kotlinx.coroutines.delay

/**
 * Every drawing at once, each live in a small tile, in one flat grid searchable by name.
 * Tapping a tile shows that drawing in [state], then calls [onPick] so the caller can close the panel.
 *
 * The tiles draw copies of their own, made by the function that made the drawings of [state], so
 * their trails stay apart from the big one, and redraw at most fifteen times a second, respecting a
 * lower [AudioVizState.framesPerSecond] cap.
 * Parameter values follow the configured drawings. Show it over a [KiteAudioViz] of the same state,
 * which keeps the analysis moving. [labels] are the words, for an application in another language,
 * and the search looks at the names that they give.
 */
@Composable
public fun AudioVizBrowser(
    state: AudioVizState,
    modifier: Modifier = Modifier,
    labels: AudioVizPanelLabels = DefaultPanelLabels,
    onPick: (Visualization) -> Unit = {},
) {
    AudioVizBrowserOf(state, modifier, onPick, makeTiles = state.drawings, labels)
}

/** [AudioVizBrowser] over the tiles [makeTiles] makes, which a test hands drawings that count what they see (#673). */
@Composable
internal fun AudioVizBrowserOf(
    state: AudioVizState,
    modifier: Modifier,
    onPick: (Visualization) -> Unit,
    makeTiles: () -> List<Visualization>,
    labels: AudioVizPanelLabels = DefaultPanelLabels,
) {
    val tiles = remember { makeTiles() }
    val previewParams = remember(state, tiles) {
        tiles.flatMap { tile ->
            val configured = state.catalogue.firstOrNull { it.name == tile.name }
            tile.params.mapNotNull { preview ->
                configured?.params?.firstOrNull { it.name == preview.name }?.let { it to preview }
            }
        }
    }
    val neonPreviews = remember(state, tiles) {
        tiles.filterIsInstance<NeonLoFi>().mapNotNull { tile ->
            state.catalogue.filterIsInstance<NeonLoFi>()
                .firstOrNull()?.let { it to tile }
        }
    }
    DisposableEffect(state) {
        state.browsers++
        onDispose { state.browsers-- }
    }
    val query = rememberTextFieldState()
    val tileRate = if (state.framesPerSecond > 0) minOf(TILE_RATE, state.framesPerSecond) else TILE_RATE
    LaunchedEffect(state, tileRate, previewParams) {
        while (true) {
            // Separate animation state, but the same settings as the drawing being previewed.
            for ((configured, preview) in previewParams) preview.value = configured.value
            for ((configured, preview) in neonPreviews) preview.copyRecipeFrom(configured)
            delay(1_000L / tileRate)
        }
    }

    val wanted = query.text.toString().trim()
    val matches = tiles.filter { VizCatalog.matchesSearch(labels.nameOf(it.name), wanted) }

    Column(modifier.fillMaxSize().background(Color(0xE6070910)).padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            BasicText(
                labels.browse,
                style = TextStyle(color = PanelColors.Bright, fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
            )
            SearchField(
                query,
                hint = labels.searchHint,
                modifier = Modifier.weight(1f).widthIn(max = 300.dp),
            )
        }
        Note(
            labels.browseNote(tiles.size),
            Modifier.padding(top = 8.dp, bottom = 4.dp),
            PanelColors.Faint,
        )
        LazyVerticalGrid(columns = GridCells.Adaptive(160.dp), modifier = Modifier.fillMaxSize()) {
            items(matches, key = { it.name }) { tile ->
                // Each tile reads through a source of its own, which its clock takes from at each
                // step, so it sees every event once. One source for the grid, read on a timer that
                // drifts from the tiles' clocks, stepped a frame twice with its events, or never (#673).
                val tileSource = remember(state, tile) { state.frameSource() }
                Column(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            val picked = state.catalogue.firstOrNull { it.name == tile.name } ?: return@clickable
                            state.drawing = picked
                            onPick(picked)
                        }
                        .padding(6.dp),
                ) {
                    CompositionLocalProvider(LocalAnalyserFeed provides state.boundFeed) {
                        VizSurface(
                            director = null,
                            drawing = tile,
                            memory = remember(tile) { SurfaceMemory() },
                            frame = { tileSource.take() },
                            palette = state.palette,
                            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)),
                            future = null,
                            post = false,
                            switches = PostSwitches.All,
                            stats = null,
                            quality = null,
                            reducedMotion = state.reducedMotion,
                            visible = true,
                            framesPerSecond = tileRate,
                            rest = { state.awaitMotion() },
                        )
                    }
                    Note(labels.nameOf(tile.name), Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

private const val TILE_RATE = 15
