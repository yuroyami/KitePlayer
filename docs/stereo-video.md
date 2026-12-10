# Stereo 3D video

This document is the design for issue #697. It states the public API, what the player does with a
stereo 3D video, and which renderers draw what. The shape is the one the owner decided in the
issue. Where building it changes a detail, the detail here is the one that was built.

## What a stereo 3D file says

A stereo 3D video holds the views of two eyes in each picture, and the file says how:

- **Side by side**: the left eye's view in the left half and the right eye's in the right half.
- **Top and bottom**: the left eye's view in the top half and the right eye's in the bottom half.
- **Multiview**: each eye's view as a picture of its own, as in MV-HEVC, the format of Apple's
  spatial video.

Either of the first two can be **inverted**, with the right eye's view where the left one's would
be, and a file can name a **primary eye**, the one to show in 2D. An MP4 or MOV file says all this
in its stereoscopic video box (`st3d`) or Apple's video extension box (`vexu`), and a Matroska file
in its track's `StereoMode`. A 360 degree video can be stereo too, with each eye's view a whole
equirectangular picture.

A player that does not read this draws both views squeezed into one picture.

## What KiteFFmpeg gives

KiteFFmpeg 0.7.0, which this repository pins, reports each video stream's layout as `stereo3d`, a
`Stereo3D` with FFmpeg's packing type, the inverted flag, which views the stream holds and the
primary eye. FFmpeg reads it and splits nothing, so the player needs no FFmpeg change.

The player maps FFmpeg's packing types like this:

| FFmpeg | `Stereo3dArrangement` |
|---|---|
| side by side | `SideBySide` |
| top and bottom | `TopBottom` |
| frame sequence, and an unspecified packing of an HEVC stream | `MultiView` |
| checkerboard, quincunx, lines, columns, any other unspecified packing | `Other` |
| monoscopic, or a stream that holds one view only | no layout |

The vendored FFmpeg decodes only the base view of MV-HEVC unless asked for more, so a spatial video
already shows one eye, and `MultiView` is a label only.

## Public API

```kotlin
/** What the player shows of a stereo 3D video (#697). */
public enum class Stereo3dMode { PrimaryEye, LeftEye, RightEye, AsStored, Anaglyph }

/** How a video track's pictures hold the views of two eyes, as its file states it (#697). */
public class Stereo3dLayout(
    public val arrangement: Stereo3dArrangement,
    public val inverted: Boolean = false,
    public val primaryEye: StereoEye? = null,
)

public enum class Stereo3dArrangement { SideBySide, TopBottom, MultiView, Other }
public enum class StereoEye { Left, Right }

public class TrackInfo(
    // ... added last
    public val stereo3d: Stereo3dLayout? = null,
)

public class PlayerSnapshot(
    // ... added last
    public val stereo3dMode: Stereo3dMode = Stereo3dMode.PrimaryEye,
)

public class KitePlayer {
    public fun setStereo3dMode(mode: Stereo3dMode)
}

public sealed class PlaybackWarning {
    /** The player shows the primary eye in place of [mode], for the reason [detail] gives. */
    public data class Stereo3dModeUnavailable(val mode: Stereo3dMode, val detail: String) : PlaybackWarning()
}
```

The name is `Stereo3dMode` because `StereoMode` is already the audio setting.

`Stereo3dLayout` is a plain class, as CONTRIBUTING's value-type rules ask of a type that can grow.
The enums and the sealed case cannot grow, so the warning stays a data class on
`data-class-allowlist.txt`, as every warning does.

An application reads whether the video that plays is stereo from
`state.tracks.selectedTrack(TrackKind.Video)?.stereo3d`, and offers the choice only then. The
setting applies to every item from now on and changes nothing for a video with one view. Java calls
`getPlayer().setStereo3dMode(...)`. The web worker's player has the same call, and its messages
carry the track's layout, the snapshot's mode and the warning both ways.

## What the player does

### One eye

`PrimaryEye`, the default, shows the eye the file names, or the left one when it names neither.
`LeftEye` and `RightEye` show that eye whatever the file names. The player cuts the picture to that
eye's half before anything else draws it:

- The half is taken from the picture that is left after the container's own crop
  (`PictureCrop`), so a stereo picture with a cropped border loses the border and then half of
  what is left.
- An inverted layout takes the other half.
- The cut comes before the fit, the zoom, the turn and the mirror, and before a 360 degree
  picture is mapped onto the sphere, so a top and bottom 360 degree video shows one eye's whole
  sphere in the spherical view.

The cut is a crop on each decoded frame, so every renderer that honours `VideoFrame.crop` shows one
eye with no change of its own, as the owner asked. The engine asks for it by handing the video
decoder a copy of the stream whose `stereo3d` names the eye to show as its `primaryEye`, or whose
`stereo3d` is null when the whole picture is wanted. A decoder takes the crop and the size of each
frame from two helpers in the `spi` package, which every decoder of this repository calls:

```kotlin
/** The container's crop, then the half of [stored] that holds the eye [stereo3d] names, or the left one. */
public fun PlayerStreamInfo.frameCrop(stored: VideoSize): PictureCrop?

/** [stored] with its pixel aspect stretched back when that eye was packed at half its size. */
public fun PlayerStreamInfo.frameSize(stored: VideoSize): VideoSize
```

Working from each frame's own size, not the stream's, keeps the cut right when a stream changes
size as it plays, as an adaptive stream does. A decoder written outside this repository that does
not call them shows the whole picture, which is what every decoder showed before.

### Half and full packing

A file does not say whether each view was squeezed to half the picture or kept at its own size, and
both kinds are common: a "half side by side" 1920 by 1080 film holds two 960 by 1080 views, each
meant to be stretched back to 16:9, while a "full side by side" film holds two whole 16:9 views in a
3840 by 1080 picture. The player decides from the shape of the whole picture, as other players do:

- Side by side is half packed when the whole picture is narrower than 2.5 times its height, and
  each eye is then stretched to twice its width.
- Top and bottom is half packed when the whole picture is wider than 1.5 times its height, and each
  eye is then stretched to twice its height.

The stretch is a pixel aspect on the frame's size, so the fit, the zoom and the subtitles all see
the eye at the aspect it was filmed at. A 360 degree picture is mapped onto the sphere by its
coordinates, so the stretch changes nothing there. Both kinds are fixtures in the tests.

### As stored

`AsStored` draws the whole picture, both views, as every player did before this issue.

### Anaglyph

`Anaglyph` draws both views in one picture for red and cyan glasses: the left eye's view in red
and the right eye's in cyan, through Dubois' least-squares matrices, which keep more of the colour
than a plain channel split. It is a renderer's work, because it reads two places of the picture for
each pixel it draws. Two members join `VideoRenderer`, both defaulted, so every renderer keeps
compiling:

```kotlin
public interface VideoRenderer {
    // ...
    /** True when this renderer draws a stereo 3D picture as a red and cyan anaglyph. False by default. */
    public val drawsAnaglyph: Boolean get() = false

    /** The stereo layout to draw as an anaglyph, or null to draw the picture as it comes. */
    public fun setAnaglyph(layout: Stereo3dLayout?) {}
}
```

When the mode is `Anaglyph`, the selected track is side by side or top and bottom, and the attached
renderer's `drawsAnaglyph` is true, the engine hands the decoder the whole picture and tells the
renderer the layout, on attach, at every open, at every change of track and at every change of
mode. Otherwise it tells the renderer null. On a renderer that draws no anaglyph the player shows
the primary eye and warns `Stereo3dModeUnavailable` once for each item and renderer.

The reference for the colours is the `ffmpeg` command line's `stereo3d=sbsl:arcd` filter, the same
matrices, used as a test oracle.

Which renderers draw it:

- `KiteVideo` where Compose draws with Skia (the desktop JVM, iOS and macOS), through a runtime
  shader with FFmpeg's coefficients, on the encoded values as FFmpeg blends them. The eye's shape,
  stretch included, comes from the same helpers the decoders cut one eye with. Tested on the
  desktop JVM only. In the spherical view it maps the left eye alone, with no anaglyph.
- No other renderer yet: `KiteVideo` on Android (its runtime shader needs Android 13 and a device
  to test on), the Metal and Core Graphics renderers, the Android GL renderers, the AWT canvas and
  the web renderer all show the primary eye and warn.

### A video that is not stereo

A track with no layout, and a `MultiView` or `Other` one, is drawn exactly as before in every mode.
`Anaglyph` on such a track warns nothing.

### A change of mode while a video plays

A one-eye cut is made as each frame leaves its decoder, so a change of mode that changes the cut
takes the picture through its decoder again, from the keyframe before the position, through the
same in-place rebuild a change of video track uses: no reopen, and the sound goes on. A change that
leaves the cut as it was, such as `PrimaryEye` to `LeftEye` on a file whose primary eye is the left
one, costs nothing.

### What applies and what does not

- The picture controls, HDR tone mapping, the flash guard and the subtitles apply to one eye as to
  any picture. The subtitles are laid out over the eye that is shown.
- `TrackInfo.videoSize` stays the whole stored picture, both views included, because it reports
  what the file holds. `PlayerSnapshot.videoSize` and `shownAspect` give the eye that is shown,
  stretched back when it was packed at half its size.
- `captureFrame` returns the frame as the decoder gave it, both views in its pixels, with the
  frame's `crop` naming the eye that is shown, as for any cropped picture.

## True stereo output, later

A headset or a visionOS window shows each eye its own view. Nothing here builds that, and the model
is kept able to describe it:

- A later `Stereo3dMode` case asks for both views to be shown apart, and a renderer capability like
  `drawsAnaglyph` says which renderers can. The engine's rule is the same: hand the whole picture
  and the layout to a renderer that can, and fall back to the primary eye with a warning elsewhere.
- `Stereo3dLayout` is a plain class, so it can gain what a headset needs from the file, such as the
  distance between the lenses, the disparity adjustment that places the screen's depth and the
  field of view, which KiteFFmpeg's `Stereo3D` already reports, without a binary break.
- MV-HEVC's second view needs FFmpeg's multiview decoding, which the vendored FFmpeg has and the
  player does not ask for yet.

## Tests

`ffmpeg` 6.1 writes Matroska's `StereoMode` from the stream tag `stereo_mode`, and an MP4 `st3d`
box when a stream with a stereo layout is copied into MP4 with `-strict unofficial`.
`scripts/testmedia.sh` makes the fixtures in `testmedia/stereo/`:

- a side by side Matroska clip, half packed, its left view and right view in two flat colours with a
  mark in each, so a test can tell the two eyes apart and see a stretch;
- a side by side Matroska clip, full packed, the same views at their own size;
- a top and bottom 360 degree MP4 clip, each eye's view the equirectangular bands of
  `testmedia/spherical/`, the right eye's in other colours;
- the same pictures with no tag.

The tests:

- in `kiteplayer-core`, the two helpers' crops and sizes, worked out by hand, for each arrangement,
  inverted or not, half or full packed, with and without a container crop (`StereoFramesTest`);
- in `kiteplayer-ffmpeg`, that the FFmpeg backend reports each fixture's layout and an untagged clip
  none, and that the whole player lists the layout on the video track;
- in `kiteplayer-compose-video` on the JVM, golden pixel checks through the whole player: the half
  packed clip shows the left eye stretched to the whole width, the right eye under `RightEye`, both
  under `AsStored`, and the snapshot gives the eye's size; `Anaglyph`, which this renderer does not
  draw, shows the primary eye and warns once; the full packed clip shows its left eye at its own
  size; the 360 degree clip shows one eye's bands in the spherical view, and the other eye's under
  `RightEye`; and an untagged clip draws whole, as before (`StereoPlaybackTest`);
- the anaglyph on each renderer that draws it, compared with `stereo3d=sbsl:arcd`: for
  `KiteVideo` on the desktop JVM, against the first picture of the half packed clip that
  `scripts/testmedia.sh` runs through that filter into `stereo/sbs-half-arcd.rgb`; and in
  `kiteplayer-ffmpeg`, that a renderer which draws none gets the primary eye and one warning.

## The order of the work

1. This design and the public declarations, with their ABI dumps and the web worker's messages.
   Nothing draws differently yet.
2. The layout from KiteFFmpeg's stream info to the track, with the fixtures.
3. The one-eye cut in the engine and the decoders, with its tests. The FFmpeg decoder and the
   Android MediaCodec decoder both cut; only the first is tested here, because the MediaCodec path
   runs on a device.
4. The anaglyph on each renderer that can draw it, one at a time. `KiteVideo` on Skia is done;
   the Metal renderer and the Android ones need a Mac or a device to build and test on.
