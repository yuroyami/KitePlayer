package io.github.yuroyami.kiteplayer.compose

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.Layout

/** What stands where the video would be in the preview of an IDE: a dark area with a play sign (#1631). */
@Composable
internal fun PreviewSurface(modifier: Modifier) {
    Layout(
        content = {},
        modifier = modifier.drawBehind {
            drawRect(Color(0xFF15181E))
            val half = size.minDimension / 10
            val sign = Path().apply {
                moveTo(center.x - half * 0.8f, center.y - half)
                lineTo(center.x + half, center.y)
                lineTo(center.x - half * 0.8f, center.y + half)
                close()
            }
            drawPath(sign, Color(0xFF6B7280))
        },
    ) { _, constraints ->
        layout(constraints.minWidth, constraints.minHeight) {}
    }
}
