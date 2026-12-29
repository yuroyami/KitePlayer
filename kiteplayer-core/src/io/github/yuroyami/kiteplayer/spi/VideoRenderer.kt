package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.Pts

import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import kotlinx.coroutines.flow.Flow

/**
 * Draws frames.
 *
 * The renderer owns its thread and its GPU context. The engine never touches a graphics API and
 * never assumes which thread it is on.
 *
 * The rules below are stated explicitly because this is the interface libmpv makes hardest to use
 * correctly, and its failure mode is a deadlock rather than an error:
 *
 * 1. The engine calls [present] from the video scheduler coroutine. A renderer may hand the work to
 *    its own thread and return at once, or do it inline. Either is correct.
 * 2. The renderer owns the frame from the moment [present] is called, including when it fails, and
 *    closes it exactly once.
 * 3. A renderer must never call synchronously back into the player from inside [present].
 * 4. [vsyncIntervalNanos] is advisory. With [vsyncAnchorNanos], the schedule puts each target on
 *    the refresh edge nearest the frame's ideal time, and [presentLeadNanos] makes it hand the frame
 *    over that long before its target. A renderer that answers null to either gets each target on
 *    the ideal time, which costs smoothness on a display whose refresh is not a multiple of the
 *    frame rate and nothing else.
 * 5. Losing a surface is an event, not an exception. Playback continues, the video frames not
 *    presented are counted as refused in `PlaybackStats.refusedFrames`, not as dropped, and audio
 *    keeps playing, because a minimised window should not stop the sound.
 * 6. A renderer may be attached and detached at any time, including while playing. Ordinary video
 *    decoding does not depend on one existing. A renderer attached before the open offers its own
 *    decoders ([videoDecoderFactories]) first. Attaching one later, or in place of another, keeps the
 *    active decoder, except in four cases where the player builds the video path again at the same
 *    position and keeps the play state (#1290):
 *    - the active decoder belongs to the renderer that was replaced;
 *    - the new renderer composes Dolby Vision and the one before does not, or the other way round,
 *      for a stream that needs it (#459);
 *    - one of the two draws an anaglyph and the other does not, for a stereo 3D video that this
 *      changes (#697);
 *    - the new renderer has a decoder of its own for the stream, which the open could not ask (#384).
 *      This is the usual order on Android, where an app opens first and shows the view after that.
 *
 *    On a source that cannot seek the path stays as it is. In the first two cases
 *    `PlaybackWarning.CommandRefused` says so.
 */
public interface VideoRenderer : AutoCloseable {

    /**
     * Decoder factories that require this renderer's surface or graphics context.
     *
     * When this renderer is attached before open, these candidates are tried before the media
     * backend's factories. A renderer attached after the open can still take the picture over. Rule 6
     * of [VideoRenderer] lists when.
     */
    public fun videoDecoderFactories(): List<VideoDecoderFactory> = emptyList()

    /** Hardware surface kinds this renderer can present without a download to main memory. */
    public fun supportedHardwareSurfaces(): Set<HwSurfaceKind>

    /** True when this renderer can draw a frame in [format] at all. */
    public fun supports(format: PlayerPixelFormat): Boolean

    /**
     * True when this renderer can show frames of [shape], asked before they exist: at open, to pass
     * over a decoder whose frames it cannot show, and at attach, to refuse a renderer that cannot
     * show the running decoder's frames.
     *
     * The answer is about the renderer, not its present state, so it must not depend on a surface
     * or a window being ready. A renderer that accepts a shape may still refuse a frame later, for
     * example after it lost its surface. The default answers from [supports] and
     * [supportedHardwareSurfaces].
     */
    public fun accepts(shape: FrameShape): Boolean = when (shape) {
        is FrameShape.Memory -> supports(shape.pixelFormat)
        is FrameShape.Surface -> shape.kind in supportedHardwareSurfaces()
    }

    /**
     * Presents [frame], aiming for [targetNanos] on the engine's monotonic clock.
     *
     * @return false when the frame was not presented, for example because the surface is gone. The
     *         engine counts that as a refusal in `PlaybackStats.refusedFrames`, not as a drop. The
     *         frame is closed either way.
     */
    public suspend fun present(frame: VideoFrame, targetNanos: Long): Boolean

    /** Display refresh interval in nanoseconds, or null when the platform does not report it. */
    public fun vsyncIntervalNanos(): Long?

    /**
     * The time of one past refresh edge of the display, on the engine's monotonic clock, or null
     * when this renderer cannot say.
     *
     * An interval alone has no phase. With this time and [vsyncIntervalNanos], the schedule aims
     * each frame at the refresh edge nearest the frame's ideal time. Defaulted to null, which keeps
     * each target on the ideal time.
     */
    public fun vsyncAnchorNanos(): Long? = null

    /**
     * How long before its target this renderer wants a frame handed over, in nanoseconds.
     *
     * A renderer that waits for the target itself asks for a lead, for example one that releases
     * a MediaCodec buffer with a render timestamp. A renderer that draws a frame as soon as it gets
     * it must answer 0, or it shows every frame early by the lead. Read before each frame, so the
     * answer may follow the frames the renderer gets. Defaulted to 0.
     */
    public val presentLeadNanos: Long get() = 0

    /** The output surface changed size. Subtitles are laid out again after this. */
    public fun setViewport(width: Int, height: Int, scale: Float)

    /**
     * How the picture should occupy the surface. Defaulted so an existing renderer keeps
     * compiling and keeps its Fit behaviour; a renderer that can crop or stretch overrides it.
     */
    public fun setScaleMode(mode: io.github.yuroyami.kiteplayer.VideoScale) {}

    /**
     * The picture controls (brightness, contrast, saturation, hue), as the engine's one colour
     * matrix law. Told on attach and on every change, exactly like [setScaleMode]. Defaulted so
     * an existing renderer keeps compiling; a renderer that draws colour overrides it.
     */
    public fun setAdjustments(adjustments: io.github.yuroyami.kiteplayer.VideoAdjustments) {}

    /**
     * True when this renderer draws [setAdjustments]'s picture controls (#610). The engine warns
     * `PlaybackWarning.PictureControlsUnavailable` when controls other than the neutral ones are
     * set while a renderer that answers false is attached, so an application learns why its slider
     * changes nothing. Defaulted to true, for a renderer that overrides [setAdjustments].
     */
    public val appliesAdjustments: Boolean get() = true

    /**
     * True when this renderer also draws [io.github.yuroyami.kiteplayer.VideoAdjustments.gamma],
     * a power curve that a colour matrix cannot express (#1424). A renderer that draws the matrix
     * alone answers false, and the engine sends the same warning while gamma is not 1. The default
     * is [appliesAdjustments].
     */
    public val appliesGamma: Boolean get() = appliesAdjustments

    /**
     * Whether to dim the picture while it flashes (#500), told on attach and on every change like
     * [setAdjustments]. A renderer with a guard runs [VideoFlashGuard] on what it draws; only an
     * Apple renderer reads the system setting for [io.github.yuroyami.kiteplayer.FlashGuard.FollowSystem].
     * Defaulted, so a renderer without a guard keeps compiling.
     */
    public fun setFlashGuard(mode: io.github.yuroyami.kiteplayer.FlashGuard) {}

    /**
     * True when a change of [setFlashGuard] changes how the decoders of [videoDecoderFactories]
     * must write the picture (#562). Android's native view is one: MediaCodec writes straight into
     * its Surface while the guard is off, where nothing can dim a flash, and into a texture that a
     * GL pass draws while it is on. The engine then builds the video decoder again when the mode
     * changes, through the same track selection that follows a turn of the picture. Defaulted to
     * false, for a renderer whose guard needs no other decoder.
     */
    public val flashGuardChoosesDecoder: Boolean get() = false

    /**
     * How much work to spend on the picture beyond decoding it correctly.
     *
     * Told the same way the scale mode and the picture controls are told, and honoured as far as
     * the renderer can: a renderer with no shader of its own ignores it entirely, and the neutral
     * value must reproduce the plain decoded picture byte for byte.
     */
    public fun setRenderQuality(quality: io.github.yuroyami.kiteplayer.RenderQuality) {}

    /**
     * True when this renderer applies some of [setRenderQuality]'s passes (#769). The engine warns
     * `PlaybackWarning.RenderQualityUnavailable` when a quality other than the neutral one is set
     * while a renderer that answers false is attached, so an application learns why the picture
     * did not change. Defaulted to true, for a renderer that overrides [setRenderQuality].
     */
    public val appliesRenderQuality: Boolean get() = true

    /**
     * True when this renderer draws on every refresh and mixes two frames for
     * [io.github.yuroyami.kiteplayer.RenderQuality.smoothMotion] (#696), with [SmoothMotion] giving
     * the mix. The engine warns `PlaybackWarning.RenderQualityUnavailable` when smooth motion is on
     * while a renderer that answers false is attached. Defaulted to false.
     */
    public val blendsFrames: Boolean get() = false

    /**
     * How HDR video reaches the screen. A renderer that can show HDR as HDR does so under
     * [io.github.yuroyami.kiteplayer.HdrPolicy.Auto] and reports [RendererEvent.HdrShown]. The
     * default ignores it, for a renderer that always tone maps.
     */
    public fun setHdrPolicy(policy: io.github.yuroyami.kiteplayer.HdrPolicy) {}

    /**
     * The framing controls (aspect override, zoom, pan), folded into the same geometry pass the
     * scale mode drives. The same delivery law as [setScaleMode]; defaulted the same way.
     */
    public fun setTransform(transform: io.github.yuroyami.kiteplayer.VideoTransform) {}

    /**
     * True when this renderer draws a picture of [kind] as a view into the sphere (#460), rather
     * than flat. The engine warns `PlaybackWarning.ProjectionUnavailable` when a 360 degree video
     * plays on a renderer that answers false. Defaulted to false, for a renderer that draws only
     * flat pictures.
     */
    public fun projects(kind: io.github.yuroyami.kiteplayer.ProjectionKind): Boolean = false

    /**
     * The projection of the video this renderer draws, or null for a flat one, and the viewer's
     * view into it (#460). Told on attach, at every open, at every change of the video track and
     * on every change of the view, like [setTransform]. A renderer that projects draws the view
     * when [projection]'s kind is one [projects] answers true for and the view is
     * [io.github.yuroyami.kiteplayer.SphericalView.projected], and the flat picture otherwise.
     * Defaulted, so a renderer that draws only flat pictures keeps compiling and keeps drawing them.
     */
    public fun setProjection(
        projection: io.github.yuroyami.kiteplayer.VideoProjection?,
        view: io.github.yuroyami.kiteplayer.SphericalView,
    ) {}

    /**
     * True when this renderer draws a stereo 3D picture as a red and cyan anaglyph (#697), the
     * left eye's view in red and the right eye's in cyan. The engine asks for it only under
     * [io.github.yuroyami.kiteplayer.Stereo3dMode.Anaglyph], and on a renderer that answers false
     * shows the primary eye instead and warns
     * [io.github.yuroyami.kiteplayer.PlaybackWarning.Stereo3dModeUnavailable]. Defaulted to false.
     */
    public val drawsAnaglyph: Boolean get() = false

    /**
     * True when this renderer composes a Dolby Vision frame from [VideoFrame.dolbyVision] in its
     * shader (#459). The decoder then hands such frames over uncomposed, which saves the CPU
     * composition of every frame. False, the default, gets frames that are already HDR10.
     */
    public val composesDolbyVision: Boolean get() = false

    /**
     * The stereo layout to draw as an anaglyph, or null to draw the picture as it comes (#697).
     * Told on attach, at every open, at every change of the video track and of the mode, like
     * [setProjection]. The engine passes a layout only to a renderer whose [drawsAnaglyph] is true,
     * and only for a [io.github.yuroyami.kiteplayer.Stereo3dArrangement.SideBySide] or
     * [io.github.yuroyami.kiteplayer.Stereo3dArrangement.TopBottom] picture, which then arrives
     * whole, both views in it, cropped only by its container. The renderer takes each eye's half,
     * swapped when the layout is inverted, and fits the anaglyph as it would fit one eye.
     * Defaulted, so a renderer that draws no anaglyph keeps compiling.
     */
    public fun setAnaglyph(layout: io.github.yuroyami.kiteplayer.Stereo3dLayout?) {}

    /**
     * The frame rate the video that plays states in its file, or null when it states none, is a still
     * picture, or nothing plays (#1400). Told when an item opens, before its first frame, when the
     * picture changes to another track, and when a renderer is attached. The playback speed is not in
     * it. A renderer that asks its display for a refresh rate can then ask before the first picture.
     */
    public fun setContentFrameRate(framesPerSecond: Double?) {}

    /** Composited above the video. Replaced wholesale rather than diffed. */
    public suspend fun setOverlay(overlay: SubtitleOverlay?)

    /**
     * Playback ended and the last picture stays on screen (#598). The engine calls this once the
     * status settles at `Ended`, or at `Failed` while the picture is kept. It is not called on a
     * pause, between the items of a queue, or on a stop, where [clearPicture] comes instead. A
     * renderer that asked the display for a frame rate withdraws the request here. Defaulted to
     * nothing. A renderer that wraps another forwards it, as it forwards [clearPicture].
     */
    public fun playbackEnded() {}

    /**
     * No picture plays any more, so the one on screen must go.
     *
     * The engine calls this when a picture stops and nothing takes its place: the picture is
     * turned off while the sound plays, an item with no picture opens, an open fails, the player
     * stops, or this renderer is attached while no picture plays. The renderer forgets the frame it
     * shows and any frame it accepted but has not drawn yet, and shows its background from then on,
     * with the subtitle overlay still drawn over it, until the next [present] brings a picture
     * back. An item that ended, or failed while it played, is not told, so its last picture stays,
     * as in other players.
     *
     * Never called while a [present] is running. The default does nothing, so such a renderer keeps
     * its last picture on screen.
     */
    public fun clearPicture() {}

    /**
     * Surface loss, surface return, refresh changes, colour limits, hard failure.
     *
     * The engine collects this feed. [RendererEvent.SurfaceLost] and [RendererEvent.Failed] become
     * warnings, and a failed renderer is detached. [RendererEvent.FrameFailed] is a warning too, and
     * the renderer stays. [RendererEvent.ToneMapEngaged] is what lets
     * `PlaybackWarning.HdrToneMapped` fire, since only the renderer knows whether it actually tone
     * mapped, and [RendererEvent.ColorApproximated] becomes `PlaybackWarning.ColorApproximated`.
     * [RendererEvent.VsyncChanged] reaches the running schedule, [RendererEvent.FramePresented]
     * becomes a player event when frame events are on, and [RendererEvent.SurfaceAvailable] brings
     * the picture of a paused player again to a renderer whose [redrawsHeldPicture] is false.
     *
     * Emitting is optional. A renderer that cannot draw refuses the frame instead, which the
     * schedule counts as refused and carries on from, so a silent feed costs only the chance to
     * report why.
     *
     * A feed that replays to a new collector may replay surface state, such as
     * [RendererEvent.SurfaceLost], but a replayed [RendererEvent.Failed] is an earlier attach's: the
     * engine ignores one that reaches it from the replay before it has handed this renderer a frame
     * (#596). A renderer that wants both keeps its surface state in a `StateFlow` and sends failures
     * on a feed with no replay.
     */
    public val events: Flow<RendererEvent>

    /**
     * The surface this renderer draws into, in PHYSICAL pixels, or null when it cannot say.
     *
     * Subtitles are the reason this exists. Text rasterised on a canvas the size of the VIDEO and
     * then stretched to the surface is text resampled once before it is ever seen: an 800p film on
     * a 1125 pixel tall phone drew 40 pixel glyphs and scaled them up by 1.4, which is the soft,
     * pixellated lettering every other player avoids by rasterising at the size it will actually
     * draw at. A renderer that answers here gets its text drawn at 1:1 instead.
     *
     * The engine lays the overlay out for this size, rule 2 of docs/subtitle-placement.md. Null
     * makes it lay out for the picture's display size, turned upright, which suits a renderer whose
     * output is the picture itself. A renderer that draws bars of its own must answer, or the
     * picture-shaped overlay is stretched over an output of another shape. The engine reads this
     * on its subtitle passes, never per frame, and lays the overlay out again when it changes.
     */
    public val outputSize: io.github.yuroyami.kiteplayer.VideoSize? get() = null

    /**
     * True when this renderer, on the display it draws to now, shows HDR as HDR under
     * [io.github.yuroyami.kiteplayer.HdrPolicy.Auto], rather than tone mapping it (#447). The
     * engine reads it when it chooses an adaptive stream's variant, so an HDR display gets the HDR
     * version and a standard one the SDR version. Defaulted to false, for a renderer that always
     * tone maps.
     */
    public val showsHdr: Boolean get() = false

    /**
     * True when this renderer draws the picture it holds again by itself after a change of its
     * look: scale mode, adjustments, framing, the view into a 360 degree video, render quality or
     * the subtitle overlay. False makes the engine decode the held picture once more after such a
     * change while the player is paused or ended, so the change shows at once rather than with the
     * next frame (#463). Read at each
     * change, so the answer may follow the picture: Android's renderers answer false while a
     * MediaCodec frame shows, because it goes to the Surface and leaves no copy, and the surface
     * renderer answers true while a software picture it keeps shows (#541). Defaulted to true, for
     * a renderer that keeps its picture.
     */
    public val redrawsHeldPicture: Boolean get() = true

    /**
     * True when a new zoom, pan or forced aspect shows on the held picture with no new frame, so the
     * engine decodes nothing for it (#1398). Android's view answers true where it moves and scales the
     * Surface itself. Read at each change, as [redrawsHeldPicture], which is the default. A turn or a
     * mirror still follows [redrawsHeldPicture].
     */
    public val framesHeldPicture: Boolean get() = redrawsHeldPicture

    /**
     * Frames this renderer handed to the display that the display never showed, or null when it
     * cannot tell (#139). Zero means none was lost. Null means the platform gives no report for
     * each frame, so a loss would go unseen. The engine shows it as `PlaybackStats.lostFrames`.
     * Defaulted to null, for a renderer that cannot tell.
     */
    public val lostFrames: Long? get() = null

    /**
     * A small copy of the picture this renderer took last, [columns] by [rows] points spread evenly over it, for a frame
     * whose own [VideoFrame.sampledRgba] is null (#1668). Asked some times a second, right after [present], while an app
     * listens to [io.github.yuroyami.kiteplayer.KitePlayer.pictureColors]. Null, the default, when it cannot read the
     * picture. The copy holds the picture alone, without bars, subtitles and picture controls.
     */
    public suspend fun sampleShown(columns: Int, rows: Int): ShownSample? = null
}

/** What [VideoRenderer.sampleShown] gives (#1668). */
public class ShownSample(
    /** Four bytes for each point, red, green, blue and 255, row after row from the top. */
    public val rgba: ByteArray,
    /** True when the copy has the file's own mirror and turn already. */
    public val isTurned: Boolean = false,
    /** True when the edges that the file cuts away are not in the copy. */
    public val isCropped: Boolean = false,
)

/** What a renderer reports about itself on [VideoRenderer.events]. */
public sealed interface RendererEvent {
    /** The surface went away. Playback continues without picture. */
    public data class SurfaceLost(val detail: String) : RendererEvent

    /**
     * The renderer can draw now, and could not before: the surface is there, or the view got a size
     * or grew larger than the picture it was given. A paused player hands its picture over again
     * when the renderer does not keep it (#1501).
     */
    public data object SurfaceAvailable : RendererEvent

    /** The display's refresh interval changed, for example the window moved to another monitor. */
    public data class VsyncChanged(val intervalNanos: Long) : RendererEvent

    /**
     * A frame reached the display, or the closest thing this renderer can observe; [exact] says
     * which. Exact comes from the platform's own report (Metal's presented handler, MediaCodec's
     * rendered listener); best effort is the renderer's clock right after its blit.
     */
    public data class FramePresented(val pts: Pts, val atNanos: Long, val exact: Boolean) : RendererEvent

    /**
     * This renderer rolled HDR off to standard dynamic range to show it.
     *
     * Published by the renderer that DID it, at the moment it did, and by no one else. A renderer
     * that hands HDR to a display able to present it publishes [HdrShown] instead. This is an event
     * rather than something the engine derives from the stream's metadata, because only the renderer
     * knows which of those two happened. The engine turns the first one per open into
     * [io.github.yuroyami.kiteplayer.PlaybackWarning.HdrToneMapped] and ignores the rest.
     *
     * [transfer] is the SOURCE transfer that was rolled off, `PQ` or `HLG`, carried rather than
     * re-derived so a mid-stream transfer change cannot be misreported.
     *
     * [streamIndex] defaults to -1, meaning "this renderer does not track streams": it is handed
     * frames and has no index to quote. The engine fills in the video stream it is feeding. A
     * renderer that genuinely knows may say so, and its answer is used as given.
     */
    public data class ToneMapEngaged(val transfer: String, val streamIndex: Int = -1) : RendererEvent

    /**
     * This renderer showed HDR as HDR, with the source transfer [transfer], on a display that can
     * show [headroom] times the brightness of standard range white. The engine turns it into
     * [io.github.yuroyami.kiteplayer.VideoDynamicRange.High]. A renderer repeats it while it lasts,
     * as it repeats [ToneMapEngaged].
     */
    public data class HdrShown(val transfer: String, val headroom: Float) : RendererEvent

    /**
     * This renderer showed a frame's colour only approximately, because of a limit of its own
     * conversion: HDR without tone mapping, or a matrix it cannot apply. [detail] says which.
     *
     * The engine turns the first one of each [detail] per open into
     * [io.github.yuroyami.kiteplayer.PlaybackWarning.ColorApproximated] and ignores the rest, so a
     * renderer may publish it on every such frame.
     */
    public data class ColorApproximated(val detail: String) : RendererEvent

    /**
     * The flash guard is on and the pictures that come next show with no guard, for the reason in
     * [detail] (#1402). The engine turns the first one of each [detail] of an item into
     * [io.github.yuroyami.kiteplayer.PlaybackWarning.FlashGuardUnavailable].
     */
    public data class FlashGuardLost(val detail: String) : RendererEvent

    /**
     * One picture, or one subtitle image, could not be drawn, and [detail] says why. The renderer
     * is fine and wants the next picture, so the engine keeps it and warns
     * [io.github.yuroyami.kiteplayer.PlaybackWarning.FrameNotDrawn] once for each [detail] of an
     * item (#1391). A renderer may publish it for every such picture.
     */
    public data class FrameFailed(val detail: String) : RendererEvent

    /**
     * The renderer failed in a way it cannot recover from. One picture that did not draw is a
     * [FrameFailed], and a Surface that went away is a [SurfaceLost].
     *
     * The engine DETACHES it and carries on without a picture, warning
     * `PlaybackWarning.RendererFailed` as it does. It does not build a replacement: there is no
     * software renderer for the engine to fall back to, because a renderer owns a surface the
     * application gave it and only the application can supply another. Attaching a new one is
     * therefore the application's move, and it is legal at any time.
     */
    public data class Failed(val detail: String) : RendererEvent
}

/**
 * What to draw above the video, in output pixels.
 *
 * Subtitles are laid out for the output size, not scaled with the video, so this changes when the
 * viewport changes rather than on every frame. [contentHash] lets a renderer skip re-uploading an
 * unchanged overlay, which is the usual case: plain subtitles change about once a second and frames
 * arrive sixty times a second. A typeset scene changes with each frame while a part of it moves. An
 * image that did not change then has the same [RgbaBitmap] instance as before, and a renderer keeps
 * what it made of it (#1378).
 *
 * An image of a typeset scene has one colour, and its [RgbaBitmap.coverage] holds it with one byte for
 * each pixel. A renderer that can tint a texture of one channel uploads a quarter of the bytes. One that
 * reads [RgbaBitmap.pixels] gets the same image as premultiplied RGBA and needs to know nothing of it.
 *
 * A renderer maps the rectangle of [viewportWidth] by [viewportHeight] onto its whole output, each
 * axis on its own, and draws it unturned above the picture and its bars: rule 1 of
 * docs/subtitle-placement.md.
 */
public class SubtitleOverlay(
    public val images: List<OverlayImage>,
    public val viewportWidth: Int,
    public val viewportHeight: Int,
    public val contentHash: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SubtitleOverlay) return false
        return images == other.images &&
            viewportWidth == other.viewportWidth &&
            viewportHeight == other.viewportHeight &&
            contentHash == other.contentHash
    }

    override fun hashCode(): Int {
        var result = images.hashCode()
        result = 31 * result + viewportWidth.hashCode()
        result = 31 * result + viewportHeight.hashCode()
        result = 31 * result + contentHash.hashCode()
        return result
    }

    override fun toString(): String =
        "SubtitleOverlay(images=$images, viewportWidth=$viewportWidth, " +
            "viewportHeight=$viewportHeight, contentHash=$contentHash)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        images: List<OverlayImage> = this.images,
        viewportWidth: Int = this.viewportWidth,
        viewportHeight: Int = this.viewportHeight,
        contentHash: Long = this.contentHash,
    ): SubtitleOverlay = SubtitleOverlay(
        images = images,
        viewportWidth = viewportWidth,
        viewportHeight = viewportHeight,
        contentHash = contentHash,
    )
}

/** One image of a subtitle overlay, with its top left corner at [x] and [y] in output pixels. */
public data class OverlayImage(
    val x: Int,
    val y: Int,
    val bitmap: RgbaBitmap,
)
