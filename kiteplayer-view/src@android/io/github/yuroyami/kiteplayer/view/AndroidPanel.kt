@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * The rows of the open panel of [model] over the picture (#1744), made of the controls of the platform, which a D-pad
 * and TalkBack know. A row keeps its view while its value changes, so a slider under a finger stays the same one.
 */
@SuppressLint("ViewConstructor")
internal class ControlsPanel(context: Context, private val model: PlayerControlsModel) :
    LinearLayout(ContextThemeWrapper(context, android.R.style.Theme_Material)) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Int = (value * density).roundToInt()

    private val title = text(14f)
    private val close = Button(getContext(), null, android.R.attr.borderlessButtonStyle).apply {
        setTextColor(Color.WHITE)
        isAllCaps = false
        setOnClickListener { model.closePanel() }
    }
    private val example = text(TEXT_SP).apply {
        maxLines = 1
        setPadding(dp(4f), 0, dp(4f), 0)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val exampleBox = LinearLayout(getContext()).apply {
        gravity = Gravity.CENTER
        setBackgroundColor(EXAMPLE_COLOR)
        addView(example)
    }
    private val list = LinearLayout(getContext()).apply {
        orientation = VERTICAL
        setPadding(dp(12f), 0, dp(12f), dp(8f))
    }
    private val lines = LinkedHashMap<String, Line>()

    /** True while [show] writes values, which are not the viewer's. */
    private var writes = false

    /** The views of one row. */
    private class Line(val row: PlayerControlsRow, val view: View, val control: View, val value: TextView?)

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            setColor(PANEL_COLOR)
            cornerRadius = dp(12f).toFloat()
        }
        clipToOutline = true
        // A tap between two rows does not reach the picture.
        isClickable = true
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
        val top = LinearLayout(getContext()).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), 0, 0, 0)
            addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(close, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48f)))
        }
        addView(top, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(exampleBox, LayoutParams(LayoutParams.MATCH_PARENT, dp(72f)))
        addView(ScrollView(getContext()).apply { addView(list) }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun show(now: PlayerControlsSnapshot) {
        val panel = now.panel
        val opens = panel != null && visibility != VISIBLE
        visibility = if (panel != null) VISIBLE else GONE
        if (panel == null) return
        title.text = panel.title(model.strings)
        close.text = model.strings.close
        val line = now.rows.firstOrNull { it.kind == PlayerControlsRowKind.Example }
        exampleBox.visibility = if (line != null) VISIBLE else GONE
        line?.let {
            example.text = it.label
            example.setTextSize(TypedValue.COMPLEX_UNIT_SP, TEXT_SP * it.textScale)
            example.setBackgroundColor(it.backgroundColor)
        }
        val rows = now.rows.filter { it.kind != PlayerControlsRowKind.Example }
        if (rows.map { it.key } != lines.keys.toList()) {
            list.removeAllViews()
            lines.clear()
            for (row in rows) lines[row.key] = line(row).also { list.addView(it.view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)) }
        }
        writes = true
        for (row in rows) lines[row.key]?.let { write(it, row) }
        writes = false
        if (opens) lines.values.firstOrNull { it.control.isFocusable }?.control?.requestFocus()
    }

    private fun line(row: PlayerControlsRow): Line {
        val key = row.key
        return when (row.kind) {
            PlayerControlsRowKind.Switch -> CheckBox(context).pressed(row)
            PlayerControlsRowKind.Choice -> RadioButton(context).pressed(row)
            PlayerControlsRowKind.Button -> Button(context).pressed(row)
            PlayerControlsRowKind.Heading, PlayerControlsRowKind.Example -> text(14f).let {
                it.setPadding(0, dp(12f), 0, dp(4f))
                Line(row, it, it, null)
            }
            PlayerControlsRowKind.Text -> text(14f).let {
                it.setPadding(0, dp(4f), 0, dp(4f))
                Line(row, it, it, null)
            }
            PlayerControlsRowKind.Graph -> {
                val name = text(14f)
                val graph = PanelGraph(context)
                val whole = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(0, dp(4f), 0, dp(4f))
                    addView(name)
                    addView(graph, LayoutParams(LayoutParams.MATCH_PARENT, dp(40f)))
                    // The focus stops here, so a D-pad can scroll to the last row.
                    isFocusable = true
                    setOnFocusChangeListener { view, focused -> view.setBackgroundColor(if (focused) 0x3DFFFFFF else Color.TRANSPARENT) }
                }
                Line(row, whole, graph, name)
            }
            PlayerControlsRowKind.Slider -> {
                val value = text(14f)
                val bar = SeekBar(context).apply {
                    max = row.lastStep
                    keyProgressIncrement = 1
                    minimumHeight = dp(48f)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar, step: Int, fromUser: Boolean) {
                            if (!writes) model.setRow(key, step)
                        }

                        override fun onStartTrackingTouch(bar: SeekBar) = Unit
                        override fun onStopTrackingTouch(bar: SeekBar) = Unit
                    })
                }
                val names = LinearLayout(context).apply {
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    addView(text(TEXT_SP).apply { text = row.label }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    addView(value)
                }
                val moves = LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    layoutDirection = LAYOUT_DIRECTION_LTR
                    addView(mark("\u2212") { model.moveRow(key, -1) }, LayoutParams(dp(48f), dp(48f)))
                    addView(bar, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                    addView(mark("+") { model.moveRow(key, 1) }, LayoutParams(dp(48f), dp(48f)))
                }
                val whole = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(0, dp(8f), 0, 0)
                    addView(names, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                    addView(moves, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                }
                Line(row, whole, bar, value)
            }
        }
    }

    private fun TextView.pressed(row: PlayerControlsRow): Line {
        setTextColor(Color.WHITE)
        isAllCaps = false
        minHeight = dp(48f)
        setOnClickListener {
            model.pressRow(row.key)
            // The box has turned itself, and a player that refuses leaves it as it was.
            show(model.state.value)
        }
        return Line(row, this, this, null)
    }

    private fun write(line: Line, row: PlayerControlsRow) {
        val control = line.control
        when (control) {
            is CompoundButton -> {
                control.text = row.label
                if (control.isChecked != row.isOn) control.isChecked = row.isOn
            }
            is SeekBar -> {
                if (control.max != row.lastStep) control.max = row.lastStep
                if (control.progress != row.step) control.progress = row.step
                val said = "${row.label}, ${row.value}"
                if (control.contentDescription != said) control.contentDescription = said
                line.value?.text = row.value
            }
            is PanelGraph -> {
                control.points = row.points
                line.value?.text = "${row.label}: ${row.value}"
                control.invalidate()
            }
            is TextView -> control.text = if (row.value.isEmpty()) row.label else "${row.label}: ${row.value}"
        }
    }

    /** A step for a finger. A D-pad and TalkBack move the slider itself. */
    private fun mark(sign: String, onPress: () -> Unit): TextView = text(22f).apply {
        text = sign
        gravity = Gravity.CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setOnClickListener { onPress() }
        isFocusable = false
    }

    private fun text(size: Float): TextView = TextView(getContext()).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
    }

    private companion object {
        const val TEXT_SP = 15f
        const val PANEL_COLOR = 0xF0202124.toInt()
        const val EXAMPLE_COLOR = 0xFF5F6368.toInt()
    }
}

/** The last minute, with now at the right edge. The text above it says the value. */
private class PanelGraph(context: Context) : View(context) {
    var points: List<Float> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeWidth = 2 * resources.displayMetrics.density
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        val from = 60 - (points.size - 1)
        fun x(point: Int) = (from + point) * width / 60f
        fun y(point: Int) = paint.strokeWidth + (height - 2 * paint.strokeWidth) * (1 - points[point])
        for (index in 1 until points.size) canvas.drawLine(x(index - 1), y(index - 1), x(index), y(index), paint)
    }
}
