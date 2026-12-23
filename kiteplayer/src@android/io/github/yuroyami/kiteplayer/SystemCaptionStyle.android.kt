package io.github.yuroyami.kiteplayer

import android.content.Context
import android.graphics.Typeface
import android.view.accessibility.CaptioningManager
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride
import io.github.yuroyami.kiteplayer.subtitle.SystemCaptionLook
import java.util.Locale

/**
 * The caption style the viewer set under Accessibility, Captions, once for every app (#679), or
 * null while captions are off there, which leaves the author's style. It carries the text and
 * background colours, the edge and the typeface; the text size is [systemSubtitleScale]. Pass it to
 * [KitePlayer.setSubtitleStyle], or let [followSystemCaptionStyle] do that and follow each change.
 *
 * ASS that libass typesets keeps its own look, as with any style override.
 */
public fun systemSubtitleStyle(context: Context): SubtitleStyleOverride? {
    val manager = context.getSystemService(CaptioningManager::class.java) ?: return null
    if (!manager.isEnabled) return null
    return overrideOf(manager.userStyle)
}

/**
 * The caption text size the viewer set there, as a factor for [KitePlayer.setSubtitleScale]: 1 for
 * the standard size, and 1 while captions are off there.
 */
public fun systemSubtitleScale(context: Context): Float {
    val manager = context.getSystemService(CaptioningManager::class.java) ?: return 1f
    return if (manager.isEnabled) manager.fontScale.takeIf { it.isFinite() && it > 0f } ?: 1f else 1f
}

/**
 * Whether the viewer asked Android for captions, and in which language (#1333), or null when this
 * device has no caption settings. Android has captions on or off, so the answer is
 * [CaptionsWanted.Always] or [CaptionsWanted.No]. With no language chosen there, it is the language of
 * the device. [SubtitleConfig.withSystemCaptions] applies it to the choice of a track.
 */
public fun systemCaptionsWanted(context: Context): SystemCaptions? {
    val manager = context.getSystemService(CaptioningManager::class.java) ?: return null
    return captionsWantedOf(manager.isEnabled, manager.locale, Locale.getDefault())
}

/** Android's caption switch and language, as the player reads them. */
internal fun captionsWantedOf(enabled: Boolean, language: Locale?, device: Locale): SystemCaptions = SystemCaptions(
    wanted = if (enabled) CaptionsWanted.Always else CaptionsWanted.No,
    languages = listOf((language?.takeIf { it.language.isNotEmpty() } ?: device).toLanguageTag()),
)

/**
 * Applies the viewer's system caption settings to this player now, its [systemSubtitleStyle] and
 * [systemSubtitleScale], and again at every change of them, until the handle is closed (#679).
 * While the viewer has captions off, no override shows and the scale is 1.
 *
 * A style or scale the app sets itself is covered for as long as the handle is open, and shows again
 * after the close. A memento keeps the app's own (#1303).
 */
@OptIn(KitePlayerInternalApi::class)
public fun KitePlayer.followSystemCaptionStyle(context: Context): AutoCloseable {
    val manager = context.getSystemService(CaptioningManager::class.java) ?: return AutoCloseable {}
    val app = context.applicationContext ?: context
    val follower = SystemCaptionFollower(this) { SystemCaptionLook(systemSubtitleStyle(app), systemSubtitleScale(app)) }
    val listener = object : CaptioningManager.CaptioningChangeListener() {
        override fun onEnabledChanged(enabled: Boolean) = follower.apply()
        override fun onUserStyleChanged(userStyle: CaptioningManager.CaptionStyle) = follower.apply()
        override fun onFontScaleChanged(fontScale: Float) = follower.apply()
        override fun onLocaleChanged(locale: Locale?) = Unit
    }
    follower.apply()
    manager.addCaptioningChangeListener(listener)
    return AutoCloseable {
        manager.removeCaptioningChangeListener(listener)
        follower.close()
    }
}

private fun overrideOf(style: CaptioningManager.CaptionStyle): SubtitleStyleOverride = systemCaptionOverride(
    foreground = style.foregroundColor.takeIf { style.hasForegroundColor() },
    background = style.backgroundColor.takeIf { style.hasBackgroundColor() },
    window = style.windowColor.takeIf { style.hasWindowColor() },
    edge = if (style.hasEdgeType()) captionEdgeOf(style.edgeType) else CaptionEdge.Unspecified,
    edgeColor = style.edgeColor.takeIf { style.hasEdgeColor() },
    fontFamily = style.typeface?.let(::familyOf),
)

/** Android's edge type, as the shared mapping names it. */
internal fun captionEdgeOf(edgeType: Int): CaptionEdge = when (edgeType) {
    CaptioningManager.CaptionStyle.EDGE_TYPE_NONE -> CaptionEdge.None
    CaptioningManager.CaptionStyle.EDGE_TYPE_OUTLINE -> CaptionEdge.Outline
    CaptioningManager.CaptionStyle.EDGE_TYPE_DROP_SHADOW -> CaptionEdge.DropShadow
    CaptioningManager.CaptionStyle.EDGE_TYPE_RAISED -> CaptionEdge.Raised
    CaptioningManager.CaptionStyle.EDGE_TYPE_DEPRESSED -> CaptionEdge.Depressed
    else -> CaptionEdge.Unspecified
}

/**
 * The family name of one of the typefaces the caption settings offer, which the subtitle
 * rasterizer opens by name, or null for the default. Android gives a typeface and no name, and
 * hands back the cached instance of each family, so each is compared with the one its name opens.
 */
private fun familyOf(typeface: Typeface): String? =
    CAPTION_FAMILIES.firstOrNull { Typeface.create(it, Typeface.NORMAL) == typeface }

private val CAPTION_FAMILIES = listOf(
    "sans-serif", "sans-serif-condensed", "sans-serif-monospace", "serif", "serif-monospace",
    "casual", "cursive", "sans-serif-smallcaps", "monospace",
)
