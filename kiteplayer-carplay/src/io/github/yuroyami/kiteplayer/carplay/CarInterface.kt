package io.github.yuroyami.kiteplayer.carplay

import kotlinx.cinterop.useContents
import platform.CarPlay.CPAlertAction
import platform.CarPlay.CPAlertActionStyleCancel
import platform.CarPlay.CPAlertTemplate
import platform.CarPlay.CPInterfaceController
import platform.CarPlay.CPInterfaceControllerDelegateProtocol
import platform.CarPlay.CPListItem
import platform.CarPlay.CPListItemAccessoryTypeDisclosureIndicator
import platform.CarPlay.CPListSection
import platform.CarPlay.CPListTemplate
import platform.CarPlay.CPNowPlayingTemplate
import platform.CarPlay.CPTabBarTemplate
import platform.CarPlay.CPTemplate
import platform.UIKit.UIImage
import platform.darwin.NSObject

/** What [KitePlayerCarPlay] asks of the car screen. A test gives a fake; the app's car gives [UIKitCarHost]. */
internal interface CarHost {
    /** The most rows of one list, read again for each list because a car can lower it while driving. */
    val maxItems: Int

    /** The most sections of one list. */
    val maxSections: Int

    /** The most tabs. */
    val maxTabs: Int

    /** About how many pixels a side of a row's picture takes. */
    val artworkSidePx: Int?

    /** Shows [screen] as the root, under [key]. Tabs carry their own keys. */
    fun setRoot(key: String, screen: CarScreen)

    /** Pushes [screen] under [key] on top of the stack. */
    fun push(key: String, screen: CarScreen)

    /** Shows [screen] in the list [key] that is already shown. */
    fun update(key: String, screen: CarScreen)

    /** Pushes the system's Now Playing screen. */
    fun showNowPlaying()

    /** Shows [message] in an alert with one button. */
    fun alert(message: String)

    /** Lets go of the car screen. */
    fun close()
}

/** What the car screen tells [KitePlayerCarPlay]. Main thread. */
internal interface CarEvents {
    /** The driver tapped [row] in the list [key]. Call [done] once the tap is answered. */
    fun rowTapped(key: String, row: CarRow, done: () -> Unit)

    /** The pushed list [key] left the stack. */
    fun popped(key: String)
}

/** [CarHost] over CarPlay's interface controller. Main thread only. */
internal class UIKitCarHost(
    private val controller: CPInterfaceController,
    private val labels: CarPlayLabels,
    private val events: CarEvents,
) : CarHost {
    /** Every list shown under a key: the root, the tabs and the pushed lists. */
    private val lists = mutableMapOf<String, CPListTemplate>()

    /** The lists this host pushed, which can leave the stack. A tab never does. */
    private val pushed = mutableMapOf<String, CPListTemplate>()

    // The controller holds its delegate weakly, so this host keeps it.
    private val delegate = CarDelegate { template -> disappeared(template) }

    init {
        controller.delegate = delegate
    }

    override val maxItems: Int get() = CPListTemplate.maximumItemCount.toInt()
    override val maxSections: Int get() = CPListTemplate.maximumSectionCount.toInt()
    override val maxTabs: Int get() = CPTabBarTemplate.maximumTabCount.toInt()

    override val artworkSidePx: Int?
        get() {
            val points = CPListItem.maximumImageSize.useContents { width }
            val side = (points * controller.carTraitCollection.displayScale).toInt()
            return side.takeIf { it >= 1 }
        }

    override fun setRoot(key: String, screen: CarScreen) {
        val root = controller.rootTemplate
        if (screen is CarScreen.Tabs && root is CPTabBarTemplate) {
            lists.keys.retainAll(pushed.keys)
            root.updateTemplates(tabs(screen))
            return
        }
        lists.clear()
        pushed.clear()
        val template = if (screen is CarScreen.Tabs) CPTabBarTemplate(tabs(screen)) else list(key, screen)
        controller.setRootTemplate(template, animated = true, completion = null)
    }

    override fun push(key: String, screen: CarScreen) {
        val template = list(key, screen)
        pushed[key] = template
        controller.pushTemplate(template, animated = true, completion = null)
    }

    override fun update(key: String, screen: CarScreen) {
        val template = lists[key] ?: return
        fill(template, key, screen)
    }

    override fun showNowPlaying() {
        val nowPlaying = CPNowPlayingTemplate.sharedTemplate
        if (controller.topTemplate === nowPlaying) return
        controller.pushTemplate(nowPlaying, animated = true, completion = null)
    }

    override fun alert(message: String) {
        val dismiss = CPAlertAction(labels.dismiss, CPAlertActionStyleCancel) { _ ->
            controller.dismissTemplateAnimated(true, completion = null)
        }
        controller.presentTemplate(CPAlertTemplate(listOf(message), listOf(dismiss)), animated = true, completion = null)
    }

    override fun close() {
        if (controller.delegate === delegate) controller.delegate = null
        lists.clear()
        pushed.clear()
    }

    private fun tabs(screen: CarScreen.Tabs): List<CPTemplate> = screen.tabs.map { tab ->
        list(tab.key, tab.screen).apply {
            tabTitle = tab.node.title
            tabImage = carImage(tab.node.artworkUri) ?: UIImage.systemImageNamed(TAB_SYMBOL)
        }
    }

    private fun list(key: String, screen: CarScreen): CPListTemplate {
        val title = when (screen) {
            is CarScreen.Rows -> screen.title
            is CarScreen.Message -> screen.title
            is CarScreen.Tabs -> null
        }
        val template = CPListTemplate(title, emptyList<CPListSection>())
        fill(template, key, screen)
        lists[key] = template
        return template
    }

    private fun fill(template: CPListTemplate, key: String, screen: CarScreen) {
        when (screen) {
            is CarScreen.Rows -> {
                template.emptyViewTitleVariants = listOf(labels.empty)
                template.emptyViewSubtitleVariants = emptyList<String>()
                template.updateSections(screen.sections.map { section(key, it) })
            }
            is CarScreen.Message -> {
                template.emptyViewTitleVariants = listOf(screen.text)
                template.emptyViewSubtitleVariants = listOfNotNull(screen.detail)
                template.updateSections(emptyList<CPListSection>())
            }
            is CarScreen.Tabs -> Unit
        }
    }

    private fun section(key: String, section: CarSection): CPListSection =
        CPListSection(section.rows.map { item(key, it) }, section.title, null)

    private fun item(key: String, row: CarRow): CPListItem {
        val node = row.node
        val subtitle = if (row.kind == CarRowKind.PlayAll) null else node.subtitle
        val item = CPListItem(row.title, subtitle, carImage(node.artworkUri))
        if (row.kind == CarRowKind.Folder) item.accessoryType = CPListItemAccessoryTypeDisclosureIndicator
        item.explicitContent = node.explicit && row.kind != CarRowKind.PlayAll
        node.progress?.takeIf { row.kind == CarRowKind.Play }?.let { item.playbackProgress = it }
        item.setEnabled(row.enabled)
        item.setHandler { _, completion -> events.rowTapped(key, row) { completion?.invoke() } }
        return item
    }

    /** A pushed list that left the stack was popped; a push on top of it disappears it too. */
    private fun disappeared(template: CPTemplate) {
        val key = pushed.entries.firstOrNull { it.value === template }?.key ?: return
        if (controller.templates.any { it === template }) return
        pushed.remove(key)
        lists.remove(key)
        events.popped(key)
    }
}

/** The interface controller's delegate. It only reports a template that disappeared. */
internal class CarDelegate(private val onDisappear: (CPTemplate) -> Unit) : NSObject(), CPInterfaceControllerDelegateProtocol {
    override fun templateDidDisappear(aTemplate: CPTemplate, animated: Boolean) {
        onDisappear(aTemplate)
    }
}

/** The system symbol of a tab whose folder has no picture. */
private const val TAB_SYMBOL = "music.note.list"
