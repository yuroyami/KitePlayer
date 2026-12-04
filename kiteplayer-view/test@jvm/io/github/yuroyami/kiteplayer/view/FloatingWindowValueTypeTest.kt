package io.github.yuroyami.kiteplayer.view

import kotlin.test.Test

// The floating window options are plain classes with hand-written equals, hashCode, toString and copy (#676).
class FloatingWindowValueTypeTest {
    @Test
    fun floatingWindowLabelsKeepTheContractOfADataClass() {
        val base = FloatingWindowLabels()
        assertGrowsLikeADataClass(
            base,
            base.copy(),
            listOf("play", "pause", "backToApp", "close"),
            listOf(base.copy(play = "x"), base.copy(pause = "x"), base.copy(backToApp = "x"), base.copy(close = "x")),
        )
    }

    @Test
    fun floatingWindowOptionsKeepTheContractOfADataClass() {
        val base = FloatingWindowOptions()
        assertGrowsLikeADataClass(
            base,
            base.copy(),
            listOf("widthFraction", "corner", "margin", "labels"),
            listOf(
                base.copy(widthFraction = 0.5f),
                base.copy(corner = FloatingCorner.TopLeft),
                base.copy(margin = 8),
                base.copy(labels = FloatingWindowLabels(play = "x")),
            ),
        )
    }
}
