package io.github.yuroyami.kiteplayer.view

import android.content.Context
import android.view.View
import kotlin.test.Test
import kotlin.test.assertEquals

/** The view refuses the recolouring of Android 10 and later (#1284). */
class ForceDarkTest {
    private class RecordingView : View(null as Context?) {
        val answers = mutableListOf<Boolean>()

        override fun setForceDarkAllowed(allow: Boolean) {
            answers += allow
        }
    }

    @Test
    fun theViewRefusesForcedDarkFromAndroid10() {
        val view = RecordingView()
        view.refuseForceDark(sdkInt = 28)
        assertEquals(emptyList(), view.answers, "Android 9 has no such call")
        view.refuseForceDark(sdkInt = 29)
        assertEquals(listOf(false), view.answers)
    }
}
