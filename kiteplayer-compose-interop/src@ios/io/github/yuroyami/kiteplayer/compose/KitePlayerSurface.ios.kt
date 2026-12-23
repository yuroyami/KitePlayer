package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.PlaybackStatus
import io.github.yuroyami.kiteplayer.mobile.installMobileRenderer
import io.github.yuroyami.kiteplayer.view.DEFAULT_VIDEO_ACCESSIBILITY_LABEL
import io.github.yuroyami.kiteplayer.view.KitePlayerUIView
import io.github.yuroyami.kiteplayer.view.accessibilityStateText
import kotlin.time.Duration

@Composable
internal actual fun platformKitePlayerSurface(
    player: KitePlayer?,
    modifier: Modifier,
    keepDisplayAwake: Boolean,
    accessibilityVideoLabel: String?,
    accessibilityStateFormat: ((PlaybackStatus, Duration, Duration?) -> String)?,
) {
    UIKitView(
        factory = { KitePlayerUIView().apply { installMobileRenderer() } },
        modifier = modifier,
        update = { view ->
            view.keepDisplayAwake = keepDisplayAwake
            // Only on a change: each assignment makes the view tell a screen reader again.
            val label = accessibilityVideoLabel ?: DEFAULT_VIDEO_ACCESSIBILITY_LABEL
            if (view.accessibilityVideoLabel != label) view.accessibilityVideoLabel = label
            val format = accessibilityStateFormat ?: ::accessibilityStateText
            if (view.accessibilityStateFormat != format) view.accessibilityStateFormat = format
            if (view.player !== player) view.player = player
        },
        // A list hands the view of a row that left to one that comes in, with its surface and its
        // renderer (#1390). The next update gives it everything else again.
        onReset = { view -> view.player = null },
        onRelease = { view -> view.release() },
        // Compose hides a native view from VoiceOver unless it is told not to. The view has the label
        // and the state that the parameters above give it (#1368).
        properties = UIKitInteropProperties(isNativeAccessibilityEnabled = true),
    )
}
