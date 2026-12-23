package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import io.github.yuroyami.kiteplayer.KiteLog
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlaybackStatus
import kotlin.time.Duration

@Composable
internal actual fun platformKitePlayerSurface(
    player: KitePlayer?,
    modifier: Modifier,
    keepDisplayAwake: Boolean,
    accessibilityVideoLabel: String?,
    accessibilityStateFormat: ((PlaybackStatus, Duration, Duration?) -> String)?,
) {
    // The sound plays here, so an empty box with no word of why looks like a fault (#1383).
    if (!saidNoVideo) {
        saidNoVideo = true
        KiteLog.log(
            "KitePlayerSurface",
            "wasmJs has no platform video surface, so this KitePlayerSurface stays empty; Compose video on wasmJs is KiteVideo",
        )
    }
    EmptyKitePlayerSurface(modifier)
}

/** The page has one thread, so a plain flag. */
private var saidNoVideo = false
