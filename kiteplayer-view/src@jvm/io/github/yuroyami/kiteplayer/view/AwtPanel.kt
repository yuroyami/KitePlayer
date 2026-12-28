@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Rectangle
import java.awt.event.KeyEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JScrollPane
import javax.swing.JSlider
import javax.swing.KeyStroke
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities

/**
 * The rows of the open panel of [model] as Swing controls, which the keyboard and a screen reader know (#1744). It
 * follows [show], and changes only what differs, so a slider under the pointer stays the same one.
 */
internal class AwtPanel(private val model: PlayerControlsModel) : JPanel(BorderLayout()) {
    private val list = Rows()
    private val example = JLabel("", SwingConstants.CENTER)
    private val exampleBox = JPanel(GridBagLayout())
    private var shown: List<PlayerControlsRow> = emptyList()

    /** True while [show] writes values, which are not the viewer's. */
    private var writes = false
    private val title = JLabel()
    private val close = JButton()

    /** The control of each row and the label of a slider's value, by the key of the row. */
    val controls: MutableMap<String, JComponent> = LinkedHashMap()
    private val values = mutableMapOf<String, JLabel>()

    init {
        close.addActionListener { model.closePanel() }
        example.isOpaque = false
        example.foreground = Color.WHITE
        exampleBox.background = Color(0x5F6368)
        exampleBox.preferredSize = Dimension(WIDTH, 72)
        exampleBox.add(example)
        val top = JPanel(BorderLayout()).apply {
            border = BorderFactory.createEmptyBorder(6, 12, 6, 6)
            add(title, BorderLayout.CENTER)
            add(close, BorderLayout.LINE_END)
        }
        add(JPanel(BorderLayout()).apply { add(top, BorderLayout.PAGE_START); add(exampleBox, BorderLayout.CENTER) }, BorderLayout.PAGE_START)
        add(JScrollPane(list, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER).apply { border = null }, BorderLayout.CENTER)
        getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), CLOSE)
        actionMap.put(CLOSE, object : AbstractAction() {
            override fun actionPerformed(event: java.awt.event.ActionEvent) = model.closePanel()
        })
    }

    fun show(now: PlayerControlsSnapshot) {
        val panel = now.panel ?: return
        title.text = panel.title(model.strings)
        close.text = model.strings.close
        val line = now.rows.firstOrNull { it.kind == PlayerControlsRowKind.Example }
        exampleBox.isVisible = line != null
        val rows = now.rows.filter { it.kind != PlayerControlsRowKind.Example }
        line?.let {
            example.text = it.label
            example.font = title.font.deriveFont(title.font.size2D * it.textScale)
            example.isOpaque = it.backgroundColor != 0
            example.background = Color(it.backgroundColor, true)
            exampleBox.repaint()
        }
        if (rows.map { it.key } != shown.map { it.key }) build(rows)
        shown = rows
        writes = true
        for (row in rows) write(row)
        writes = false
    }

    private fun build(rows: List<PlayerControlsRow>) {
        list.removeAll()
        controls.clear()
        values.clear()
        val at = GridBagConstraints().apply { gridy = 0; weightx = 1.0; fill = GridBagConstraints.HORIZONTAL; anchor = GridBagConstraints.LINE_START }
        fun add(part: Component) {
            list.add(part, at)
            at.gridy++
        }
        for (row in rows) {
            val control: JComponent = when (row.kind) {
                PlayerControlsRowKind.Switch -> JCheckBox().apply { addActionListener { press(row.key) } }
                PlayerControlsRowKind.Choice -> JRadioButton().apply { addActionListener { press(row.key) } }
                PlayerControlsRowKind.Button -> JButton().apply { addActionListener { press(row.key) } }
                PlayerControlsRowKind.Slider -> JSlider(0, row.lastStep, row.step).apply {
                    addChangeListener { if (!writes) this@AwtPanel.model.setRow(row.key, value) }
                }
                PlayerControlsRowKind.Graph -> Graph()
                PlayerControlsRowKind.Text, PlayerControlsRowKind.Heading, PlayerControlsRowKind.Example -> JLabel().apply { border = BorderFactory.createEmptyBorder(8, 4, 4, 4) }
            }
            if (row.kind == PlayerControlsRowKind.Slider || row.kind == PlayerControlsRowKind.Graph) {
                val value = JLabel()
                values[row.key] = value
                add(JPanel(BorderLayout()).apply {
                    border = BorderFactory.createEmptyBorder(6, 4, 0, 4)
                    add(JLabel(row.label).apply { labelFor = control }, BorderLayout.CENTER)
                    add(value, BorderLayout.LINE_END)
                })
            }
            controls[row.key] = control
            add(control)
        }
        list.revalidate()
        list.repaint()
    }

    private fun press(key: String) {
        model.pressRow(key)
        // A button of Swing has turned itself, and a player that refuses leaves it as it was.
        show(model.state.value)
    }

    private fun write(row: PlayerControlsRow) {
        when (val control = controls[row.key]) {
            is JCheckBox -> { control.text = row.label; control.isSelected = row.isOn }
            is JRadioButton -> { control.text = row.label; control.isSelected = row.isOn }
            is JButton -> control.text = row.label
            is JLabel -> control.text = if (row.value.isEmpty()) row.label else "${row.label}: ${row.value}"
            is Graph -> {
                control.points = row.points
                control.accessibleContext.accessibleName = "${row.label}: ${row.value}"
                values[row.key]?.text = row.value
                control.repaint()
            }
            is JSlider -> {
                if (control.maximum != row.lastStep) control.maximum = row.lastStep
                if (control.value != row.step) control.value = row.step
                control.accessibleContext.accessibleName = row.label
                control.accessibleContext.accessibleDescription = row.value
                values[row.key]?.text = row.value
            }
        }
    }

    /** The last minute, with now at the right edge. */
    private class Graph : JPanel() {
        var points: List<Float> = emptyList()

        init {
            isOpaque = false
            preferredSize = Dimension(WIDTH - 40, 40)
        }

        override fun paintComponent(graphics: Graphics) {
            super.paintComponent(graphics)
            graphics.color = foreground
            graphics.drawLine(0, height - 1, width, height - 1)
            val from = 60 - (points.size - 1)
            fun x(point: Int) = (from + point) * width / 60
            fun y(point: Int) = ((height - 2) * (1 - points[point])).toInt()
            for (index in 1 until points.size) graphics.drawLine(x(index - 1), y(index - 1), x(index), y(index))
        }
    }

    /** As wide as the panel, so only the height scrolls. */
    private class Rows : JPanel(GridBagLayout()), Scrollable {
        init {
            border = BorderFactory.createEmptyBorder(0, 8, 8, 8)
        }

        override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
        override fun getScrollableUnitIncrement(visible: Rectangle, orientation: Int, direction: Int): Int = 16
        override fun getScrollableBlockIncrement(visible: Rectangle, orientation: Int, direction: Int): Int = visible.height
        override fun getScrollableTracksViewportWidth(): Boolean = true
        override fun getScrollableTracksViewportHeight(): Boolean = false
    }

    private companion object {
        const val CLOSE = "close"
        const val WIDTH = 320
    }
}

/**
 * The window of an [AwtPanel] over [view]. A window, because nothing that Swing draws in the window of the player shows
 * above a native canvas. A click outside it closes the panel, as it closes a menu.
 */
internal class AwtPanelWindow(private val view: Component, private val model: PlayerControlsModel) {
    private val panel = AwtPanel(model)
    private val window = JDialog(SwingUtilities.getWindowAncestor(view)).apply {
        isUndecorated = true
        contentPane = panel
        addWindowFocusListener(object : WindowAdapter() {
            override fun windowLostFocus(event: WindowEvent) = model.closePanel()
        })
    }

    fun show(now: PlayerControlsSnapshot) {
        panel.show(now)
        if (window.isVisible) return
        val wanted = panel.preferredSize
        val width = wanted.width.coerceIn(320, 420).coerceAtMost(view.width.coerceAtLeast(320))
        val height = wanted.height.coerceAtMost((view.height * 0.8).toInt().coerceAtLeast(200))
        window.setSize(width, height)
        val at = view.locationOnScreen
        window.setLocation(at.x + view.width - width - 8, at.y + (view.height - height - 80).coerceAtLeast(8))
        window.isVisible = true
        panel.controls.values.firstOrNull { it.isFocusable && it !is JLabel }?.requestFocusInWindow()
    }

    fun close() = window.dispose()
}
