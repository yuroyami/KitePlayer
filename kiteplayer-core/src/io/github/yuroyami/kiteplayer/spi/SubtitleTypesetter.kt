@file:OptIn(io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi::class)

package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.KitePlayerLowLevelApi
import io.github.yuroyami.kiteplayer.internal.SubtitleTypesetterRegistry
import io.github.yuroyami.kiteplayer.internal.platformSubtitleTypesetterProviders
import io.github.yuroyami.kiteplayer.subtitle.SubtitleStyleOverride

/**
 * A typesetting engine for ASS and SSA subtitles, libass in practice.
 *
 * The Kotlin dialogue tier in `kiteplayer-subtitles` reads styles and the common override tags
 * and hands text cues to a platform rasterizer. Full typesetting is a different job: a sign that
 * moves with the camera, a karaoke line filling syllable by syllable, rotated and clipped text.
 * That needs the whole script, every event, and a render per video frame. This interface is that
 * job, expressed in the engine's own vocabulary: events go in, positioned overlay images come out.
 *
 * ## Threading
 *
 * The engine calls every member from one serial lane and never concurrently. An implementation
 * needs no lock of its own. `close` is also called on that lane, after the last render.
 *
 * ## Lifetime of the pixels
 *
 * The images returned by [render] are owned by the caller from that moment on. An implementation
 * must not reuse or mutate their bytes afterwards, because a renderer reads them on its own thread
 * for as long as that overlay is on screen.
 */
public interface SubtitleTypesetter : AutoCloseable {

    /**
     * Starts a fresh track from a container's codec header: the `[Script Info]` and styles
     * sections a Matroska ASS track carries as codec private data. Events arrive through
     * [addEvent]. Any earlier track is discarded; fonts survive.
     */
    public fun openTrack(header: ByteArray)

    /**
     * Starts a fresh track from a whole script, header and events together. This is how an
     * external `.ass` file is loaded. Any earlier track is discarded; fonts survive.
     */
    public fun openDocument(script: ByteArray)

    /**
     * Adds one container event in the Matroska packet form: `ReadOrder,Layer,Style,Name,MarginL,
     * MarginR,MarginV,Effect,Text`. Timing is the packet's, in milliseconds on the media timeline.
     * Events are deduplicated by ReadOrder, so re-feeding after a seek is safe.
     */
    public fun addEvent(payload: ByteArray, startMillis: Long, durationMillis: Long)

    /**
     * Drops every event of the open track. The header and the fonts stay. A seek does not call this:
     * the events stay, and [addEvent] gets some of them again.
     */
    public fun clearEvents()

    /**
     * Adds one font, by file name and bytes, for the engine to shape with. Fonts a container
     * attaches and fonts an application configures both arrive here.
     */
    public fun addFont(name: String, data: ByteArray)

    /**
     * Replaces parts of the author's style with the viewer's from the next [render] on, or gives the
     * author's back for null. The fields that are null keep the author's value. It is the engine's
     * choice which events it leaves alone: libass leaves the ones that a script places itself, which
     * are signs. The default does nothing (#1350).
     */
    public fun setStyleOverride(style: SubtitleStyleOverride?) {}

    /**
     * Renders the open track at [timeMillis] for [frame].
     *
     * Returns null when nothing changed since the previous render, which is the common answer
     * during a static line and what keeps a per-frame cadence cheap. Returns an empty list when
     * the picture changed to nothing, and a list of images positioned in the frame's own output
     * pixels otherwise. An image of one colour is best made from a
     * [CoverageMask][io.github.yuroyami.kiteplayer.subtitle.CoverageMask], a quarter of the bytes (#1378).
     */
    public fun render(timeMillis: Long, frame: TypesetFrame): List<OverlayImage>?

    override fun close()
}

/**
 * The geometry one [SubtitleTypesetter.render] call draws into.
 *
 * [width] and [height] are the renderer's output surface, the space overlays are composited in.
 * [videoWidth] and [videoHeight] are the picture's own display size, which the script's play
 * resolution is scaled against. The margins are the letterbox or pillarbox bars around the fitted
 * picture inside the surface: the typesetter positions text relative to the picture, and events
 * that ask for it may spill into the bars.
 *
 * [storageWidth] and [storageHeight] are the same picture before its pixel shape stretches it.
 *
 * [fontScale] is the viewer's size multiplier over the authored size. [linePosition] is where the
 * default bottom stack anchors as a fraction of the picture height: 1.0 is the authored bottom
 * edge, 0.5 mid-screen. Both are the same knobs the Kotlin tier honours.
 *
 * [videoColor] is the colour of the video the overlays are drawn over, which a typesetter matches
 * the script's colours to through the script's `YCbCr Matrix` header (#499): each colour goes from
 * RGB to YCbCr with the header's matrix and range, rounded to 8-bit steps, and back to RGB with
 * these. A header of `None`, one that cannot be read, and a [videoColor] whose matrix is the
 * header's own at the same range leave a colour as it is, and so does a null [videoColor]. The
 * engine gives null when [SubtitleConfig.assColorMatching][io.github.yuroyami.kiteplayer.SubtitleConfig.assColorMatching]
 * is off, when there is no picture, and for HDR video and video that is not YCbCr, so a typesetter
 * converts whenever it is given a colour, to the matrix and the range given. A matrix the file left
 * unstated arrives already guessed by [ColorSpaceInfo.guessFor].
 */
public class TypesetFrame(
    public val width: Int,
    public val height: Int,
    public val videoWidth: Int,
    public val videoHeight: Int,
    public val marginTop: Int = 0,
    public val marginBottom: Int = 0,
    public val marginLeft: Int = 0,
    public val marginRight: Int = 0,
    public val fontScale: Float = 1f,
    public val linePosition: Float = 1f,
    public val videoColor: ColorSpaceInfo? = null,
    /**
     * The width of the picture as the video stores it, before its pixel shape stretches it: 720 for
     * a DVD shown 1024 wide (#1344). libass takes the pixel shape from the two sizes. The same as
     * [videoWidth] for square pixels.
     */
    public val storageWidth: Int = videoWidth,
    /**
     * The height of the picture as the video stores it. For a sideways video, both are of the
     * picture turned upright, as [videoWidth] and [videoHeight] are.
     */
    public val storageHeight: Int = videoHeight,
) {
    /** The constructor from before [storageWidth], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        width: Int,
        height: Int,
        videoWidth: Int,
        videoHeight: Int,
        marginTop: Int = 0,
        marginBottom: Int = 0,
        marginLeft: Int = 0,
        marginRight: Int = 0,
        fontScale: Float = 1f,
        linePosition: Float = 1f,
        videoColor: ColorSpaceInfo? = null,
    ) : this(
        width, height, videoWidth, videoHeight, marginTop, marginBottom, marginLeft, marginRight,
        fontScale, linePosition, videoColor, storageWidth = videoWidth,
    )

    init {
        require(width > 0 && height > 0) { "a typeset frame needs a positive surface, got ${width}x$height" }
        require(videoWidth > 0 && videoHeight > 0) {
            "a typeset frame needs a positive video size, got ${videoWidth}x$videoHeight"
        }
        require(fontScale.isFinite() && fontScale > 0f) { "fontScale must be finite and positive, was $fontScale" }
        require(linePosition.isFinite()) { "linePosition must be finite, was $linePosition" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TypesetFrame) return false
        return width == other.width &&
            height == other.height &&
            videoWidth == other.videoWidth &&
            videoHeight == other.videoHeight &&
            marginTop == other.marginTop &&
            marginBottom == other.marginBottom &&
            marginLeft == other.marginLeft &&
            marginRight == other.marginRight &&
            fontScale.compareTo(other.fontScale) == 0 &&
            linePosition.compareTo(other.linePosition) == 0 &&
            videoColor == other.videoColor &&
            storageWidth == other.storageWidth &&
            storageHeight == other.storageHeight
    }

    override fun hashCode(): Int {
        var result = width.hashCode()
        result = 31 * result + height.hashCode()
        result = 31 * result + videoWidth.hashCode()
        result = 31 * result + videoHeight.hashCode()
        result = 31 * result + marginTop.hashCode()
        result = 31 * result + marginBottom.hashCode()
        result = 31 * result + marginLeft.hashCode()
        result = 31 * result + marginRight.hashCode()
        result = 31 * result + fontScale.hashCode()
        result = 31 * result + linePosition.hashCode()
        result = 31 * result + videoColor.hashCode()
        result = 31 * result + storageWidth.hashCode()
        result = 31 * result + storageHeight.hashCode()
        return result
    }

    override fun toString(): String =
        "TypesetFrame(width=$width, height=$height, videoWidth=$videoWidth, " +
            "videoHeight=$videoHeight, marginTop=$marginTop, marginBottom=$marginBottom, " +
            "marginLeft=$marginLeft, marginRight=$marginRight, fontScale=$fontScale, " +
            "linePosition=$linePosition, videoColor=$videoColor, storageWidth=$storageWidth, " +
            "storageHeight=$storageHeight)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        width: Int = this.width,
        height: Int = this.height,
        videoWidth: Int = this.videoWidth,
        videoHeight: Int = this.videoHeight,
        marginTop: Int = this.marginTop,
        marginBottom: Int = this.marginBottom,
        marginLeft: Int = this.marginLeft,
        marginRight: Int = this.marginRight,
        fontScale: Float = this.fontScale,
        linePosition: Float = this.linePosition,
        videoColor: ColorSpaceInfo? = this.videoColor,
        storageWidth: Int = this.storageWidth,
        storageHeight: Int = this.storageHeight,
    ): TypesetFrame = TypesetFrame(
        width = width,
        height = height,
        videoWidth = videoWidth,
        videoHeight = videoHeight,
        marginTop = marginTop,
        marginBottom = marginBottom,
        marginLeft = marginLeft,
        marginRight = marginRight,
        fontScale = fontScale,
        linePosition = linePosition,
        videoColor = videoColor,
        storageWidth = storageWidth,
        storageHeight = storageHeight,
    )

    /** The copy from before [storageWidth], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        width: Int = this.width,
        height: Int = this.height,
        videoWidth: Int = this.videoWidth,
        videoHeight: Int = this.videoHeight,
        marginTop: Int = this.marginTop,
        marginBottom: Int = this.marginBottom,
        marginLeft: Int = this.marginLeft,
        marginRight: Int = this.marginRight,
        fontScale: Float = this.fontScale,
        linePosition: Float = this.linePosition,
        videoColor: ColorSpaceInfo? = this.videoColor,
    ): TypesetFrame = TypesetFrame(
        width, height, videoWidth, videoHeight, marginTop, marginBottom, marginLeft, marginRight,
        fontScale, linePosition, videoColor, storageWidth, storageHeight,
    )
}

/**
 * Thrown from any member of a [SubtitleTypesetter] that cannot draw the track it holds and could
 * draw another one, for example because there is no font (#1363). The engine then draws this one track
 * with the built-in styling, and warns with the message. Any other exception ends typesetting for the
 * player.
 */
@KitePlayerLowLevelApi
public class TypesetTrackRefused(message: String) : Exception(message)

/**
 * An optional typesetting module's discovery entry. Construction must do no work: providers are
 * instantiated on every player that meets an ASS track, and only [create] may load a library or
 * scan fonts. Returning null from [create] means this build cannot typeset here, for example a
 * target with no engine at all. A [create] that throws means the engine should be here and did not
 * start, for example because a native library did not load. Either way the engine keeps the Kotlin
 * tier and says so once through a warning, which carries the message of the exception.
 */
@KitePlayerLowLevelApi
public interface SubtitleTypesetterProvider {
    /** Stable unique identifier. With several installed, the lowest identifier wins. */
    public val id: String

    /**
     * Creates one typesetter for one player session, or null when this platform build has none.
     * Throws with the reason in its message when the engine did not start.
     */
    public fun create(): SubtitleTypesetter?
}

/**
 * Registration seam for optional typesetting modules on targets without classpath service
 * discovery. Applications normally only add `kiteplayer-libass` and never call this. Thread-safe.
 * Registering two different providers under one identifier refuses with an error.
 */
@KitePlayerLowLevelApi
public object SubtitleTypesetters {
    private val registry = SubtitleTypesetterRegistry()
    private val discovered: Unit by lazy {
        platformSubtitleTypesetterProviders().forEach(registry::register)
    }

    /** Installs a provider. Re-registering the same instance is harmless. */
    public fun register(provider: SubtitleTypesetterProvider): Unit = registry.register(provider)

    /** The identifiers of every installed provider, lowest first. Empty means the Kotlin tier draws ASS. */
    public fun installed(): List<String> {
        discovered
        return registry.ids()
    }

    internal fun select(): SubtitleTypesetterProvider? {
        discovered
        return registry.first()
    }

    /** Test seam: forgets every registered provider. Platform discovery is not re-run. */
    internal fun resetForTesting(): Unit = registry.clear()
}
