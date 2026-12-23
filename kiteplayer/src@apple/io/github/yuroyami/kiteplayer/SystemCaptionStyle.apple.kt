@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer

import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.value
import platform.CoreFoundation.CFRetain
import platform.CoreFoundation.CFStringRefVar
import platform.CoreGraphics.CGColorGetComponents
import platform.CoreGraphics.CGColorGetNumberOfComponents
import platform.CoreGraphics.CGColorRelease
import platform.Foundation.CFBridgingRelease
import platform.Foundation.NSLocale
import platform.Foundation.NSNotificationCenter
import platform.Foundation.preferredLanguages
import platform.posix.RTLD_LAZY
import platform.posix.dlopen
import platform.posix.dlsym

/**
 * The caption style the viewer set under Accessibility, Subtitles and Captioning, once for every
 * app (#679): the text and background colours with their opacities, and the edge. A value the
 * viewer gives way to the video is left out, and [followSystemCaptionStyle] shows it where the author
 * states nothing. The text size is [systemSubtitleScale]. Pass it
 * to [KitePlayer.setSubtitleStyle], or let [followSystemCaptionStyle] do that and follow each
 * change. Null on a system with no caption settings to read.
 *
 * ASS that libass typesets keeps its own look, as with any style override.
 */
public fun systemSubtitleStyle(): SubtitleStyleOverride? = AppleCaptionAppearance.style()

/** The caption text size the viewer set there, as a factor for [KitePlayer.setSubtitleScale]: 1 for the standard size. */
public fun systemSubtitleScale(): Float = AppleCaptionAppearance.scale()

/**
 * When the viewer wants captions, and in which languages (#1333), from Accessibility, Subtitles and
 * Captioning, or null on a system with no caption settings to read. With no language chosen there, it
 * is the languages of the device. [SubtitleConfig.withSystemCaptions] applies it to the choice of a
 * track.
 */
public fun systemCaptionsWanted(): SystemCaptions? = AppleCaptionAppearance.wanted()

/**
 * Applies the viewer's system caption settings to this player now, its [systemSubtitleStyle] and
 * [systemSubtitleScale], and again at every change of them, until the handle is closed (#679).
 *
 * A value that the viewer gives way to the video, such as the outline of the system's "Outline Text"
 * style, shows where the author states nothing (#1216).
 *
 * A style or scale the app sets itself is covered for as long as the handle is open, and shows again
 * after the close. A memento keeps the app's own (#1303).
 */
@OptIn(KitePlayerInternalApi::class)
public fun KitePlayer.followSystemCaptionStyle(): AutoCloseable {
    val follower = SystemCaptionFollower(this) { AppleCaptionAppearance.look() }
    follower.apply()
    val name = AppleCaptionAppearance.changedNotification ?: return follower
    val observer = NSNotificationCenter.defaultCenter.addObserverForName(name, `object` = null, queue = null) { _ -> follower.apply() }
    return AutoCloseable {
        NSNotificationCenter.defaultCenter.removeObserver(observer)
        follower.close()
    }
}

/**
 * MediaAccessibility's caption appearance calls, looked up by name, as the flash guard looks up
 * its own, so nothing here depends on how the platform bindings spell them. Each takes the domain
 * and a place for the behaviour: whether the viewer's value is to be used, or the video's own when
 * it has one.
 */
@OptIn(KitePlayerInternalApi::class)
internal object AppleCaptionAppearance {
    private val framework = dlopen("/System/Library/Frameworks/MediaAccessibility.framework/MediaAccessibility", RTLD_LAZY)

    private fun symbol(name: String): COpaquePointer? = framework?.let { dlsym(it, name) }

    private val copyForeground = symbol("MACaptionAppearanceCopyForegroundColor")
        ?.reinterpret<CFunction<(Long, CPointer<LongVar>?) -> COpaquePointer?>>()
    private val copyBackground = symbol("MACaptionAppearanceCopyBackgroundColor")
        ?.reinterpret<CFunction<(Long, CPointer<LongVar>?) -> COpaquePointer?>>()
    private val copyWindow = symbol("MACaptionAppearanceCopyWindowColor")
        ?.reinterpret<CFunction<(Long, CPointer<LongVar>?) -> COpaquePointer?>>()
    private val foregroundOpacity = symbol("MACaptionAppearanceGetForegroundOpacity")
        ?.reinterpret<CFunction<(Long, CPointer<LongVar>?) -> Double>>()
    private val backgroundOpacity = symbol("MACaptionAppearanceGetBackgroundOpacity")
        ?.reinterpret<CFunction<(Long, CPointer<LongVar>?) -> Double>>()
    private val windowOpacity = symbol("MACaptionAppearanceGetWindowOpacity")
        ?.reinterpret<CFunction<(Long, CPointer<LongVar>?) -> Double>>()
    private val textEdgeStyle = symbol("MACaptionAppearanceGetTextEdgeStyle")
        ?.reinterpret<CFunction<(Long, CPointer<LongVar>?) -> Long>>()
    private val relativeSize = symbol("MACaptionAppearanceGetRelativeCharacterSize")
        ?.reinterpret<CFunction<(Long, CPointer<LongVar>?) -> Double>>()

    private val displayType = symbol("MACaptionAppearanceGetDisplayType")
        ?.reinterpret<CFunction<(Long) -> Long>>()
    private val copyLanguages = symbol("MACaptionAppearanceCopySelectedLanguages")
        ?.reinterpret<CFunction<(Long) -> COpaquePointer?>>()

    fun wanted(): SystemCaptions? {
        val type = displayType?.invoke(DOMAIN_USER) ?: return null
        val chosen = (CFBridgingRelease(copyLanguages?.invoke(DOMAIN_USER)) as? List<*>)?.filterIsInstance<String>().orEmpty()
        return SystemCaptions(captionsWantedOf(type), chosen.ifEmpty { NSLocale.preferredLanguages.filterIsInstance<String>() })
    }

    /** The name of the notification sent when the viewer changes a caption setting. */
    val changedNotification: String? = symbol("kMACaptionAppearanceSettingsChangedNotification")
        ?.reinterpret<CFStringRefVar>()?.pointed?.value
        ?.let { CFBridgingRelease(CFRetain(it)) as String? }

    fun style(): SubtitleStyleOverride? = if (copyForeground == null) null else look().style

    fun scale(): Float = memScoped {
        // A size is a factor on the author's own, so it holds under both behaviours (#1216).
        val size = relativeSize?.invoke(DOMAIN_USER, alloc<LongVar>().ptr) ?: return 1f
        if (!size.isFinite() || size <= 0.0) 1f else size.toFloat()
    }

    /** Everything the viewer set, with what gives way to the author apart from what does not. */
    fun look(): SystemCaptionLook = systemCaptionLook(
        foreground = color(copyForeground, foregroundOpacity),
        background = color(copyBackground, backgroundOpacity),
        window = color(copyWindow, windowOpacity),
        edge = edge(),
        scale = scale(),
    )

    private fun edge(): CaptionValue<CaptionEdge>? = memScoped {
        val behavior = alloc<LongVar>()
        val style = when (textEdgeStyle?.invoke(DOMAIN_USER, behavior.ptr)) {
            EDGE_NONE -> CaptionEdge.None
            EDGE_RAISED -> CaptionEdge.Raised
            EDGE_DEPRESSED -> CaptionEdge.Depressed
            EDGE_UNIFORM -> CaptionEdge.Outline
            EDGE_DROP_SHADOW -> CaptionEdge.DropShadow
            else -> return null
        }
        CaptionValue(style, givesWay = behavior.value != BEHAVIOR_USE_VALUE)
    }

    /** One colour with its opacity, as ARGB, or null when the system names none. */
    private fun color(
        copy: CPointer<CFunction<(Long, CPointer<LongVar>?) -> COpaquePointer?>>?,
        opacityOf: CPointer<CFunction<(Long, CPointer<LongVar>?) -> Double>>?,
    ): CaptionValue<Int>? = memScoped {
        val behavior = alloc<LongVar>()
        val color = copy?.invoke(DOMAIN_USER, behavior.ptr) ?: return null
        try {
            val components = CGColorGetComponents(color.reinterpret()) ?: return null
            val count = CGColorGetNumberOfComponents(color.reinterpret()).toInt()
            if (count < 2) return null
            val rgb = count >= 4
            val red = components[0]
            val green = if (rgb) components[1] else red
            val blue = if (rgb) components[2] else red
            // The opacity has a behaviour of its own. Under either one it holds for this colour,
            // which shows only where the author names none.
            val opacity = opacityOf?.invoke(DOMAIN_USER, alloc<LongVar>().ptr) ?: 1.0
            val alpha = components[count - 1] * opacity
            fun channel(value: Double) = (value.coerceIn(0.0, 1.0) * 255.0 + 0.5).toInt()
            val argb = (channel(alpha) shl 24) or (channel(red) shl 16) or (channel(green) shl 8) or channel(blue)
            CaptionValue(argb, givesWay = behavior.value != BEHAVIOR_USE_VALUE)
        } finally {
            CGColorRelease(color.reinterpret())
        }
    }

    private const val DOMAIN_USER = 1L
    private const val BEHAVIOR_USE_VALUE = 0L
    private const val EDGE_NONE = 1L
    private const val EDGE_RAISED = 2L
    private const val EDGE_DEPRESSED = 3L
    private const val EDGE_UNIFORM = 4L
    private const val EDGE_DROP_SHADOW = 5L
}

/** Apple's caption display type: only forced captions, automatic, or always on. Later systems add more, read as automatic. */
internal fun captionsWantedOf(displayType: Long): CaptionsWanted = when (displayType) {
    0L -> CaptionsWanted.No
    2L -> CaptionsWanted.Always
    else -> CaptionsWanted.OtherLanguage
}
