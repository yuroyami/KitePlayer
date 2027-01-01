@file:OptIn(ExperimentalForeignApi::class, io.github.yuroyami.kiteplayer.KitePlayerInternalApi::class)

package io.github.yuroyami.kiteplayer.view

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGRectZero
import platform.CoreGraphics.CGSizeMake
import platform.QuartzCore.CAShapeLayer
import platform.UIKit.NSTextAlignmentCenter
import platform.UIKit.NSTextAlignmentRight
import platform.UIKit.UIAccessibilityTraitHeader
import platform.UIKit.UIAction
import platform.UIKit.UIBezierPath
import platform.UIKit.UIButton
import platform.UIKit.UIButtonTypeSystem
import platform.UIKit.UIColor
import platform.UIKit.UIControlContentHorizontalAlignmentLeft
import platform.UIKit.UIControlEventPrimaryActionTriggered
import platform.UIKit.UIControlStateFocused
import platform.UIKit.UIControlStateNormal
import platform.UIKit.UIFont
import platform.UIKit.UIImage
import platform.UIKit.UILabel
import platform.UIKit.UIProgressView
import platform.UIKit.UIProgressViewStyle
import platform.UIKit.UIScrollView
import platform.UIKit.UIView
import platform.UIKit.setAccessibilityLabel
import platform.UIKit.setAccessibilityTraits
import platform.UIKit.setAccessibilityValue
import platform.UIKit.setIsAccessibilityElement

/** Something that a finger drags for a row of a panel. tvOS has none, so only iOS gives one. */
internal interface PanelSlider {
    val view: UIView
    fun show(row: PlayerControlsRow)
}

/**
 * The rows of the open panel (#1744). [size] is the height of a row and [textSize] that of its text. A value moves with a
 * button for one step less and one for more, and with what [sliderFor] makes between them. No block holds this view, as
 * [controlsMenu] says (#1370), and a row keeps its views while its value changes.
 */
internal class ControlsPanelView(
    private val model: PlayerControlsModel,
    private val size: Double,
    private val textSize: Double,
    private val sliderFor: (PlayerControlsModel, PlayerControlsRow) -> PanelSlider? = { _, _ -> null },
) : UIView(frame = CGRectZero.readValue()) {
    private class Line(
        val kind: PlayerControlsRowKind,
        val name: UILabel?,
        val value: UILabel?,
        val press: UIButton?,
        val less: UIButton?,
        val more: UIButton?,
        val slider: PanelSlider?,
        val progress: UIProgressView?,
        val graph: PanelGraph? = null,
    ) {
        val views: List<UIView> get() = listOfNotNull(name, value, press, less, more, slider?.view, progress, graph)
    }

    private val title = label()
    private val close = panelButton(model, textSize) { it.closePanel() }
    private val example = label().apply { textAlignment = NSTextAlignmentCenter }
    private val exampleBox = UIView(frame = CGRectZero.readValue()).apply { backgroundColor = argb(0xFF5F6368.toInt()) }
    private val scroll = UIScrollView(frame = CGRectZero.readValue())
    private val lines = LinkedHashMap<String, Line>()

    init {
        backgroundColor = argb(0xF0202124.toInt())
        layer.cornerRadius = 12.0
        clipsToBounds = true
        hidden = true
        title.textColor = UIColor.whiteColor.colorWithAlphaComponent(0.7)
        title.setAccessibilityTraits(UIAccessibilityTraitHeader)
        example.setIsAccessibilityElement(false)
        exampleBox.addSubview(example)
        listOf(title, close, exampleBox, scroll).forEach(::addSubview)
    }

    /** The first row that the focus goes to. */
    val firstFocus: UIView? get() = lines.values.firstNotNullOfOrNull { it.press ?: it.more }

    fun show(now: PlayerControlsSnapshot) {
        val panel = now.panel
        hidden = panel == null
        if (panel == null) return
        title.text = panel.title(model.strings)
        close.setTitle(model.strings.close, forState = UIControlStateNormal)
        val line = now.rows.firstOrNull { it.kind == PlayerControlsRowKind.Example }
        exampleBox.hidden = line == null
        line?.let {
            example.text = it.label
            example.font = UIFont.systemFontOfSize(textSize * it.textScale)
            example.backgroundColor = argb(it.backgroundColor)
        }
        val rows = now.rows.filter { it.kind != PlayerControlsRowKind.Example }
        if (rows.map { it.key } != lines.keys.toList()) {
            lines.values.forEach { old -> old.views.forEach { it.removeFromSuperview() } }
            lines.clear()
            for (row in rows) lines[row.key] = line(row).also { made -> made.views.forEach(scroll::addSubview) }
        }
        for (row in rows) lines[row.key]?.let { write(it, row) }
        setNeedsLayout()
    }

    /** How high the panel is with all its rows. */
    val wantedHeight: Double get() = size + exampleHeight + lines.values.sumOf(::heightOf) + GAP

    private val exampleHeight: Double get() = if (exampleBox.hidden) 0.0 else textSize * 5
    private fun heightOf(line: Line): Double = when (line.kind) {
        PlayerControlsRowKind.Slider, PlayerControlsRowKind.Graph -> textSize * 2 + size
        PlayerControlsRowKind.Text -> textSize * 2
        else -> size
    }

    private fun line(row: PlayerControlsRow): Line {
        val key = row.key
        return when (row.kind) {
            PlayerControlsRowKind.Heading, PlayerControlsRowKind.Example -> Line(
                row.kind, label().apply { setAccessibilityTraits(UIAccessibilityTraitHeader) }, null, null, null, null, null, null,
            )
            PlayerControlsRowKind.Text, PlayerControlsRowKind.Graph -> Line(
                row.kind, label().apply { textColor = UIColor.whiteColor.colorWithAlphaComponent(0.7) }, label().apply { textAlignment = NSTextAlignmentRight },
                null, null, null, null, null, graph = if (row.kind == PlayerControlsRowKind.Graph) PanelGraph() else null,
            )
            PlayerControlsRowKind.Slider -> {
                val slider = sliderFor(model, row)
                val less = panelButton(model, textSize * 1.4) { it.moveRow(key, -1) }.apply { setTitle("\u2212", forState = UIControlStateNormal) }
                val more = panelButton(model, textSize * 1.4) { it.moveRow(key, 1) }.apply { setTitle("+", forState = UIControlStateNormal) }
                val name = label()
                val value = label().apply { textAlignment = NSTextAlignmentRight }
                // VoiceOver reads the slider, or without one the two buttons with the name and the value of the row.
                listOfNotNull(name, value, less.takeIf { slider != null }, more.takeIf { slider != null }).forEach { it.setIsAccessibilityElement(false) }
                val progress = if (slider != null) null else
                    UIProgressView(progressViewStyle = UIProgressViewStyle.UIProgressViewStyleDefault).apply { setIsAccessibilityElement(false) }
                Line(row.kind, name, value, null, less, more, slider, progress)
            }
            else -> Line(
                row.kind, null, null,
                panelButton(model, textSize) { it.pressRow(key) }.apply { contentHorizontalAlignment = UIControlContentHorizontalAlignmentLeft },
                null, null, null, null,
            )
        }
    }

    private fun write(line: Line, row: PlayerControlsRow) {
        line.name?.text = row.label
        line.value?.text = row.value
        line.slider?.show(row)
        line.graph?.show(row.points)
        line.progress?.progress = if (row.lastStep == 0) 0f else row.step.toFloat() / row.lastStep
        line.less?.let {
            it.setAccessibilityLabel("${row.label} \u2212")
            it.setAccessibilityValue(row.value)
        }
        line.more?.let {
            it.setAccessibilityLabel("${row.label} +")
            it.setAccessibilityValue(row.value)
        }
        line.press?.let {
            it.setTitle(row.label, forState = UIControlStateNormal)
            // A button that is on says so to VoiceOver itself.
            it.selected = row.isOn
            it.setImage(if (row.isOn) UIImage.systemImageNamed("checkmark") else null, forState = UIControlStateNormal)
        }
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        val width = bounds.useContents { this.size.width }
        val height = bounds.useContents { this.size.height }
        val closeWidth = close.intrinsicContentSize.useContents { this.width } + 2 * GAP
        title.setFrame(CGRectMake(GAP, 0.0, (width - closeWidth - 2 * GAP).coerceAtLeast(0.0), size))
        close.setFrame(CGRectMake(width - closeWidth, 0.0, closeWidth, size))
        val top = size + exampleHeight
        exampleBox.setFrame(CGRectMake(0.0, size, width, exampleHeight))
        val exampleWidth = (example.intrinsicContentSize.useContents { this.width } + GAP).coerceAtMost(width)
        val lineHeight = example.intrinsicContentSize.useContents { this.height }
        example.setFrame(CGRectMake((width - exampleWidth) / 2, (exampleHeight - lineHeight) / 2, exampleWidth, lineHeight))
        scroll.setFrame(CGRectMake(0.0, top, width, (height - top).coerceAtLeast(0.0)))
        var y = 0.0
        val inner = width - 2 * GAP
        for (line in lines.values) {
            if (line.kind == PlayerControlsRowKind.Text || line.kind == PlayerControlsRowKind.Graph) {
                line.name?.setFrame(CGRectMake(GAP, y, inner * 0.4, textSize * 2))
                line.value?.setFrame(CGRectMake(GAP + inner * 0.4, y, inner * 0.6, textSize * 2))
                line.graph?.setFrame(CGRectMake(GAP, y + textSize * 2, inner, size))
            } else if (line.kind == PlayerControlsRowKind.Slider) {
                line.name?.setFrame(CGRectMake(GAP, y, inner * 0.65, textSize * 2))
                line.value?.setFrame(CGRectMake(GAP + inner * 0.65, y, inner * 0.35, textSize * 2))
                val under = y + textSize * 2
                line.less?.setFrame(CGRectMake(GAP, under, size, size))
                line.more?.setFrame(CGRectMake(width - GAP - size, under, size, size))
                val middle = inner - 2 * size - 2 * GAP
                line.slider?.view?.setFrame(CGRectMake(2 * GAP + size, under, middle, size))
                line.progress?.setFrame(CGRectMake(2 * GAP + size, under + size / 2 - 2, middle, 4.0))
            } else {
                line.views.forEach { it.setFrame(CGRectMake(GAP, y, inner, size)) }
            }
            y += heightOf(line)
        }
        scroll.setContentSize(CGSizeMake(width, y + GAP))
    }

    private fun label(): UILabel = UILabel(frame = CGRectZero.readValue()).apply {
        textColor = UIColor.whiteColor
        font = UIFont.systemFontOfSize(textSize)
        adjustsFontSizeToFitWidth = true
        minimumScaleFactor = 0.7
    }
}

private const val GAP = 12.0

/** The last minute, with now at the right edge. */
internal class PanelGraph : UIView(frame = CGRectZero.readValue()) {
    private var points: List<Float> = emptyList()
    private val line = CAShapeLayer().apply {
        fillColor = null
        strokeColor = UIColor.whiteColor.CGColor
        lineWidth = 2.0
    }

    init {
        layer.addSublayer(line)
        setIsAccessibilityElement(false)
    }

    fun show(points: List<Float>) {
        this.points = points
        setNeedsLayout()
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        val width = bounds.useContents { size.width }
        val height = bounds.useContents { size.height }
        val path = UIBezierPath()
        val from = 60 - (points.size - 1)
        points.forEachIndexed { index, value ->
            val at = CGPointMake((from + index) * width / 60, 2 + (height - 4) * (1 - value))
            if (index == 0) path.moveToPoint(at) else path.addLineToPoint(at)
        }
        line.path = path.CGPath
    }
}

private fun argb(color: Int): UIColor = UIColor(
    red = (color shr 16 and 0xFF) / 255.0, green = (color shr 8 and 0xFF) / 255.0,
    blue = (color and 0xFF) / 255.0, alpha = (color ushr 24) / 255.0,
)

private fun panelButton(model: PlayerControlsModel, textSize: Double, press: (PlayerControlsModel) -> Unit): UIButton {
    val button = UIButton.buttonWithType(UIButtonTypeSystem)
    button.setTitleColor(UIColor.whiteColor, forState = UIControlStateNormal)
    // The focus of tvOS fills the button with white.
    button.setTitleColor(UIColor.blackColor, forState = UIControlStateFocused)
    button.tintColor = UIColor.whiteColor
    button.titleLabel?.font = UIFont.systemFontOfSize(textSize)
    button.addAction(UIAction.actionWithHandler { _ -> press(model) }, forControlEvents = UIControlEventPrimaryActionTriggered)
    return button
}
