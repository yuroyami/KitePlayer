@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package io.github.yuroyami.kiteplayer.view

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaque
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCAction
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.invoke
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.readValue
import kotlinx.cinterop.reinterpret
import platform.CoreGraphics.CGRectZero
import platform.Foundation.NSSelectorFromString
import platform.UIKit.UIButton
import platform.UIKit.UIContextMenuConfiguration
import platform.UIKit.UIContextMenuInteraction
import platform.darwin.NSObject
import platform.objc.class_getInstanceMethod
import platform.objc.method_getImplementation

/**
 * A button whose menu is known to open and close: [onMenu] hears true and false (#1374).
 *
 * UIKit tells a button that through two methods that the header of UIControl does not declare, so
 * Kotlin has no member to override and none to call on the superclass. They are given to the class by
 * their selectors here, and each one passes the call on to the button's own implementation.
 */
internal class MenuButton(private val onMenu: (open: Boolean) -> Unit) : UIButton(frame = CGRectZero.readValue()) {

    @ObjCAction
    fun contextMenuInteraction(
        interaction: UIContextMenuInteraction,
        willDisplayMenuForConfiguration: UIContextMenuConfiguration,
        animator: NSObject?,
    ) {
        passOn("contextMenuInteraction:willDisplayMenuForConfiguration:animator:", interaction, willDisplayMenuForConfiguration, animator)
        onMenu(true)
    }

    @ObjCAction
    fun contextMenuInteraction(
        interaction: UIContextMenuInteraction,
        willEndForConfiguration: UIContextMenuConfiguration,
        animator: NSObject?,
    ) {
        passOn("contextMenuInteraction:willEndForConfiguration:animator:", interaction, willEndForConfiguration, animator)
        onMenu(false)
    }

    private fun passOn(name: String, interaction: Any?, configuration: Any?, animator: Any?) {
        val selector = NSSelectorFromString(name)
        val own = method_getImplementation(class_getInstanceMethod(UIButton.`class`(), selector) ?: return) ?: return
        fun pointer(value: Any?): COpaquePointer? = value?.let { interpretCPointer<COpaque>(it.objcPtr()) }
        own.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, COpaquePointer?, COpaquePointer?, COpaquePointer?) -> Unit>>()
            .invoke(pointer(this), selector, pointer(interaction), pointer(configuration), pointer(animator))
    }
}
