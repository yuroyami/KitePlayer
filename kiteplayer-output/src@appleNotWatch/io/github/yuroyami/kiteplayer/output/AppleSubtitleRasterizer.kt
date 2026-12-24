@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.PictureArea
import io.github.yuroyami.kiteplayer.spi.SubtitleRasterizer
import io.github.yuroyami.kiteplayer.subtitle.CueAlignment
import io.github.yuroyami.kiteplayer.subtitle.CueStyle
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import io.github.yuroyami.kiteplayer.subtitle.StyledSpan
import io.github.yuroyami.kiteplayer.subtitle.SubtitleCue
import io.github.yuroyami.kiteplayer.subtitle.SubtitleFont
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.CoreFoundation.CFArrayGetCount
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFRetain
import platform.CoreText.CTFontCreateWithFontDescriptor
import platform.CoreText.CTFontManagerCreateFontDescriptorsFromData
import kotlinx.cinterop.reinterpret
import kotlin.concurrent.Volatile
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreGraphics.CGContextFillRect
import platform.CoreGraphics.CGContextAddRect
import platform.CoreGraphics.CGContextBeginTransparencyLayer
import platform.CoreGraphics.CGContextEndTransparencyLayer
import platform.CoreGraphics.CGContextFillPath
import platform.CoreText.CTLineGetOffsetForStringIndex
import platform.CoreText.CTLineGetStringRange
import platform.CoreText.CTLineRef
import platform.CoreText.CTParagraphStyleCreate
import platform.CoreText.CTParagraphStyleSetting
import platform.CoreText.kCTParagraphStyleAttributeName
import platform.CoreText.kCTParagraphStyleSpecifierAlignment
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.convert
import platform.CoreGraphics.CGContextRef
import platform.CoreGraphics.CGContextSetFillColorWithColor
import platform.CoreGraphics.CGFloatVar
import platform.CoreGraphics.CGPoint
import platform.CoreGraphics.CGRect
import platform.CoreText.CTFrameGetLineOrigins
import platform.CoreText.CTFrameGetLines
import platform.CoreText.CTLineGetTypographicBounds
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.interpretCPointer
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.useContents
import platform.CoreFoundation.CFRangeMake
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorCreateGenericRGB
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreFoundation.CFRelease
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGContextSetShadowWithColor
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGPathCreateWithRect
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.CoreText.CTFontCopyFamilyName
import platform.CoreText.CTFontCreateCopyWithSymbolicTraits
import platform.CoreText.CTFontCreateWithNameAndOptions
import platform.CoreText.CTFontRef
import platform.CoreText.kCTFontOptionsPreventAutoActivation
import platform.CoreText.CTFontCreateUIFontForLanguage
import platform.CoreText.CTFramesetterCreateFrame
import platform.CoreText.CTFramesetterCreateWithAttributedString
import platform.CoreText.CTFramesetterSuggestFrameSizeWithConstraints
import platform.CoreText.CTFrameDraw
import platform.CoreText.kCTFontAttributeName
import platform.CoreText.kCTFontBoldTrait
import platform.CoreText.kCTFontItalicTrait
import platform.CoreText.kCTFontUIFontSystem
import platform.CoreText.kCTStrokeColorAttributeName
import platform.CoreText.kCTStrokeWidthAttributeName
import platform.CoreText.kCTForegroundColorAttributeName
import platform.CoreText.kCTUnderlineStyleAttributeName
import platform.CoreText.kCTUnderlineStyleSingle
import platform.CoreFoundation.CFStringRef
import platform.Foundation.NSAttributedString
import platform.Foundation.NSMakeRange
import platform.Foundation.NSMutableAttributedString
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.addAttribute
import platform.Foundation.create
import kotlinx.cinterop.interpretObjCPointer
import kotlinx.cinterop.objcPtr
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * The Apple text raster engine: each active text
 * cue becomes one image through CoreText, the platform's own shaper and line breaker, so
 * wrapping, bidi and shaping are Apple's and not this project's. Bitmap cues pass their pixels
 * through untouched. The placement arithmetic mirrors AndroidSubtitleRasterizer line for line,
 * because the two must put the same cue in the same place.
 *
 * The outline is drawn first and the text over it, as two frames with the same line breaks.
 * CoreText's own fill-and-stroke mode strokes last, and half of that stroke covers the letter, which
 * left a small white subtitle black (#1352). CoreText draws no line-through, so it is a bar here,
 * measured as the web rasterizer measures its own. The bitmap comes out premultiplied, as
 * [RgbaBitmap] says.
 */
internal class AppleSubtitleRasterizer : SubtitleRasterizer {

    /** Each font is a retained CTFontDescriptor, which lives as long as the player's output. */
    @Volatile
    private var faces = SubtitleFaces<COpaquePointer>(emptyList()) { _, _ -> null }

    private val memory = CueMemory()

    override fun useFonts(fonts: List<SubtitleFont>) {
        faces = SubtitleFaces(fonts) { font, _ -> descriptorOf(font.data) }
    }

    private fun descriptorOf(bytes: ByteArray): COpaquePointer? {
        val data = bytes.usePinned { pinned ->
            CFDataCreate(null, pinned.addressOf(0).reinterpret(), bytes.size.convert())
        } ?: return null
        val descriptors = CTFontManagerCreateFontDescriptorsFromData(data)
        CFRelease(data)
        if (descriptors == null) return null
        val first = if (CFArrayGetCount(descriptors) > 0) CFArrayGetValueAtIndex(descriptors, 0) else null
        first?.let { CFRetain(it) }
        CFRelease(descriptors)
        return first
    }

    /** The application's font that the style names, or null when it names none of them (#1382). */
    private fun appFont(style: CueStyle, sizePx: Float): CTFontRef? =
        faces.find(style.fontFamily, style.bold, style.italic)
            ?.let { CTFontCreateWithFontDescriptor(it.font.reinterpret(), sizePx.toDouble(), null) }

    override fun rasterize(
        cues: List<SubtitleCue>,
        viewportWidth: Int,
        viewportHeight: Int,
        fontScale: Float,
        position: Float,
    ): List<OverlayImage> = rasterize(cues, viewportWidth, viewportHeight, fontScale, position, picture = null)

    override fun rasterize(
        cues: List<SubtitleCue>,
        viewportWidth: Int,
        viewportHeight: Int,
        fontScale: Float,
        position: Float,
        picture: PictureArea?,
    ): List<OverlayImage> = memory.rasterize(
        cues, viewportWidth, viewportHeight, fontScale, position, picture, fonts = faces,
    ) { cue, stackedBottom, budget ->
        rasterizeText(cue, viewportWidth, viewportHeight, fontScale, stackedBottom, position, budget)
    }

    private fun rasterizeText(
        cue: SubtitleCue.Text,
        viewportWidth: Int,
        viewportHeight: Int,
        fontScale: Float,
        stackedBottom: Int,
        position: Float,
        budget: OverlayPixels,
    ): OverlayImage? {
        if (cue.spans.isEmpty() || cue.spans.all { it.text.isEmpty() }) return null
        val layoutSpec = cue.layout
        val firstStyle = cue.spans.first().style
        val metrics = CueMetrics(layoutSpec, viewportWidth, viewportHeight, fontScale)

        val whole = cue.spans.joinToString("") { it.text }
        val text = attributed(whole, cue.spans, layoutSpec.alignment, metrics, outline = false)
        val safeWidth = cueSafeWidth(layoutSpec, viewportWidth)
        if (safeWidth <= 0) return null

        // Every Create-rule object below is released on every exit: a two hour
        // film's cue edges used to leak the framesetter, the frame with its laid-out glyph
        // runs, the path, the colour space and one colour per styled cue, for ever.
        val framesetter = CTFramesetterCreateWithAttributedString(
            // Toll-free bridge, no ownership change: the framesetter retains what it needs.
            interpretCPointer(text.objcPtr())!!,
        )
        try {
            // The cue's own wrap mode decides the width CoreText breaks at; see wrapWidthFor. The
            // fitted HEIGHT is the extent it searches on, because CoreText answers with a size
            // rather than a line count and the height only falls as the width grows.
            val wrapWidth = wrapWidthFor(layoutSpec.wrap, safeWidth) { probe ->
                fittedSize(framesetter, probe, viewportHeight).second
            }
            val fitted = fittedSize(framesetter, wrapWidth, viewportHeight)
            // An unwrapped cue may be wider than the safe area, and the viewport is where that
            // stops: a bitmap grown past the screen is pixels nobody can see.
            val width = fitted.first.coerceIn(1, maxOf(safeWidth, viewportWidth))
            val height = fitted.second.coerceIn(1, viewportHeight)

            // The shadow lands outside the text box, so the bitmap grows for it and the placement
            // below subtracts the origin back off. See CueShadow.
            val shadow = metrics.shadow(firstStyle)
            // The viewer's box: the bitmap grows by the padding on every side so the box is
            // never clipped, and the placement subtracts it back off. Transparent draws nothing.
            val boxPad = metrics.boxPad(firstStyle)
            // The outline reaches past the text at both ends, inside the padding when there is a box.
            val side = maxOf(boxPad, metrics.sideRoom(cue.spans))
            val bitmapWidth = width + shadow.pad + 2 * side
            val bitmapHeight = height + shadow.pad + 2 * boxPad
            if (!budget.take(bitmapWidth, bitmapHeight)) return null

            val pixels = ByteArray(bitmapWidth * bitmapHeight * 4)
            pixels.usePinned { pinned ->
                val colorSpace = CGColorSpaceCreateDeviceRGB()
                val context = CGBitmapContextCreate(
                    data = pinned.addressOf(0),
                    width = bitmapWidth.toULong(),
                    height = bitmapHeight.toULong(),
                    bitsPerComponent = 8u,
                    bytesPerRow = (bitmapWidth * 4).toULong(),
                    space = colorSpace,
                    bitmapInfo = CGImageAlphaInfo.kCGImageAlphaPremultipliedLast.value,
                )
                // The context holds its own reference to the space from here (or was never made).
                CFRelease(colorSpace)
                if (context == null) return null
                try {
                    // The text box inside the grown bitmap, shifted in by the box padding too.
                    val textRect = CGRectMake(
                        (shadow.origin + side).toDouble(),
                        (shadow.pad - shadow.origin + boxPad).toDouble(),
                        width.toDouble(),
                        height.toDouble(),
                    )
                    if (boxPad > 0) {
                        drawLineBoxes(context, framesetter, textRect, boxPad.toDouble(), firstStyle.backgroundColor)
                    }
                    if (shadow.draws) {
                        // CG's own drop shadow: one call, applied to the fill and the stroke
                        // alike, which is exactly the silhouette a subtitle shadow is. Its y
                        // runs UP, so down on screen is a negative offset, and a zero blur
                        // keeps the hard edge every subtitle format means by "shadow".
                        val shade = firstStyle.shadowColor.toCgColor()
                        CGContextSetShadowWithColor(
                            context,
                            CGSizeMake(shadow.offset.toDouble(), -shadow.offset.toDouble()),
                            0.0,
                            interpretCPointer(shade!!.rawValue),
                        )
                        CFRelease(shade)
                    }
                    // The outline and the text cast one shadow, that of both together.
                    if (shadow.draws) CGContextBeginTransparencyLayer(context, null)
                    if (cue.spans.any { metrics.outline(it.style) > 0f }) {
                        val outlined = attributed(whole, cue.spans, layoutSpec.alignment, metrics, outline = true)
                        val outlineSetter = CTFramesetterCreateWithAttributedString(interpretCPointer(outlined.objcPtr())!!)
                        try {
                            drawFrame(context, outlineSetter, textRect)
                        } finally {
                            CFRelease(outlineSetter)
                        }
                    }
                    drawFrame(context, framesetter, textRect) { frame ->
                        if (cue.spans.any { it.style.strikeThrough }) drawStrikes(context, frame, textRect, cue.spans, metrics)
                    }
                    if (shadow.draws) CGContextEndTransparencyLayer(context)
                } finally {
                    CGContextRelease(context)
                }
            }

            // Shared by every rasterizer, so a cue lands in the same place on every platform.
            val origin = cueOrigin(layoutSpec, viewportWidth, viewportHeight, width, height, position, stackedBottom, metrics.rowHeight(firstStyle))
            // Placement above measured the TEXT box; the extra pixels of the shadow, box and
            // outline hang off it, so the words do not move when either is switched on.
            return OverlayImage(
                x = origin.x - shadow.origin - side,
                y = origin.y - shadow.origin - boxPad,
                bitmap = RgbaBitmap(bitmapWidth, bitmapHeight, pixels),
            )
        } finally {
            CFRelease(framesetter)
        }
    }

    /**
     * The viewer's box, one padded rectangle per laid-out line, drawn BEFORE the context's
     * shadow is set so the box never casts one. A throwaway frame is laid out to measure the
     * lines; CoreText frames are cheap next to the draw, and the real frame follows.
     */
    private fun drawLineBoxes(
        context: CGContextRef?,
        framesetter: platform.CoreText.CTFramesetterRef?,
        textRect: CValue<CGRect>,
        pad: Double,
        color: Int,
    ) {
        val path = CGPathCreateWithRect(textRect, null)
        val frame = CTFramesetterCreateFrame(framesetter, CFRangeMake(0, 0), path, null)
        CFRelease(path)
        try {
            val lines = CTFrameGetLines(frame)
            val count = CFArrayGetCount(lines).toInt()
            if (count == 0) return
            memScoped {
                val origins = allocArray<CGPoint>(count)
                CTFrameGetLineOrigins(frame, CFRangeMake(0, count.toLong()), origins)
                val fill = color.toCgColor()!!
                CGContextSetFillColorWithColor(context, interpretCPointer(fill.rawValue))
                textRect.useContents {
                    for (index in 0 until count) {
                        val line = CFArrayGetValueAtIndex(lines, index.toLong())
                        val ascent = alloc<CGFloatVar>()
                        val descent = alloc<CGFloatVar>()
                        val leading = alloc<CGFloatVar>()
                        val lineWidth = CTLineGetTypographicBounds(
                            interpretCPointer(line!!.rawValue),
                            ascent.ptr, descent.ptr, leading.ptr,
                        )
                        // Line origins are relative to the PATH's own origin, at the baseline.
                        val x = origin.x + origins[index].x
                        val y = origin.y + origins[index].y
                        CGContextAddRect(
                            context,
                            CGRectMake(
                                x - pad,
                                y - descent.value - pad,
                                lineWidth + 2 * pad,
                                ascent.value + descent.value + 2 * pad,
                            ),
                        )
                    }
                }
                // One path for all lines, so a translucent box has one shade where two paddings
                // overlap (#1354).
                CGContextFillPath(context)
                CFRelease(fill)
            }
        } finally {
            CFRelease(frame)
        }
    }

    /**
     * The text of [spans] with CoreText's own attributes, its lines aligned to the side [alignment]
     * names (#1353). With [outline] it is the pass under the text: each span stroked alone in its
     * outline colour, and a span with no outline invisible.
     */
    private fun attributed(
        whole: String,
        spans: List<StyledSpan>,
        alignment: CueAlignment,
        metrics: CueMetrics,
        outline: Boolean,
    ): NSMutableAttributedString {
        val text = NSMutableAttributedString.create(attributedString = NSAttributedString.create(string = whole))
            .mutableCopy() as NSMutableAttributedString
        paragraphStyle(alignment)?.let { style ->
            val all = NSMakeRange(0u.convert(), whole.length.convert())
            text.addAttribute(cfKey(kCTParagraphStyleAttributeName), objcValue(style), all)
            CFRelease(style)
        }
        var cursor = 0
        for (span in spans) {
            if (span.text.isEmpty()) continue
            val range = NSMakeRange(cursor.toULong(), span.text.length.toULong())
            cursor += span.text.length
            val style = span.style
            val sizePx = metrics.fontSize(style)
            val baseFont = appFont(style, sizePx)
                ?: namedFont(style.fontFamily, sizePx)
                ?: CTFontCreateUIFontForLanguage(kCTFontUIFontSystem, sizePx.toDouble(), null)
            var font = baseFont
            if (style.bold || style.italic) {
                val traits = (if (style.bold) kCTFontBoldTrait else 0u) or
                    (if (style.italic) kCTFontItalicTrait else 0u)
                CTFontCreateCopyWithSymbolicTraits(font, 0.0, null, traits, traits)?.let { font = it }
            }
            // CoreText's own attribute keys, bridged toll-free; string literals would be the
            // WRONG keys for a CTFramesetter (the colour key is not AppKit's "NSColor").
            text.addAttribute(cfKey(kCTFontAttributeName), objcValue(font!!), range)
            val outlinePx = metrics.outline(style)
            val argb = when {
                !outline -> style.primaryColor
                outlinePx > 0f -> style.outlineColor
                else -> 0
            }
            val color = argb.toCgColor()!!
            text.addAttribute(cfKey(kCTForegroundColorAttributeName), objcValue(color), range)
            if (style.underline) {
                text.addAttribute(
                    cfKey(kCTUnderlineStyleAttributeName),
                    NSNumber(int = kCTUnderlineStyleSingle.toInt()),
                    range,
                )
            }
            if (outline && outlinePx > 0f) {
                // The width is a percentage of the font size, and a positive one strokes without a fill.
                text.addAttribute(cfKey(kCTStrokeWidthAttributeName), NSNumber(double = outlinePx / sizePx * 100.0), range)
                text.addAttribute(cfKey(kCTStrokeColorAttributeName), objcValue(color), range)
            }
            // The attributed string holds its own retains; every Create-rule reference this
            // loop made dies here: they used to leak, one set per span per cue.
            if (font != baseFont) CFRelease(font)
            CFRelease(baseFont)
            CFRelease(color)
        }
        return text
    }

    /** A paragraph style that puts every line on the side [alignment] names, returned retained. */
    private fun paragraphStyle(alignment: CueAlignment): COpaquePointer? = memScoped {
        val value = alloc<UByteVar>()
        // The fixed sides of CTTextAlignment, which is one byte, and never the natural one, which
        // follows the script.
        value.value = when (alignment) {
            CueAlignment.BottomLeft, CueAlignment.MiddleLeft, CueAlignment.TopLeft -> TEXT_ALIGN_LEFT
            CueAlignment.BottomRight, CueAlignment.MiddleRight, CueAlignment.TopRight -> TEXT_ALIGN_RIGHT
            else -> TEXT_ALIGN_CENTER
        }
        val setting = alloc<CTParagraphStyleSetting>()
        setting.spec = kCTParagraphStyleSpecifierAlignment
        setting.valueSize = 1u.convert()
        setting.value = value.ptr
        CTParagraphStyleCreate(setting.ptr, 1u.convert())
    }

    /**
     * Lays [framesetter] out in [textRect] and draws it, then hands the frame to [after]. CoreText
     * fills a frame from the top of its rectangle downward, and CG measures y from the bottom.
     */
    private fun drawFrame(
        context: CGContextRef?,
        framesetter: platform.CoreText.CTFramesetterRef?,
        textRect: CValue<CGRect>,
        after: (platform.CoreText.CTFrameRef?) -> Unit = {},
    ) {
        val path = CGPathCreateWithRect(textRect, null)
        val frame = CTFramesetterCreateFrame(framesetter, CFRangeMake(0, 0), path, null)
        CFRelease(path)
        try {
            CTFrameDraw(frame!!, context)
            after(frame)
        } finally {
            CFRelease(frame)
        }
    }

    /** The bar through each struck span of [spans], line by line, in the colour of its text (#1354). */
    private fun drawStrikes(
        context: CGContextRef?,
        frame: platform.CoreText.CTFrameRef?,
        textRect: CValue<CGRect>,
        spans: List<StyledSpan>,
        metrics: CueMetrics,
    ) {
        val lines = CTFrameGetLines(frame!!)
        val count = CFArrayGetCount(lines).toInt()
        if (count == 0) return
        memScoped {
            val origins = allocArray<CGPoint>(count)
            CTFrameGetLineOrigins(frame, CFRangeMake(0, count.convert()), origins)
            textRect.useContents {
                for (index in 0 until count) {
                    val line: CTLineRef = interpretCPointer(CFArrayGetValueAtIndex(lines, index.convert())!!.rawValue)!!
                    val (lineStart, lineEnd) = CTLineGetStringRange(line).useContents {
                        location.convert<Int>() to (location + length).convert<Int>()
                    }
                    var cursor = 0
                    for (span in spans) {
                        val from = maxOf(cursor, lineStart)
                        val to = minOf(cursor + span.text.length, lineEnd)
                        cursor += span.text.length
                        if (!span.style.strikeThrough || to <= from) continue
                        val one = CTLineGetOffsetForStringIndex(line, from.convert(), null)
                        val other = CTLineGetOffsetForStringIndex(line, to.convert(), null)
                        val size = metrics.fontSize(span.style).toDouble()
                        val thick = maxOf(1.0, size / 14)
                        val color = span.style.primaryColor.toCgColor()!!
                        CGContextSetFillColorWithColor(context, interpretCPointer(color.rawValue))
                        CGContextFillRect(
                            context,
                            CGRectMake(
                                origin.x + origins[index].x + minOf(one, other),
                                origin.y + origins[index].y + size * 0.3 - thick,
                                maxOf(one, other) - minOf(one, other),
                                thick,
                            ),
                        )
                        CFRelease(color)
                    }
                }
            }
        }
    }

    /** The whole-pixel size CoreText lays this text out in, given a break width. */
    private fun fittedSize(
        framesetter: platform.CoreText.CTFramesetterRef?,
        width: Int,
        viewportHeight: Int,
    ): Pair<Int, Int> {
        val size = CTFramesetterSuggestFrameSizeWithConstraints(
            framesetter,
            CFRangeMake(0, 0),
            null,
            // The height constraint is the picture, never the wrap width: a cue taller than the
            // screen is already broken, and CoreText would silently drop the overflow.
            CGSizeMake(width.toDouble(), viewportHeight.toDouble()),
            null,
        )
        return size.useContents { ceil(this.width).toInt() to ceil(this.height).toInt() }
    }

    /**
     * The face a cue ASKED for, or null when this system has no such family.
     *
     * Null rather than a substitute on purpose: CoreText would happily hand back a default face
     * for a name it does not know, and the caller's own fallback is the honest place for that
     * decision. An ASS script naming a Windows-only font gets the system face, not a surprise.
     */
    private fun namedFont(family: String?, sizePx: Float): CTFontRef? {
        if (family.isNullOrBlank()) return null
        val name = NSString.create(string = family)
        val font = CTFontCreateWithNameAndOptions(
            interpretCPointer(name.objcPtr()),
            sizePx.toDouble(),
            null,
            // Do NOT substitute: this returns null instead of a lookalike when the family is
            // missing, which is what lets the caller fall back deliberately.
            kCTFontOptionsPreventAutoActivation,
        )
        val resolved = CTFontCopyFamilyName(font)
        val matched = interpretObjCPointer<NSString>(resolved!!.rawValue).toString()
            .equals(family, ignoreCase = true)
        CFRelease(resolved)
        if (matched) return font
        CFRelease(font)
        return null
    }

    /** A CoreText CFString attribute key as the Kotlin string NSAttributedString wants. */
    private fun cfKey(key: CFStringRef?): String =
        interpretObjCPointer<NSString>(key!!.rawValue).toString()

    /** A CoreFoundation object as the ObjC value NSAttributedString wants, toll-free. */
    private fun objcValue(ref: COpaquePointer): Any =
        interpretObjCPointer<platform.darwin.NSObject>(ref.rawValue)

    /** ARGB int (the cue model's colour) to a CG colour, returned retained. */
    private fun Int.toCgColor(): COpaquePointer? {
        val alpha = ((this ushr 24) and 0xFF) / 255.0
        val red = ((this ushr 16) and 0xFF) / 255.0
        val green = ((this ushr 8) and 0xFF) / 255.0
        val blue = (this and 0xFF) / 255.0
        return CGColorCreateGenericRGB(red, green, blue, alpha)
    }

    private companion object {
        const val TEXT_ALIGN_LEFT: UByte = 0u
        const val TEXT_ALIGN_RIGHT: UByte = 1u
        const val TEXT_ALIGN_CENTER: UByte = 2u
    }
}
