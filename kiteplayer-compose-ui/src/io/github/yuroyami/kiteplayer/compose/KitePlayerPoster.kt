@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.compose

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.view.PosterOptions
import io.github.yuroyami.kiteplayer.view.posterBelongs
import io.github.yuroyami.kiteplayer.view.posterShows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A picture over the video until the item's first picture is there, where a plain player shows a black box (#1728):
 *
 * ```kotlin
 * KitePlayerVideo(player) {
 *     KitePlayerPoster(player) { scale ->
 *         Image(poster, contentDescription = null, Modifier.fillMaxSize(), contentScale = scale)
 *     }
 *     KitePlayerControls(player)
 * }
 * ```
 *
 * It stands from the start, also before anything is open, and fades away at the first picture. It comes back for the next
 * item, stays under the words of an open that failed, and [options] says what it does at the end and for sound alone.
 *
 * [content] draws it and gets the scale that gives a picture the fit of the film, from [KitePlayer.setVideoScale]. Null
 * draws the item's own cover from [KitePlayer.coverArt], and shows nothing for an item without one. The player loads
 * nothing for it. [background] lies under the content, over what the video shows.
 */
@Composable
public fun BoxScope.KitePlayerPoster(
    player: KitePlayer?,
    modifier: Modifier = Modifier,
    options: PosterOptions = PosterOptions.Default,
    background: Color = Color.Black,
    content: (@Composable BoxScope.(ContentScale) -> Unit)? = null,
) {
    val cover = if (content == null) coverOf(player) else null
    val shown = posterShown(player, options) && (content != null || cover != null)
    val scale = when (player?.state?.collectAsState()?.value?.videoScale) {
        VideoScale.Fill -> ContentScale.Crop
        VideoScale.Stretch -> ContentScale.FillBounds
        else -> ContentScale.Fit
    }
    AnimatedVisibility(
        visible = shown,
        modifier = Modifier.matchParentSize().then(modifier),
        enter = EnterTransition.None,
        exit = fadeOut(tween(options.fadeMillis.toInt())),
    ) {
        Box(Modifier.fillMaxSize().background(background), contentAlignment = Alignment.Center) {
            if (content != null) content(scale) else HeldCover(cover, scale)
        }
    }
}

/** The cover, or the last one while it fades away after the item closed. */
@Composable
private fun HeldCover(cover: ImageBitmap?, scale: ContentScale) {
    val held = remember { arrayOfNulls<ImageBitmap>(1) }
    if (cover != null) held[0] = cover
    held[0]?.let { Image(it, contentDescription = null, Modifier.fillMaxSize(), contentScale = scale) }
}

@Composable
private fun posterShown(player: KitePlayer?, options: PosterOptions): Boolean {
    if (player == null) return true
    val flow = remember(player, options) { posterShows(player.state, player.pictureShown, options) }
    val first = remember(player, options) { posterBelongs(player.state.value, player.pictureShown.value, options) }
    val shown by flow.collectAsState(first)
    return shown
}

@Composable
private fun coverOf(player: KitePlayer?): ImageBitmap? {
    val cover = player?.coverArt?.collectAsState()?.value
    val picture by produceState<ImageBitmap?>(null, cover) {
        value = null
        value = cover?.let { withContext(Dispatchers.Default) { runCatching { decodePicture(it.bytes) }.getOrNull() } }
    }
    return picture
}

/** The picture in [bytes], a JPEG or a PNG as a rule, or null or an exception for one that cannot be read. */
internal expect fun decodePicture(bytes: ByteArray): ImageBitmap?
