@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class, NativeRuntimeApi::class, BetaInteropApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.autoreleasepool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.UIKit.UIView
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours

/**
 * A view that enters a window again makes new controls, and the old ones are freed (#1370).
 *
 * The seek bar of the iPhone is not in this test: a slider stops a process that has no application
 * object, which a unit test is.
 */
class DroppedControlsTest {

    @Test
    fun controlsThatWereClosedAreFreed() {
        val dropped = dropped()
        // UIKit holds a view until its layout is committed, and Kotlin releases UIKit objects on the main
        // queue, so both need the main run loop to turn between the collections.
        repeat(5) {
            GC.collect()
            autoreleasepool { NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.05)) }
        }
        assertNull(dropped.value, "a block of a button still holds the controls")
    }

    /** In a function of its own, so nothing on the stack holds the controls afterwards. */
    private fun dropped(): WeakReference<UIView> = autoreleasepool {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val model = PlayerControlsModel(ScriptedControlsPlayer(playingSnapshot()), scope, PlayerControlsStrings.Default, 1.hours, DefaultControlsSpeeds, scope)
        val overlay = playerControlsOverlay(model, scope)
        overlay.view.setFrame(CGRectMake(0.0, 0.0, 800.0, 450.0))
        overlay.view.layoutIfNeeded()
        overlay.close()
        model.close()
        WeakReference(overlay.view)
    }
}
