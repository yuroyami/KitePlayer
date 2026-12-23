# Writing a drawing of your own

A drawing is a class that implements `Visualization`. Its `draw` runs on a Compose `DrawScope` once
a frame, with the sound of that moment in a `VizRenderState`. The library's own drawings are the
same interface. The parts you build one from are marked `@AudioVizAuthoringApi`, because they change
more often than the rest, so a file that uses them opts in.

## Showing it

```kotlin
val viz = rememberAudioVizState(player, drawings = { VizCatalog.create() + Wreath() })
```

`drawings` is a function that makes the drawings. It replaces the built-in list, so it can also leave
some of them out. The director chooses among what it returns, and `AudioVizBrowser` calls it again
for its tiles. So it must make new instances on every call, because a drawing keeps what it has drawn,
and each drawing needs a name of its own. `AudioVizState(player, drawings = ...)` takes the same
function.

`AudioVizState.frame` is the analysis behind the picture, for a level meter beside it.

## A whole drawing

This is `Wreath` from the sample application, a ring of the spectrum with echoes that twist outwards.
Every build compiles it, in `kiteplayer-sample-shared`.

```kotlin
/**
 * A drawing of the sample's own: a wreath of the spectrum whose echoes are carried outwards and
 * twisted. docs/audioviz-custom-drawings.md explains it line by line.
 */
@OptIn(AudioVizAuthoringApi::class)
class Wreath : Visualization {
    override val name: String = "Wreath"
    override val bucket: VizEnergy = VizEnergy.Mid

    // What lies under it and over it.
    override val ground: Ground = Ground(GroundKind.Fog, dim = 0.5f)
    override val detail: Detail = Detail(DetailKind.Specks, strength = 0.4f)

    // How its last frame comes back: bent per pixel, and kept for longer in calm music.
    override val warp: WarpSpec = WarpSpec("float2 warpField(float2 uv) { return float2(-uv.y, uv.x) * (0.3 + uBass); }", 0.01f, 0.03f)
    override val moodSpec: MoodSpec = MoodSpec(calmTrail = 0.93f, livelyTrail = 0.86f)

    private val gestures = Gestures()
    private val mesh = TriangleMesh(maxVertices = 2048)
    private var turn = 0f
    private var swell = 0f

    override fun reset() {
        gestures.reset()
        turn = 0f
        swell = 0f
    }

    /** The echoes grow by the loudness, and stand still in a pause or a silence. */
    override fun echo(state: VizRenderState): EchoFrame = EchoFrame(zoomX = 1f + 0.012f * state.frame.level * state.motionScale * state.frame.audible)

    override fun DrawScope.draw(state: VizRenderState) {
        gestures.update(state)
        // Everything that moves by itself counts heard seconds, so a pause holds it.
        turn += state.stepSeconds * state.paced(0.5f) * state.motionScale
        swell = (swell - state.stepSeconds * 3f).coerceAtLeast(gestures.kick * state.motionScale)
        val bands = state.frame.bands
        if (bands.isEmpty()) return
        val reach = size.minDimension * (0.26f + 0.03f * swell)
        mesh.clear()
        for (index in 0 until PETALS) {
            // Mirrored, so the two ends of the spectrum meet.
            val at = abs(index * 2 - PETALS) * (bands.size - 1) / PETALS
            val angle = turn + index * 2f * PI.toFloat() / PETALS
            val out = reach * (1f + 0.7f * bands[at])
            // The flash guard speaks through lightScale: every light goes through it.
            val light = (0.25f + 0.75f * bands[at]) * state.lightScale
            val colour = state.palette.cycled(index / PETALS.toFloat(), alpha = light).toArgb()
            mesh.streak(
                center.x + cos(angle) * reach, center.y + sin(angle) * reach,
                center.x + cos(angle) * out, center.y + sin(angle) * out, size.minDimension * 0.008f, colour,
            )
        }
        drawMesh(mesh, BlendMode.Plus)
    }

    private companion object {
        const val PETALS = 72
    }
}
```

What its parts do:

- `bucket` says how busy the drawing is, so the director can match it to the music.
- `ground` is a field drawn under everything, and `detail` is a fine texture over everything.
- `warp` bends the last frame as it comes back. It is a piece of shader code that answers how far each
  pixel shifts, and it can read the music. Declare it as a value, not with a getter, because the shader
  behind it is compiled once.
- `moodSpec` gives settings for calm and for lively music, here how much of the last frame stays.
- `echo` says how the last frame returns as a whole: grown, turned or moved.
- `Gestures` turns the detected hits and sections into values that fire once. Update it once a frame.
- `TriangleMesh` collects many small shapes into one draw call.

## Rules the picture depends on

- Move things by `stepSeconds`, never by a fixed step. It is zero in a pause and in a silence, so the
  picture stands still when the sound does, and it makes the speed the same on every display.
- Multiply movement by `motionScale`. It is small under reduced motion.
- Multiply every light by `lightScale`. The flash guard speaks through it.
- Forget everything in `reset`. It is called when the drawing is shown.

## Flashes

Nothing checks a drawing of your own for flashes. The library's drawings are measured in their finished
picture, and [the flash policy](audioviz-rendering-api.md) is stated for them alone. The guard lowers
`lightScale` when the shared light would change too often. It cannot see a light that ignores
`lightScale`, or shapes that jump. Keep to three flashes a second at most, use no flashing red, and
do not tell your users that the visualiser is safe for people with photosensitive epilepsy.
