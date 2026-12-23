@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package io.github.yuroyami.kiteplayer.view

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaque
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.interpretObjCPointerOrNull
import kotlinx.cinterop.invoke
import kotlinx.cinterop.objcPtr
import kotlinx.cinterop.readValue
import kotlinx.cinterop.reinterpret
import platform.CoreGraphics.CGPoint
import platform.CoreGraphics.CGRectZero
import platform.Foundation.NSSelectorFromString
import platform.UIKit.UIButton
import platform.UIKit.UIContextMenuConfiguration
import platform.UIKit.UIContextMenuInteraction
import platform.UIKit.UIContextMenuInteractionAnimatingProtocol
import platform.UIKit.UIContextMenuInteractionDelegateProtocol
import platform.objc.class_getInstanceMethod
import platform.objc.method_getImplementation

/**
 * A button whose menu is known to open and close: [onMenu] hears true and false (#1374).
 *
 * UIKit tells a button that through two methods that the header of UIControl does not declare, so
 * Kotlin has none to call on the superclass. The delegate protocol declares both, and each one here
 * passes the call on to the button's own implementation.
 */
internal class MenuButton(private val onMenu: (open: Boolean) -> Unit) : UIButton(frame = CGRectZero.readValue()),
    UIContextMenuInteractionDelegateProtocol {

    @ObjCSignatureOverride
    override fun contextMenuInteraction(
        interaction: UIContextMenuInteraction,
        willDisplayMenuForConfiguration: UIContextMenuConfiguration,
        animator: UIContextMenuInteractionAnimatingProtocol?,
    ) {
        passOn("contextMenuInteraction:willDisplayMenuForConfiguration:animator:", interaction, willDisplayMenuForConfiguration, animator)
        onMenu(true)
    }

    @ObjCSignatureOverride
    override fun contextMenuInteraction(
        interaction: UIContextMenuInteraction,
        willEndForConfiguration: UIContextMenuConfiguration,
        animator: UIContextMenuInteractionAnimatingProtocol?,
    ) {
        passOn("contextMenuInteraction:willEndForConfiguration:animator:", interaction, willEndForConfiguration, animator)
        onMenu(false)
    }

    /** The button's own menu, which UIControl gives through the same protocol. */
    override fun contextMenuInteraction(
        interaction: UIContextMenuInteraction,
        configurationForMenuAtLocation: CValue<CGPoint>,
    ): UIContextMenuConfiguration? {
        val (selector, own) = ownMethod("contextMenuInteraction:configurationForMenuAtLocation:") ?: return null
        val made = own.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, COpaquePointer?, CValue<CGPoint>) -> COpaquePointer?>>()
            .invoke(pointer(this), selector, pointer(interaction), configurationForMenuAtLocation)
        return made?.let { interpretObjCPointerOrNull<UIContextMenuConfiguration>(it.rawValue) }
    }

    private fun passOn(name: String, interaction: Any?, configuration: Any?, animator: Any?) {
        val (selector, own) = ownMethod(name) ?: return
        own.reinterpret<CFunction<(COpaquePointer?, COpaquePointer?, COpaquePointer?, COpaquePointer?, COpaquePointer?) -> Unit>>()
            .invoke(pointer(this), selector, pointer(interaction), pointer(configuration), pointer(animator))
    }

    /** The selector [name] and UIButton's own implementation of it, or null when it has none. */
    private fun ownMethod(name: String): Pair<COpaquePointer?, CPointer<*>>? {
        val selector = NSSelectorFromString(name)
        val method = class_getInstanceMethod(UIButton.`class`(), selector) ?: return null
        return method_getImplementation(method)?.let { selector to it }
    }

    private fun pointer(value: Any?): COpaquePointer? = value?.let { interpretCPointer<COpaque>(it.objcPtr()) }
}
