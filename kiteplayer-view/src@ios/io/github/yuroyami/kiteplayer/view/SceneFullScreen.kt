@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.github.yuroyami.kiteplayer.view

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.useContents
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIApplication
import platform.UIKit.UIColor
import platform.UIKit.UIInterfaceOrientation
import platform.UIKit.UIInterfaceOrientationLandscapeLeft
import platform.UIKit.UIInterfaceOrientationLandscapeRight
import platform.UIKit.UIInterfaceOrientationMask
import platform.UIKit.UIInterfaceOrientationMaskLandscape
import platform.UIKit.UIInterfaceOrientationMaskLandscapeLeft
import platform.UIKit.UIInterfaceOrientationMaskLandscapeRight
import platform.UIKit.UIInterfaceOrientationMaskPortrait
import platform.UIKit.UIInterfaceOrientationMaskPortraitUpsideDown
import platform.UIKit.UIInterfaceOrientationPortraitUpsideDown
import platform.UIKit.UISceneActivationStateForegroundActive
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowLevelNormal
import platform.UIKit.UIWindowScene
import platform.UIKit.UIWindowSceneGeometryPreferencesIOS
import platform.UIKit.setNeedsUpdateOfHomeIndicatorAutoHidden
import platform.UIKit.setNeedsUpdateOfSupportedInterfaceOrientations
import platform.objc.class_addMethod
import platform.objc.object_getClass
import platform.objc.sel_registerName

/**
 * Full screen for a window scene of an iPhone or an iPad: the screen turns for the film, and the status bar and the
 * home indicator hide (#1700).
 *
 * The screen turns from iOS 16 on, and only to an orientation in the app's `UISupportedInterfaceOrientations`. An iPad
 * that shares its screen with another app does not turn.
 *
 * The bars hide through a clear window of the helper's own, which passes every touch on. An app with a view controller of
 * its own can hide them there as well: let `prefersStatusBarHidden` and `prefersHomeIndicatorAutoHidden` answer
 * [isFullScreen], and the controller is asked again at each change.
 *
 * @param scene the scene, or null for the one that is in use when full screen is entered.
 */
public class SceneFullScreen(private val scene: UIWindowScene? = null) : KitePlayerFullScreen() {

    private var shown: UIWindowScene? = null
    private var bars: UIWindow? = null
    private var before: UIInterfaceOrientationMask? = null

    override fun show(turn: FullScreenTurn) {
        val scene = scene ?: sceneInUse() ?: return
        shown = scene
        val held = maskOf(scene.interfaceOrientation)
        val wanted = when (turn) {
            FullScreenTurn.Landscape -> UIInterfaceOrientationMaskLandscape
            FullScreenTurn.Portrait -> UIInterfaceOrientationMaskPortrait
            FullScreenTurn.AsHeld -> null
        }
        bars = UIWindow(windowScene = scene).apply {
            rootViewController = BarsController().apply { hideHomeIndicator() }
            windowLevel = UIWindowLevelNormal + 1.0
            backgroundColor = UIColor.clearColor
            userInteractionEnabled = false
            hidden = false
        }
        changed(true)
        askAgain(scene)
        if (wanted != null && held and wanted != held) {
            before = held
            turnTo(scene, wanted)
        }
    }

    override fun restore() {
        val scene = shown
        shown = null
        bars?.hidden = true
        bars?.rootViewController = null
        bars = null
        changed(false)
        if (scene == null) return
        askAgain(scene)
        before?.let { turnTo(scene, it) }
        before = null
    }

    private fun sceneInUse(): UIWindowScene? {
        val scenes = UIApplication.sharedApplication.connectedScenes.mapNotNull { it as? UIWindowScene }
        return scenes.firstOrNull { it.activationState == UISceneActivationStateForegroundActive } ?: scenes.firstOrNull()
    }

    /** Lets the application's own controllers answer again for the bars and the orientation. */
    private fun askAgain(scene: UIWindowScene) {
        for (window in scene.windows) {
            val controller = (window as? UIWindow)?.rootViewController ?: continue
            controller.setNeedsStatusBarAppearanceUpdate()
            controller.setNeedsUpdateOfHomeIndicatorAutoHidden()
            if (isSixteen) controller.setNeedsUpdateOfSupportedInterfaceOrientations()
        }
    }

    private fun turnTo(scene: UIWindowScene, mask: UIInterfaceOrientationMask) {
        if (!isSixteen) return
        // A refusal leaves the screen as it is held, which is no failure of full screen.
        scene.requestGeometryUpdateWithPreferences(UIWindowSceneGeometryPreferencesIOS(interfaceOrientations = mask), errorHandler = null)
    }

    private val isSixteen: Boolean get() = NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion } >= 16
}

private fun maskOf(orientation: UIInterfaceOrientation): UIInterfaceOrientationMask = when (orientation) {
    UIInterfaceOrientationLandscapeLeft -> UIInterfaceOrientationMaskLandscapeLeft
    UIInterfaceOrientationLandscapeRight -> UIInterfaceOrientationMaskLandscapeRight
    UIInterfaceOrientationPortraitUpsideDown -> UIInterfaceOrientationMaskPortraitUpsideDown
    else -> UIInterfaceOrientationMaskPortrait
}

/** Shows nothing and hides the bars. */
private class BarsController : UIViewController(nibName = null, bundle = null) {
    override fun prefersStatusBarHidden(): Boolean = true

    /**
     * Answers yes to `prefersHomeIndicatorAutoHidden`. That method sits in an Objective-C category, which a Kotlin class
     * cannot override, so it goes to the class at run time. A second call finds it there and changes nothing.
     */
    fun hideHomeIndicator() {
        val yes = staticCFunction { _: COpaquePointer?, _: COpaquePointer? -> true }
        class_addMethod(object_getClass(this), sel_registerName("prefersHomeIndicatorAutoHidden"), yes.reinterpret(), "B@:")
    }
}
