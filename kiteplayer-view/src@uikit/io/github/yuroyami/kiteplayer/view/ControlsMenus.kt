@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.view

import kotlinx.cinterop.ExperimentalForeignApi
import platform.UIKit.UIAction
import platform.UIKit.UIMenu
import platform.UIKit.UIMenuElementAttributesDisabled
import platform.UIKit.UIMenuElementState

/**
 * The menu of a button of the controls. Its actions hold [model] and never the view that shows them:
 * the view holds the button, the button holds the menu, and a circle of Kotlin and UIKit objects is
 * never freed (#1370). Every block of the controls keeps this rule.
 */
internal fun controlsMenu(model: PlayerControlsModel, menu: PlayerControlsMenu, title: String, options: List<PlayerControlsOption>): UIMenu {
    val actions = options.map { option ->
        // The option itself, not its place: the list can change while the menu is open (#1374).
        UIAction.actionWithTitle(option.label, image = null, identifier = null) { _ -> model.select(menu, option) }.apply {
            state = if (option.selected) UIMenuElementState.UIMenuElementStateOn else UIMenuElementState.UIMenuElementStateOff
        }
    }
    return UIMenu.menuWithTitle(title, children = actions)
}

/** The application's [button] as an entry of the menu for more, with a check mark while it is on (#1772). */
internal fun ownAction(model: PlayerControlsModel, button: PlayerControlsButton): UIAction =
    UIAction.actionWithTitle(button.name, image = null, identifier = null) { _ -> model.press(button) }.apply {
        state = if (button.isOn == true) UIMenuElementState.UIMenuElementStateOn else UIMenuElementState.UIMenuElementStateOff
        if (!button.isEnabled) attributes = UIMenuElementAttributesDisabled
    }
