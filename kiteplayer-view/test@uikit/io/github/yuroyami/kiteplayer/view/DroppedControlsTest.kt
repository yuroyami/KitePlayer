@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class, NativeRuntimeApi::class, BetaInteropApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.autoreleasepool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSDate
import platform.Foundation.NSRunLoop
import platform.Foundation.NSSelectorFromString
import platform.Foundation.dateWithTimeIntervalSinceNow
import platform.Foundation.runUntilDate
import platform.QuartzCore.CALayer
import platform.UIKit.UIAction
import platform.UIKit.UIActivityIndicatorView
import platform.UIKit.UIActivityIndicatorViewStyleLarge
import platform.UIKit.UIButton
import platform.UIKit.UIButtonTypeSystem
import platform.UIKit.UIControlEventPrimaryActionTriggered
import platform.UIKit.UIControlStateNormal
import platform.UIKit.UIFont
import platform.UIKit.UIFontMetrics
import platform.UIKit.UIGestureRecognizer
import platform.UIKit.UIImage
import platform.UIKit.UILabel
import platform.UIKit.UIMenu
import platform.UIKit.UIProgressView
import platform.UIKit.UIScrollView
import platform.UIKit.UITapGestureRecognizer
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
        val dropped = dropped(laidOut = true)
        if (isFreed(dropped)) return
        // Which part holds them, for a system that only CI has (#1919).
        val held = listOf(
            "without a layout" to dropped(laidOut = false),
            "without its parts" to dropped(laidOut = false, emptied = true),
            "the panel alone" to panel(),
            "a view with nothing in it" to plain {},
            "with a button" to plain { addSubview(UIButton(frame = bounds)) },
            "with a label" to plain { addSubview(UILabel(frame = bounds)) },
            "with a progress bar" to plain { addSubview(UIProgressView(frame = bounds)) },
            "with a button of the system and its action" to plain {
                addSubview(UIButton.buttonWithType(UIButtonTypeSystem).apply { addAction(UIAction.actionWithHandler { _ -> }, forControlEvents = UIControlEventPrimaryActionTriggered) })
            },
            "with a button that shows a menu" to plain {
                addSubview(
                    UIButton(frame = bounds).apply {
                        showsMenuAsPrimaryAction = true
                        menu = UIMenu.menuWithTitle("a menu", children = listOf(UIAction.actionWithTitle("an entry", image = null, identifier = null) { _ -> }))
                    },
                )
            },
            "with a label that follows the text size" to plain { addSubview(UILabel(frame = bounds).apply { adjustsFontForContentSizeCategory = true }) },
            "that uses itself while it is made" to made { SelfUsingView() },
            "with a field that is filled later" to made { LaterFieldView().apply { fill() } },
            "with a part in a field" to made { FieldView() },
            "with a coroutine that is over" to made { WatchingView().apply { watch.cancel() } },
            "with a spinner" to plain { addSubview(UIActivityIndicatorView(activityIndicatorStyle = UIActivityIndicatorViewStyleLarge)) },
            "with a tap that calls it" to made { TappedView() },
            "with a Kotlin view in it" to plain { addSubview(PlainView()) },
            "with a Kotlin view in a field" to made { KotlinFieldView() },
            "with a layer in a field" to made { LayerView() },
            "that says where the focus goes" to made { FocusView() },
            "with a tap in a field that is off" to made { FieldTapView() },
            "with a scroll view" to plain { addSubview(UIScrollView(frame = bounds)) },
            "with a button that is hidden and off" to plain { addSubview(UIButton(frame = bounds).apply { setHidden(true); setEnabled(false) }) },
            "with a button with an icon of the system" to plain {
                addSubview(UIButton(frame = bounds).apply { setImage(UIImage.systemImageNamed("goforward.10"), forState = UIControlStateNormal) })
            },
            "with a scaled font" to plain {
                addSubview(UILabel(frame = bounds).apply { font = UIFontMetrics.defaultMetrics.scaledFontForFont(UIFont.systemFontOfSize(14.0), maximumPointSize = 22.0) })
            },
        ).filterNot { (_, view) -> isFreed(view) }.map { it.first }
        assertNull(dropped.value, "something still holds the controls. Held as well: $held")
    }

    /** A Kotlin view with one part of the system in it. */
    private class PlainView : UIView(frame = CGRectMake(0.0, 0.0, 800.0, 450.0))

    private class SelfUsingView : UIView(frame = CGRectMake(0.0, 0.0, 800.0, 450.0)) {
        init {
            setHidden(true)
        }
    }

    private class LaterFieldView : UIView(frame = CGRectMake(0.0, 0.0, 800.0, 450.0)) {
        private var part: UIView? = null

        fun fill() {
            part = UIView(frame = bounds).also { addSubview(it) }
        }
    }

    private class FieldView : UIView(frame = CGRectMake(0.0, 0.0, 800.0, 450.0)) {
        val part = UIView(frame = bounds).also { addSubview(it) }
    }

    private class TappedView : UIView(frame = CGRectMake(0.0, 0.0, 800.0, 450.0)) {
        init {
            addGestureRecognizer(UITapGestureRecognizer(target = this, action = NSSelectorFromString("tapped")))
        }

        @ObjCAction
        fun tapped() = Unit
    }

    private class KotlinFieldView : UIView(frame = CGRectMake(0.0, 0.0, 800.0, 450.0)) {
        val part = PlainView().also { addSubview(it) }
    }

    private class LayerView : UIView(frame = CGRectMake(0.0, 0.0, 800.0, 450.0)) {
        val part = CALayer().also { layer.addSublayer(it) }
    }

    private class FocusView : UIView(frame = CGRectMake(0.0, 0.0, 800.0, 450.0)) {
        override fun canBecomeFocused(): Boolean = true
        override fun preferredFocusEnvironments(): List<*> = listOf(this)
    }

    private class FieldTapView : UIView(frame = CGRectMake(0.0, 0.0, 800.0, 450.0)) {
        private val tap = UITapGestureRecognizer(target = this, action = NSSelectorFromString("tapped")).apply { enabled = false }

        init {
            addGestureRecognizer(tap)
        }

        @ObjCAction
        fun tapped() = Unit
    }

    private class WatchingView : UIView(frame = CGRectMake(0.0, 0.0, 800.0, 450.0)) {
        private val state = MutableStateFlow(false)
        val watch = CoroutineScope(Dispatchers.Unconfined).launch { state.collect { setHidden(it) } }
    }

    /** Not in the test itself: `autoreleasepool` is inline, so the view would stay on the stack of its caller. */
    private fun made(view: () -> UIView): WeakReference<UIView> = autoreleasepool { WeakReference(view()) }

    private fun plain(fill: UIView.() -> Unit): WeakReference<UIView> = autoreleasepool {
        val view = PlainView()
        view.fill()
        WeakReference(view)
    }

    /**
     * UIKit holds a view until its layout is committed, and Kotlin releases UIKit objects on the main queue, so both
     * need the main run loop to turn between the collections. How long that takes is up to the system.
     */
    private fun isFreed(view: WeakReference<UIView>): Boolean {
        repeat(50) {
            GC.collect()
            if (view.value == null) return true
            autoreleasepool { NSRunLoop.mainRunLoop.runUntilDate(NSDate.dateWithTimeIntervalSinceNow(0.1)) }
        }
        return view.value == null
    }

    /** In a function of its own, so nothing on the stack holds the controls afterwards. */
    private fun dropped(laidOut: Boolean, emptied: Boolean = false): WeakReference<UIView> = autoreleasepool {
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val model = model(scope)
        val overlay = playerControlsOverlay(model, scope)
        if (laidOut) {
            overlay.view.setFrame(CGRectMake(0.0, 0.0, 800.0, 450.0))
            overlay.view.layoutIfNeeded()
        }
        overlay.close()
        model.close()
        if (emptied) {
            overlay.view.subviews.forEach { (it as UIView).removeFromSuperview() }
            overlay.view.gestureRecognizers?.forEach { overlay.view.removeGestureRecognizer(it as UIGestureRecognizer) }
        }
        WeakReference(overlay.view)
    }

    private fun panel(): WeakReference<UIView> = autoreleasepool {
        val model = model(CoroutineScope(Dispatchers.Unconfined))
        val view = ControlsPanelView(model, 66.0, 28.0)
        model.close()
        WeakReference(view)
    }

    private fun model(scope: CoroutineScope) =
        PlayerControlsModel(ScriptedControlsPlayer(playingSnapshot()), scope, PlayerControlsStrings.Default, 1.hours, DefaultControlsSpeeds, scope)
}
