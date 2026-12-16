# Rendering, motion and flash limits

This contract implements "Rendering and accessibility" and "Flash limits" in the
[audio visualiser standard](audioviz-standard.md). It says how a trail fades, what holds the
finished picture to the flash policy, and what a viewer can turn down or turn off.

## A trail is a half life

A drawing declares its trail as the share of the picture that survives one sixtieth of a second,
which is how the drawings were authored. `Visualization.trailHalfLifeAt(mood)` gives the same
number as a time, and the surface fades by `2^(-dt / half life)`.

- At sixty frames a second nothing changes. At any other rate the drawing now fades at the same
  rate in seconds. Before this, a 120 Hz screen held every trail twice as long as a 60 Hz one.
- The zoom, spin and drift of the trail were already applied per second rather than per frame.
- The standard's ordinary range is 50 to 250 ms, as judgement rather than as a limit. Patterns can
  choose shorter edge smears or longer exposures. Ocean Mist keeps its live waveform outside the
  feedback buffer and exposes the background trail as a control; it also owns the optional stereo
  traces previously shown by Scope. `TrailHalfLifeTest` prints the catalogue's half lives and fails
  only on a trail that cannot survive one frame or that holds the picture for seconds.

## Odyssey, a ringed planet

`Odyssey` is a gas giant with a ring, seen from a fixed view and drawn by one shader with exact
sphere and plane tests. Each pixel's line of sight meets the planet, the ring plane, or nothing.

- The planet sits at the right edge. Its bright limb enters from the bottom and leaves through
  the right edge.
- The view looks down on the ring a little, so the ring shows as a loop. Its far side runs along
  the top of the view and passes behind the planet. Its near side crosses in front of the planet
  lower down. The loop turns at the left edge.
- A narrow sliver of dark sky lies between the two sides of the loop. The planet's limb closes it
  on the right.
- Each screen shape has its own pose: ultra wide, wide, square and portrait. A portrait screen
  shows part of the loop, and its upper left stays clear of the planet.
- The planet does not move, so the music has fixed places to show. Each belt of latitude is one
  band's past, twelve seconds of it. Eddies warp the belts and fine streaks run along the flow.
  The low quality path drops both. The newest column sits on a lit meridian in view and streams
  away from it on both sides. The broad cloud pattern of neighbouring belts drifts the other way.
- The ring has a fixed material: an even band of many fine ringlets with thin gaps between them,
  and one dark division near the outer edge. The tint moves between cream and pale lilac.
  Ringlets narrower than a pixel blend into their mean.
- The ring's 64 ringlets, one per band, set part of its density. A ringlet louder than the rest
  of the spectrum shines and a quieter one dims, so a loud beat moves light around the ring
  rather than lifting all of it. A low hit sends one wave across the
  ring in 0.7 seconds, with a shallow trough behind the crest. The highs light a few fixed glints
  on the ring's edges.
- The ring's shadow lies on the clouds, and the planet's shadow lies across the ring with a soft
  edge.
- The forms are the sun's place, published through `Visualization.forms`. A drop eases the sun to
  Sunrise over eight heard seconds. A section swings it between Sunrise and Eclipse. A breakdown
  takes it to Shadow. A drop also lifts the sunlight by a quarter for a few seconds. A morph leans
  the pole a little, and reduced motion holds the pose.
- A birth seeds a storm: an eddy in a cloud memory field of 96 by 48 cells, in the loudest low
  belt. The storm drifts with its belt and fades over seconds.
- Under the Artist palette the planet is umber, amber and pale gold on a near-black sky, and the
  ring is a neutral ice. Under any other palette the planet takes the palette's ramp and the ring
  stays a neutral ice.
- Light follows the long loudness, never the beat. The planet keeps 35 percent of its sunlight in
  a silence. The night side keeps a faint light off the ring. A thin warm rim of atmosphere lies
  along the lit limb.

## Flat preset catalogue

`VizCatalog.create()` returns independent preset instances in one flat display order.
`AudioVizBrowser` shows that same order as a searchable adaptive preview grid. There are no
preset categories, category headers or grouped-catalogue entry points.

The catalogue has 15 drawings on desktop, iOS and Android 13 and newer. On older Android it has 12,
because Alchemy, Pipe and Odyssey need runtime shaders and have no stand-in. The first 10 are the
library's own: Bars, Ocean Mist, Twin Bloom, Contour, Alchemy, Pipe, Thin Ice, Glitch, Odyssey and
Night Drive. The last 5 are ports of browser visualisers, each faithful to its original and credited
below. Each port's class documentation carries the full credit and a list of every way it differs
from the original.

| Drawing | Original | Author | Where | Licence as found |
| --- | --- | --- | --- | --- |
| Silk | Silk (codevember, day 21) | Matt DesLauriers | [page](http://mattdesl.github.io/codevember/21.html), [code](https://github.com/mattdesl/codevember) | MIT |
| Lines | Lines | Silvio Paganini (FLUUUID) | [page](https://labs.fluuu.id/lines/), [code](https://github.com/fluuuid/labs) | ISC, declared in `package.json` |
| Honeycomb | Soundcloud Visualizer | Michael Bromley | [page](https://www.michaelbromley.co.uk/experiments/soundcloud-vis/), [code](https://github.com/michaelbromley/soundcloud-visualizer) | MIT |
| Fracture | Vissonance: Fracture | Tariq Soliman | [page](https://tariqksoliman.github.io/Vissonance/), [code](https://github.com/tariqksoliman/Vissonance) | MIT |
| Iris | Vissonance: Iris; the dots of Audible Visuals: Wavy Spiral, in Iris's rings | Tariq Soliman; Sonia Boller | [page](https://tariqksoliman.github.io/Vissonance/), [code](https://github.com/tariqksoliman/Vissonance); [page](https://soniaboller.github.io/audible-visuals/), [code](https://github.com/soniaboller/soniaboller.github.io) | MIT; Apache 2.0 text in the older [audible-visuals](https://github.com/soniaboller/audible-visuals) repository, copyright line left blank |

Iris began as a port of Vissonance's Iris, with the Wavy Spiral dots in its rings and Kaleidoscope,
this library's own drawing, as its petals. It is now redrawn as fibre tissue, and the row above keeps
its origin. Silk once carried the
stage of Fluctus, another of this library's own drawings, and the name Fluctus still opens Silk.

The category contract has been removed: custom `Visualization` implementations no longer declare
`family`; `VizFamily` and `VizCatalog.byFamily()` are no longer exposed. Clients that used those
APIs should use `VizCatalog.create()` and the preset's own `name`. This is an intentional source
and binary compatibility change. Musical energy metadata remains for the automatic director;
it is not a picker grouping.

## Continuous forms and landscape travel

The flat catalogue includes the Night Drive musical landscape below. Its internal changes transform
geometry and scene weights without crossfading preset pictures.

| Catalogue entry | Forms inside it |
| --- | --- |
| Night Drive | Highway, mountain pass, city and coast in one musical night drive |

The consumed forms have no separate catalogue entries or duplicate implementations. Night Drive
uses its own `Scene` control, whose default is `Auto`. Manual choices still transform continuously.

Pipe is one shader, a dark ceramic tunnel where each hit travels toward the viewer as a hoop of
light. Its forms change with the music; see "Pipe, a ceramic tunnel" below.

Night Drive replaces Neon Lo-Fi and Terrain March. It is a drive at dusk: an indigo sky over a rose horizon, a gold
to coral sun, black hills and twelve glass towers, and terraces with black faces and cyan to
magenta neon edges. One analytic shader draws the native-resolution sky, the sun, the prepared ridge
profiles, the road and the optional coast. Five bounded mesh batches supply the stars and the
shooting star, the towers and the world-anchored city, the opaque spectrum terraces and the road's
edges, the lamp posts with their power lines and the rain, and the lamps' added light. There is no
terrain height march, rolling terrain tile, depth/refinement chain or underwater volume.

- The sun is a radial spectrum of 32 stripes over the whole disc, bass at the bottom. A gap is as
  wide as its band is loud, and silence leaves thin, even gaps. The bass swells the sun by up to
  six percent of its radius, a kick pulses it, and the brightness of the sound warms or cools it.
- The ground is a field of terraces. Across is band and back is time: the rows hold the last four
  heard seconds of the spectrum, one row each quarter second, blended between rows so the field
  is continuous. The data flows toward the viewer at the same pace whatever the flight speed.
- The road's two edges are the live waveform.
- Each tower belongs to one note name, C to B from left to right. It is a lit glass volume whose
  height is the energy of its band and whose windows light while that note sounds.
- The lamp posts carry power lines that swing with the waveform. There are no palms.
- With a supported pulse the road passes one lane dash a beat, and so one lamp pair a bar. Without
  one, the mood sets the pace.
- A kick flashes the nearest terrace edges. A snare sends a shooting star, one a bar at most, and a
  hat makes the stars twinkle.
- A breakdown brings rain, and the sun dims and sinks a little. The wet road reflects the terraces
  as streaks, and mirrors the sun and the lamps, until the next section or drop. On the coast, the
  stripes of light on the sea are the waveform.
- A drop lifts the view off the road for one cycle: the horizon drops, the terraces spread out below
  like a lit map, and the sun stands whole. It lands on the first beat after that cycle. Under
  reduced motion the camera rises about 15 percent as far, and the sun closes as usual.
- The forms are the four regions, Highway, Mountain pass, City and Coast, published through
  `Visualization.forms`. Inside a region a morph mirrors the lane order or swaps the towers' sides,
  each eased over a cycle, and a birth raises a cluster of four towers ahead.
- The slow colour walk turns the sky from dusk toward night and back over the song.
- Light follows the level. In a silence the scene keeps 40 percent of its light. The display
  transfer rolls bright light off on its brightest channel, so a bright colour keeps its hue.

Each shoulder has sixteen lanes over twelve depth rows and a protected 7.2-unit road corridor.
The complete input spectrum is area-aggregated into the display lanes with the shared analysis
gain. High frequencies are closest to the road and bass is outside, preventing tall bass cells
from concealing quieter lanes. Delivered transient records add bounded regional crests and
travelling edge marks. Opaque tops, front faces and road-facing sides are submitted far to near,
outer to inner, and a side face hidden behind its neighbour is left out. A bounded anamorphic
horizontal projection keeps the shoulders visible in a tall viewport; the sun retains its
circular angular presentation and explicit screen bounds.

The mountains remember heard music using a 64-band, 360-row ring sampled at 4 Hz of media time.
Rows carry timestamps and validity. Late attachment creates no invented past; gaps remain unknown,
presented silence records zero, and seek/revision changes start a fresh epoch. Two host-prepared
256-sample profiles represent the most recent 30 and 90 seconds. They place newer sound beside
the protected horizon opening and older sound toward the outside. Silence holds the last visible
ridge while measured zero rows continue recording. Camera speed never changes that history span.

Auto regions need a supported structural record or sustained contrast in several features, with
at least 60 audible seconds between transition starts. There is no timed exploration carousel.
A critically damped controller converges over approximately 8-16 seconds and preserves motion
when retargeted. Manual regions bypass the dwell only. Forward motion ranges from 6 to 24 artistic
units/second before controls, with bounded acceleration; Flight speed zero stops world progression.
Local bands, window groups, ribbons and attack cues continue working. Pause freezes the world,
history and finishing grain. Silence settles the foreground/travel within about three seconds.
Reduced motion scales travel, bank, weather phase and travelling accents without removing
local spectrum response.

The thirteen parameters are Scene, Spectrum floor, Musical mountains, Brightness, Tape finish,
Journey pace, Flight speed, Sun size, Sky ribbons, Rain, Hit accents, Neon intensity and Vividness.
The Mutate now button (`AudioVizState.mutate()`) changes its one gene, Route variation, which is a
coherent route and layout choice. Browser instances copy both
the chosen parameters and this layout configuration, retaining independent histories and actors.
Searching for Neon Lo-Fi or Terrain March finds the single Night Drive entry; `VizDirector.startWith`
resolves both former names too. No external app's persisted settings format is assumed.

The CPU and shader share explicit palette roles and one linear-light exposure/tone transfer.
Default post is restrained bloom (0.25, radius 0.018, threshold 0.65), vignette 0.18, grain 0.006,
scanlines 0.05, no aberration and no glitch. Native cores remain visible with post off. Android
26-32/software backgrounds use a simpler Canvas sky, sun, history ridge, grid, road and coast;
the same musical world and foreground mesh remain active. API 26-28 uses eight fully aggregated
lanes per shoulder, five depth rows and smaller decoration pools, bounded below 1,500 triangles.
The portable path omits expensive post. Runtime views retain the existing sample 60 FPS cap and
browser cap of at most 15 FPS (or a lower configured cap).

`NeonLoFiHistoryTest`, `NeonLoFiWorldTest`, `NeonLoFiMusicTest`, `NeonLoFiCatalogTest`,
`NeonLoFiRenderTest`, `NeonLoFiQualificationTest` and `NeonLoFiLightTest` cover the replacement's
clock/history, event accounting, scene policy, real route variation and preview transfer, fixed-camera
musical response, native phone-sized output, portable output, framing, bounded geometry,
finished light and host CPU cost. The light fixture uses decoded linear sRGB and a separate
saturated-red swing trace; it is a bounded fixture, not general photosensitivity certification.

`NeonLoFiCaptureTest` accepts `NEON_PCM_DIRECTORY` containing named 48 kHz mono f32le files and
optional comma-separated `NEON_SONGS`. It warms the production analyser for three seconds, then
records twelve seconds at 15 FPS with travel stopped and moving. The first visual frame corresponds
to decoded input time 3.066666667 seconds, which the muxed audio must match. These are offline
inspection clips, not presentation FPS measurements. `scripts/check-neonlofi-android.sh` exports
and pushes the exact shader, textures and ordered mesh batches for an explicit offscreen device
run. Its blocking draw/readback duration includes synchronisation and is not isolated GPU scene
cost or app cadence. Neither that script nor an APK build establishes ten-minute presentation
performance.

## Contour, a coastline of paper

`Contour` is a coastline seen straight down, built from layers of cut paper. One shader draws it,
and a Canvas stand-in draws the same sheets where runtime shaders cannot run.

- The coast: a fixed curve crosses the view from the upper left to the lower right, with bends
  measured from the reference picture. A navy channel runs along it, and one red line marks the
  upper shore. The coast moves only on a low hit, which
  pushes the red shore toward the water by at most 3.5 percent of the short side for about a sixth
  of a second.
- The land: each bank rises in sheets away from the water, and inland knolls keep the high ground
  stepping up into nested islands. A sheet edge carries a fine lip, cream on every second sheet of
  the upper bank and on every sheet of the lower bank. An edge that faces the light catches a lit
  band, and an edge that faces away casts a soft shadow on the sheet below, so steep banks read
  as thick stacked paper.
- The bands: 24 groups of bands stand as hills, 12 on each bank. A held group closes new contours
  round its summit. Two neighbours held together for a while join over one saddle, and a breakdown
  separates them again.
- The forms are Bay, Cove and Strait. A morph of the evolution pacer glides the inlet of the lower
  shore to the next form; a birth grows a low fold on one bank.
- Reduced motion holds the coast still, and a beat widens the ink and the shadow instead.
- The drawing has an Artist look of its own: navy water, cobalt terraces, cream lips and a
  vermilion shore whose red share stays at or under the print limit.

## Alchemy, an ink eddy

`Alchemy` is a view down into the throat of an emerald ink eddy. A tilted black opening sits a
little right of the middle, and translucent layers of ink fold round it and run off every edge.

- The lip of the opening is an ellipse with its long axis rising to the right by 22 degrees, 0.74
  by 0.47 of the shorter side across. On a phone it stands up, and one dark channel runs down out
  of it. The opening stays fixed on the screen, with no camera movement. Slow harmonics, the
  waveform and the bands push the lip in and out, and a low hit swells it over 0.15 heard seconds.
  The drawn lip is ragged and crisp, most broken below and to the right, with a dark crease where
  the sheets fold over it. The lip never closes the opening. The sheets nearest the lip follow
  its push, eased in heard time like the bands, so their crisp edges never shake with a beat.
- Alchemy keeps a memory field: a grid of 108 rows and as many columns as the screen's shape asks
  for, each cell holding ink and the ink's age. Each step one flow carries the old ink out of the
  opening and round it, with a shear and two or three small counter-eddies near the lip. Then the
  newest lip is written: a soft wash every step, and a dense crest about every 0.3 heard seconds
  or on a low hit, at most one hit crest each 0.34 heard seconds. Each crest keeps the shape of
  the lip at that moment, so every new sound leaves a layer. The ink fades with a half life of 1.2
  heard seconds.
- The bass and a low hit speed the outward flow; the middle band speeds the turn. The shader's
  folds drift outward and turn with a third of the ink's turn, and the bass speeds both. The band
  pressure round the lip, eased over 0.25 heard seconds, thickens the sheets on its side. The
  treble, eased over 0.3 heard seconds, roughens the body of the sheets. The light follows the
  energy eased over 0.6 heard seconds, so the ink brightens with the song and not with each beat.
- Over the history the shader lays nine translucent sheets, so the first frame and a rest already
  show the eddy. The sheets follow the streamlines of a sweep from the upper left to the lower
  right that parts round the opening, so they pass it on both sides and no fold closes round it.
  They drift away from the opening on both sides.
- Each sheet is palest just behind its fold and fades through jade into dark over about 0.085 of
  the view's height. The sheets below and right of the opening are lit the most. Sheets overlap
  and show through each other, and each casts a dark crease on the side toward the opening.
- Each sheet comes and goes along the sweep. Its crisp pale edge, one pixel wide at a view 234
  pixels high, is a shorter stroke that starts and ends inside the fill. A low hit lifts the
  fills near the opening a little, never the brightness of an edge. The extent of each sheet and
  its body texture drift with the eddy's turn, so a faster turn reads as faster ink.
- The history is read through the same folds and drawn as a fill. With full quality it also gets
  short edge strokes where its ink crosses two levels, and the sheets get faint threads that run
  with the sweep. A new crest fades in over 0.35 heard seconds.
- A drop lays one gold filament of 96 points on the upper left fold. The same flow carries it, it
  fades as it thins out or leaves the view, and it never crosses the clear core of the opening.
  The rest of the ink stays green.
- A morph turns the circulation and changes the shear. A birth adds a counter-eddy. A section or a
  breakdown moves the genes, which reshape the folds. The form names the turn and the number of
  eddies and is published through `forms`.
- The controls are Viscosity (slower flow and longer layers), Curl (how hard the ink turns) and
  Transparency (how much light the ink lets through).
- A pause or a silence holds the picture still. Reduced motion holds the turn and the skirt, slows
  the outward flow, calms the lip and keeps writing new layers, without a crest on each hit.
- Under Artist, Alchemy shows its own look: near black, jade, mint and a gold filament. Another
  palette changes the ink. No pixel passes 0.65 red in linear light, so Alchemy never shows a
  saturated red flash.

`AlchemyTest` covers the ink in music and in silence, the push of a kick, the travel of one stripe
at 0, 0.5, 1 and 2 seconds, a pause, the gold filament, the clear opening at high drive, the
symmetry and the edges, red in every palette, the Artist look, reduced motion, the forms and the
closed lip. `WorldsCatalogueTest` checks that a low and a high tone draw different pictures, that
the loud picture covers at least a fifth of the frame, that a calm pad is at least 40 percent
dimmer than a drum loop, and that two palettes draw different pictures.

## Iris, a pupil in fibre tissue

`Iris` is a round black pupil in dense fibre tissue, drawn as one triangle mesh, so it runs on every
Android version. The tissue comes from a fixed polar texture of fibre bundles that is baked once.

- **Pupil.** The pupil stays a true circle. Its radius is 0.125 of the short side of the view at
  rest. The bass opens it by up to 0.034 more, in full at a bass of 0.9. Each low hit opens it by up
  to 0.066 more, with a time constant of 0.117 s. The radius never goes past 0.225. A dark warm lip
  rings the pupil.
- **Compression.** As the pupil opens, the tissue between the pupil and 0.51 of the short side is
  pushed outward and compressed. The texture past 0.51 does not move, so the outer grain stays still.
- **Bands.** The spectrum is cut into 10 groups of bands. Each group owns a fixed sector of the iris,
  bass to treble round the circle, with a quiet gap between treble and bass. A loud group pulls the
  fibres of its sector together by up to 18 percent, toward the sector's middle, and lights the
  sector. The sectors never rotate.
- **Collar.** A distinct, ragged gold ring sits at about 0.28 of the short side. A morph changes its
  corrugation between two forms, Crown and Torn. A birth reveals one more braided bundle, up to six.
- **Crypts.** Dark lens-shaped pockets with raised gold rims cut through the lace. Toward the rim of
  the iris they hold a dim grey-blue.
- **Structure.** A breakdown cools the tissue toward petrol over 0.64 s. A drop sends one warm front
  from the pupil to the far corner over 1.05 s. With reduced motion the dilation is smaller, and an
  inner gradient replaces the front.
- **Light.** The level sets the light, on a steeper curve than the shared light, so a calm passage
  is clearly darker than a loud one. The tissue mixes six pigments: near-black, petrol, copper, a
  deeper copper near the pupil, gold on the fold tips and crypt rims, and a grey-blue in the outer
  crypts.
- **Controls.** Dilation scales the pupil's movement, Fibre relief scales the shading of the
  fibres, and Oxidation moves the tissue between petrol and copper.
- **Look.** Iris has its own Artist look: #050706, #225A59, #AE682F and #F2BC64. Every other palette
  gives its low, middle and high colours to the petrol, copper and gold at their own lightness. No
  pigment holds more than 0.74 of its light in red, so no palette draws a saturated red.
- **Quality.** At a reduced quality, or in a view under 120 px on its short side, the mesh drops to
  144 by 24 cells and leaves out the loose filaments.

## Pipe, a ceramic tunnel

`Pipe` is one shader: a near-black ceramic tunnel, seen from inside, that bends out of sight. Each
hit becomes a hoop of light that travels toward the viewer, so the tunnel shows the last few
seconds of sound.

- The view looks into a bend to the right of the middle. The rings of the tunnel are nested
  ellipses whose centres move left as they grow, so a hoop comes out high on the left and fades
  along the lower right wall. A lip hides the deep arc of the bend.
- The near edge of the turn hides the far side of every ring on the right. It catches a bright
  crescent of light, strongest at the top, and a second rim catches the light low on the left.
- Each hoop is a thin, sharp line with a near-white core and a tight glow. A far hoop is thinner
  than a pixel, so it is drawn dimmer and about one pixel wide instead of as broken dashes.
- Below each hoop on the floor, a row of short warm vertical streaks runs down and fades. The
  streaks are strongest under the nearest hoops.
- Every hoop takes 3.25 heard seconds from the far end to the viewer. The spacing of the hoops is
  the spacing of the hits, and an impact never changes their speed. The depth falls by the same
  ratio in each second, so the hoops crowd toward the far end. A hoop leaves only once it is
  outside the frame.
- A low hit queues one warm hoop at the exact time of the hit, and lights the nearest visible rib
  on the same frame for about 0.12 s. A body hit adds one thinner, cooler hoop.
- The bands light the wall round the tunnel, the bass along the floor and the treble across the
  ceiling. A held bass lights the floor. The treble brightens the rib crests and the broad sheen
  of the glaze. The level sets the light, and the wall takes less of it than the hoops do. While
  there is sound, the glaze flows slowly toward the viewer.
- A loud passage slowly eases the lip back to show more depth. A section and a drop ease the bend
  and the roll to a new pose over about 6.5 s, and swing the sheen to a new side of the tube. A
  drop also opens the depth for a while, and a breakdown closes it. Nothing moves the view itself.
- The forms are Long window and Split strips, two layouts of the sheen, which a morph
  turns between. A birth uncovers a recessed expansion joint in the wall. The form is published
  through `Visualization.forms`.
- The controls are Bend, Afterglow and Glaze.
- **Look.** Pipe has its own Artist look: #080808, #342D29, #A68977 and #FFE5C7, with #D8D6CF for
  the cool hoops of body hits. Every other palette keeps the lightness of each colour and takes
  its hue from the palette with limited chroma, so no palette draws a saturated red.
- **Reduced motion.** No hoop travels. Each hit lights the next rib in turn instead, from the far
  end toward the viewer.

## Lines, a stack of ridges

`Lines` draws a fixed stack of ivory ridges on black. Each ridge is the spectrum at one moment,
and a nearer ridge hides the lines behind it.

- The nearest row is the music now. Each row behind it is the music a little earlier, up to
  1.2 heard seconds at the back, so a hit shows as one clean ridge that moves back through the
  stack. The rows rest from 0.87 of the height at the front to 0.47 at the back.
- The bands lie across the view: the lows between 0.17 and 0.34 of the width, the mids up to 0.65
  and the highs up to 0.87. Both ends of every ridge are level and reach the edges.
- The ridges rise over about 0.14 s and fall over about 0.12 s. A ridge that snapped up and down
  with each drum hit would make the fine lines flash.
- A low hit adds a bump left of the middle, and a body hit one in the middle. A bump swells in
  over about 0.05 s and falls over about 0.35 s. Each bump is stored with the sound, so it
  travels back with its row.
- The level sets how bright the lines are, and the light follows it over about 0.6 s. Taller
  ridges hide more lines, so the level cannot show as the amount of ink.
- The view never moves. There is no camera, tunnel, zoom, fan or mirror. Each row is shifted a
  little to the right the farther back it is, which gives the stack its depth.
- The forms are Narrow and Broad, the width of the shoulder under each peak. A morph moves between
  them over a few cycles, and a drop starts that move at once. A birth slowly adds harmonics
  from the band an octave below. The form is published through `Visualization.forms`.
- The controls are Shoulder, Relief and Wake. Wake shortens how far back the stack reaches.
- Under the Artist palette the ridges are neutral ivory on near black. Another palette tints the
  lines with its high colour on a dark ground in its own hue.

## Honeycomb, a hive

`Honeycomb` draws a close view of tall graphite prisms in a hexagonal grid, seen from a steep
fixed angle. About four and a half cells show across a wide view. A channel of glass runs from the
lower left to the upper right and lights with the music.

- The channel is a path of connected cells. The low end of the channel reads the low bands and
  the high end reads the high bands, so a bass line and a cymbal light opposite ends.
- A lit cell rises. Its walls and the gap around its cap turn to glass, amber at the foot and gold
  at the top. Every cap stays dark brushed graphite. A dark wall catches the light of a lit cell in
  front of it.
- A low hit sends a wave of light along the channel. The wave reaches the next cell about 70 ms
  later. Between hits a slow swell of light drifts up the channel.
- The metal is the same in every palette. The palette colours the glass. Treble puts a pale glint
  on the bevels of lifted cells.
- The forms are Vein (one channel), Branches (the channel with side branches) and Links (short
  chains of cells along the channel). A section change moves the light to the next form over
  about 1.4 s, a drop brings Branches and a breakdown brings Links. A birth grows a short offshoot
  from the channel. The form is published through `Visualization.forms`.
- Reduced motion keeps a fifth of the lift and puts the rest into the glass light. The drift
  slows too.
- The camera does not move. In silence the hive is an unlit relief and stands still.

## Bars, a print

`Bars` draws the spectrum as flat ink columns on paper. Each column has a small ivory mark that
holds its peak.

- A wide view has 32 columns and a tall view 22. A tiny view has as many as fit three pixels each.
  The analyser bands keep the fixed height map: the sensitivity in dB, the frequency balance and
  the height curve. The bands are then grouped onto the columns.
- A column rises at once and falls with a time constant of 0.18 s. Its mark holds for 0.115 s
  after a new high, then falls at 0.62 of the full height a second, never below the column.
- One baseline runs under all columns. Nothing moves the composition: there is no camera move,
  trail or glow, and the paper follows only the light the flash guard allows.
- The forms are Tight and Open. A morph moves the gutter between 0.30 and 0.39 of the column pitch
  over several cycles. A birth brings a group of marks into focus. The form is published through
  `Visualization.forms`.
- Under the Artist palette the paper is red (#D45E59), the ink is near black and the marks are
  ivory. That red is the one nearest to vermilion that the saturated red rule allows. Another
  palette prints its middle colour as the paper, a contrasting neutral as the ink and its cap
  colour as the marks. The "Dark paper" control swaps paper and ink.

## Ocean Mist, a sea that remembers

`Ocean Mist` draws a night sea under a fixed moon. Each sound travels from the near water out to
the horizon.

- The sea is a history of the waveform: 96 rows, 30 for each heard second. The newest row lies at
  the bottom edge, and a row reaches the horizon about three seconds after it was heard. The rows
  are written on heard time, so a pause holds the sea and a seek or a new song clears it.
- Each row keeps what was captured with it: its waveform, its share of a low hit's lift, its part
  of the spectrum, its treble and its level. A low hit lifts the newest rows in a smooth lobe, and
  that crest rolls out with its rows. Nothing scales the whole sea by the music of the moment.
- The sea is inked in families of fine teal lines read from the rows at fractional ages. A nearer
  line hides what lies behind it. Far lines thin out before they would crowd closer than about
  1.3 pixels. The level sets how bright the lines, the sky and the mist are, so a quiet passage
  reads as a darker night. The moon and its reflection keep their light.
- The moon's reflection is a broken strip of silver slivers under the moon. It is narrow at the
  horizon and wider in front. On each row it is as wide as that row's part of the spectrum, the
  bass in front and the treble far out, and a wide stereo mix widens it. Loud treble breaks the
  strip apart, and water in front hides it.
- A drop puts one broad crest across the front of the sea and cuts the moonlight for about half a
  second. The reflection then returns from the horizon to the front over about 1.4 s. The sky
  never flashes.
- The forms are Clear, Hazy and Crossed. A morph turns the chop the other way and clears or
  thickens the mist on the horizon. A breakdown brings the haze. A birth adds a second swell
  train from the other side. The form is published through `Visualization.forms`.
- The moon, the horizon and the viewpoint never move. A wide view puts the horizon at 0.48 of the
  height and a tall view at 0.35.
- Under the Artist palette the sky is midnight (#061525), the lines are deep teal (#105061) and
  teal (#43B7C2), and the moon is cream (#FFF0D1). Prism shows the same colours. Another palette
  maps its background, low, middle and cap colours onto the sky, the lines and the moon, with
  their colour lowered until no saturated red is left.

## Silk, a dyed scarf

`Silk` draws one translucent scarf on warm ivory paper. The scarf enters at the lower left, twists
once in the middle and opens into a fan at the upper right. It always reaches two opposite edges
of the frame, in a wide frame and on a phone.

- The scarf is a lattice of 129 by 49 points, 65 by 25 on a low quality setting. Along the scarf
  is heard time and across it is frequency. A row across the scarf is the spectrum some time ago,
  so the scarf holds the last three seconds of sound. The rows take 16 samples a heard second and
  write nothing under a pause.
- The dye is a colour that a light passes through, not a paint. Its strength is the optical depth:
  how thick the cloth is, how dense the dye is, and how steeply the cloth turns away from the
  viewer. Thin cloth reads peach, a fold reads vermilion and two layers over each other read a
  dark claret. The scarf is drawn as two washes, so the order of the triangles does not matter.
- Fine threads run along the scarf. They fade where they crowd, and every sixth thread catches a
  glint that follows the treble.
- A kick sends a crest across the scarf from one hem to the other in 0.9 seconds. Up to six crests
  travel at once. A snare deepens the pleats.
- The middle band sets the width, and the level sets how dense the dye is. A passage 12 dB quieter
  is narrower and paler, so it puts down less ink on the paper.
- A drop unfurls the scarf for one cycle. A breakdown gathers it until the music turns. The drape
  changes between three forms at the music's pace: Drift, Billow and Furl. The form is published
  through `Visualization.forms`.
- Silence holds the scarf still, and reduced motion stops the twist.
- Under Artist, Silk shows its own look: ivory, peach, vermilion and claret. Another palette changes
  the dye and keeps the ivory paper. No colour of the dye passes three quarters red, so the
  scarf never shows a saturated red flash.

## Twin Bloom, two poppies

`Twin Bloom` draws two macro poppies that touch on a near black ground. The red one answers the
bass and the lower mids, and the pale one answers the treble and the upper mids.

- In a wide view the red flower sits left of the middle and leaves the view at the top, the left
  and the bottom. The pale flower sits to its right and a little lower, and one of its petals
  spills over the red one. A tall view sets the two on a rising diagonal.
- Each flower keeps the same petals for its whole life: 5 + 4 for the red one and 4 + 3 for the
  pale one, each a curved sheet with its own seeded angle, width, fold, scalloped lip and veins.
  The petals are drawn in a fixed order, far to near, so no petal pops in front of another. The
  golden heart of dark stamens with yellow tips sits under one large front lip.
- The petals are lit from behind and to the upper left. A petal reads darker near its root and
  where it turns away from the viewer, lighter at its thin rim, and each petal casts a soft shadow
  on the petals under it.
- The bass opens the red cup with an attack of 0.025 s and recovers in about 0.65 s. The treble
  opens the pale cup with an attack of 0.012 s, recovers in about 0.18 s and ruffles its lip. The
  bands are grouped onto 32 groups, and each petal follows its own groups by up to 0.14 of its
  opening. A wide stereo image moves the flowers apart, and two open cups draw them together.
- A breakdown gathers the pale flower into a folded bud and a drop opens it again. A morph changes
  the depth of the cups between Deep and Shallow, published through `Visualization.forms`. A birth
  furls one petal, which then unfurls in place.
- The mids grow both flowers a little, and the treble adds crimp and stronger veins. The level
  lights the petals on a steep curve, so a quiet passage is clearly darker than a loud one.
- The view never moves. Silence lets both cups close to rest and then holds the picture still.
  Reduced motion holds the centres and slows the lip.
- Under Artist, Twin Bloom shows its own look. Another palette changes the dye of both flowers and
  keeps the pale one a clear step lighter. No petal colour passes the red share that the red rule
  allows, so a moving petal never flashes saturated red.

## Thin Ice, two ring sources in dark ice

`Thin Ice` draws dark blue ice in raking light. Two silver pins sit in the ice, one at the upper
left and one at the lower right, and each pin is a source of rings. A milky fault runs between them,
from the lower left to the upper right.

- A low hit sends a ring out from source A and a body hit sends one from source B. A ring is a soft
  dark trough, a hairline and a few faint echoes behind it. It loses its light as it spreads and
  is gone after about two seconds. Hits within 45 ms make one ring.
- Each source keeps at most three rings. A fourth hit lets the weakest ring go with a short fade.
  Every hit also goes into the shared impulse list.
- The bands at a hit shade its ring round its circle. The live bands texture the small standing
  waves at the pins and the buried ice.
- Where a ring of A crosses a ring of B is the brightest point of the picture. A crossing leaves a
  fine trail of frost that fades over two heard seconds. The rings of one source never cross.
- The fault is the perpendicular bisector of the two sources, in shares of the screen, so it keeps
  its diagonal on a phone. A crossing near the fault exposes it, and the fault forgets that over
  about six seconds.
- A drop sends one reveal along the whole fault in 0.38 seconds, holds it, then erases it from both
  ends toward the middle. A breakdown heals the fault. A morph turns the grazing light. A birth
  reveals a buried branch where crossings gathered. The forms are Still, Fault and Thaw, published
  through `Visualization.forms`.
- The bass lights the ice round source A from below and the mids light source B. The treble lights
  the frost and the newest crossings.
- The sources stay where they are. The camera does not move, and a pause or a silence holds the
  rings still. Reduced motion dims the reveal and holds back the hits.
- Under Artist and Prism, Thin Ice shows its own look: blue-black ice, ice blue rings, pale frost
  and a near white crossing. Another palette gives its own dark ice and ring colour.

## Fracture, a pane of dark glass

`Fracture` draws one pane of dark glass with one crack across it. Light lies behind the pane, and
the crack is where it shows. The pane stays still. Only the crack moves, and it always closes back
onto the same line.

- The crack runs from the lower left to the upper right in a wide frame, and from the bottom to the
  top on a phone. It has 25 points, and each point takes one band of the spectrum, low bands at the
  lower end.
- Each side of the crack is a fixed set of facets: a thin bevel at the crack, broad facets beyond
  it and a last row past the edge of the frame. The facets cover the whole frame with no gap and no
  overlap, and no hit turns a facet over.
- The light in the crack is drawn as lightning: a pale core with a fine jag and a soft violet bloom,
  and seven short forks that grow longer and brighter as the crack opens. The violet stays near the
  crack, and the glass away from it stays near black.
- A facet that catches the studio light shows a thin bright edge where it meets its neighbours.
- The bass keeps the crack breathing a little open and carries its light deeper into the glass. A
  kick opens the crack from the middle outward in about a quarter of a second. A snare brightens the
  crack and tilts one group of facets for a moment. A hat and the treble glint one bevel and
  brighten the sheen on the glass and the spectral fringe on a few edges.
- A drop opens the whole crack, holds it and closes it over about a second. A breakdown fuses the
  crack into a dim hairline until the music turns.
- A morph turns the studio light that the facets reflect. A birth reveals one more facet that the
  crack lights from inside. The forms are Sealed, Open and Fused. They are published through
  `Visualization.forms`.
- While music plays, the studio light turns slowly, so its sheen travels across the still glass.
- Silence holds the pane and the light still. Reduced motion holds the crack shut and keeps its
  light.
- Under Artist, Fracture shows its own look: near-black glass, a cool grey sheen and a violet crack
  with a pale core. Another palette tints the glass and the light from its own colours. No colour of
  the light passes three quarters red.

## Glitch, clean scan fields that tear on a hit

`Glitch` draws a clean signal, so that a fault on a hit stands out.

- A white trace of the newest waveform runs across a band of dirty black in the middle third. The
  trace reads 256 to 768 points of the mono scope, by the view's width, with the shared gain
  applied once and a fixed display range of 10. The slow part of the window is taken out, so the
  trace is a zigzag of the signal's detail around a zero axis that never moves. A low hit thickens
  it by up to 0.8 of its width.
- The trace's light is capped so that its densest strip gives one flash cell at most 0.08 of linear
  light. A dense zigzag is dimmer than a calm line, and the band never flashes.
- Above and below the band, two scan fields of horizontal tracks hold the recent spectrum. Across
  is frequency. The distance out from the centre is age: about 1.8 heard seconds in a wide view
  and 1.25 in a tall one. The field above leans toward the high bands and the field below toward
  the low ones. The history is written at 32 rows a heard second.
- The tracks are fixed on the screen, about 27 a field at 416 × 234. Where the level crosses a
  track's threshold, the track shows a run: a dim olive carrier under a brighter mark, 0.25 to 0.9
  of the track pitch tall. Quiet music leaves thin olive traces on black. Loud music approaches a
  plate of acid yellow, and a thin dark line between the tracks stays.
- A low hit swells the six newest tracks of each field: their dark lines fill with a dim glow
  under the marks, then fade with the hit.
- A body hit tears a run of adjacent groups through both fields, each group 0.02 to 0.045 of the
  height. The run covers 0.45 to 0.95 of each field, by strength. Each group slips sideways past
  a slanted cut by its own share of 0.035 to 0.13 of the width, so the edge steps. The slipped
  piece repeats the signal from just before the cut and leaves a narrow dark gap, 0.3 of the
  shift. It pales and covers its dark line in step with the shift. A thin red edge and a faint
  cyan line show in the gap only. The tear holds for 18 ms and has gone by 90 ms. A lockout of
  0.22 s keeps a fast drum fill legible.
- A drop rolls the outer rows through one full height in 0.46 heard seconds and ends at an offset of
  exactly zero. Neither a tear nor a roll reaches the centre band or the trace.
- The forms are Broadcast, Fine (short marks and a dense carrier) and Long (long marks and a sparse
  carrier). They are published through `Visualization.forms`. A birth sends a family of three thin
  lines of the signal out through the fields.
- The controls are Persistence (the history span), Tracking (how far the thresholds drift) and
  Fault depth (how far a tear shifts, 0 for none).
- Reduced motion keeps a smaller tear and never rolls. A tile at lower quality drops the carrier
  first. A pause holds every pixel, and a seek clears the history.
- Under Artist, Glitch shows its own look: dirty black #090908, olive #383927, acid yellow #F7F207
  and a warm white #FFFCF1. Another palette sets the signal from its own middle and high colours,
  with any saturated red lowered.

## The flash guard

`FlashGuard` counts flashes the way WCAG 2.2 defines them: a pair of opposing changes in relative
luminance of at least 0.10, where the darker of the two states is below 0.80. A red flash is the
same pattern in saturated red. The project's policy is stricter than WCAG's: at most three in any
rolling second, with no area exception, and no saturated red flashing at all. The red rule holds in
`FlashGuard.limit`. The surface calls `FlashGuard.allowance`, which watches one number, the light
level, and cannot see red.

The guard scales the light every drawing is told to give, through `VizRenderState.lightScale`. A
held frame is dimmer, not dropped, so the picture keeps moving, and because every drawing's
brightness follows that one value the guard acts on what the drawings draw.

It does not dim the finished frame. That was tried and it made matters worse: dimming a composed
picture by how far a guess at its brightness overshot adds a swing of its own, and the captured
output showed more flashes with that in place than without it.

**What it watches.** The light the drawings are told to give, which is what every drawing's
brightness now follows. It does not read the composed frame back: a full frame readback every frame
is what the standard tells us not to do in the live path.

**What it leaves alone.** A change that takes longer than 0.3 seconds to cross the step is a fade,
not a flash, and passes untouched. Without that rule a guard that is already holding would stop a
slow fade halfway, which is worse than the flash it was built to prevent.

**What checks the rest.** `FlashCaptureTest` renders every drawing through the same surface, with
the finishing pass on, and counts the flashes in the composed frames. The fixture is 200 beats a
minute with hits on the half beat, plus the ordinary drum loop, and each drawing is rendered again
with reduced motion on, which must bring it inside the policy and add at most one flash. It renders
for minutes, so it runs in `./scripts/audioviz-tests.sh survey` and not in the gate's JVM tests.
`FlashGuardTest` fixes the runtime guard's own counter against known pass and fail signals.

It counts by area, the way a flash analyser does. Each frame is compared with the picture 0.3
seconds earlier, which is the time a flash takes at the policy's own rate. Where at least a tenth
of the picture has moved by at least 0.10 in the same direction, that is a leg, and a pair of
opposing legs is one flash. A tenth of the picture is well below the quarter of a ten degree field
that WCAG would excuse, which is what refusing the area exception means in practice.

`FlashCounterTest` is what makes that number worth anything. It feeds the counter pictures whose
answer is known: whole screen alternations at six, three, two and one a second, an alternation
where both states are too bright to count, one whose step is too small, one over a twentieth of
the screen and one over a fifth, a fade over four seconds, and a still picture. The counter has to
report the rate it was given, and nothing at all for the rest.

Three earlier versions of this counter each gave a different verdict on the catalogue, and none of
them had been measured against anything. The first averaged the whole frame, which reads a drawing
whose bars grow on the beat as a flash and called seventeen drawings of the old 78-drawing
catalogue unsafe. The second compared
each frame with the last turning point, which cannot tell a jump after a long rest from a slow
drift, and called sixty-five of the old catalogue unsafe. Brightness changes were made against the first reading and
then taken back out. Calibrate the counter before trusting it about a drawing.

**What it cannot see, measured.** A drawing draws its own bright marks, and the guard reads only
the shared light, so a picture that flashes through what it draws passes the guard. Each drawing
has to keep its own marks inside the policy. The capture test last ran on 2026-09-29, on the 24
drawings the catalogue had then, before it was cut to the 15 above, and none of them crosses the
policy in the captured output. A run on the current catalogue is still owed. Bars, Fracture, Iris and
Odyssey reach three on the drum loop, the limit itself, and the other twenty stay below it. With
reduced motion on, every drawing stays inside the policy. Pipe and Honeycomb still flash once in
their busiest second, and the other twenty-two flash not at all.

Before 2026-09-29, Honeycomb and Pipe crossed the policy on the drum loop, at six and five flashes
in their busiest second (#298). In Honeycomb, a push that turned from outward to ten times as far
inward in one read threw every tile off the screen for a frame. The corners now follow that turn at
a limited speed. In Pipe, a snare's ring lit the nearest rings, which cover much of the screen, and
hats and chord stabs are heard as snares too. The ring now shows only past those rings. Both
drawings now reach two on each fixture.

The two fixtures are not every kind of music. Measured by hand with the same counter on
2026-09-29, a loop of hats alone at 150 beats a minute brings Honeycomb to five, and a loop without
hats at 190 beats a minute brings Pipe to four.

The test also prints the widest area that swung together for every drawing, so one that is close to
the limit is visible before it crosses it.

**The allowed light reaches every drawing.** The guard cannot dim a finished frame. It lowers
`VizRenderState.lightScale`, and each drawing scales its own light by it. `FlashGuardReachTest`
renders every drawing at full and at half the allowed light, and the half render must be dimmer.

**Also not covered.** A change of drawing composes two scenes, and the capture test renders one at
a time. `StrobeCut` alternates the two scenes about four times inside one change, so it is out of
every default profile; it stays in `VizTransition` for a caller that asks for it by name and owns
that decision.

## Reduced motion, and turning the picture off

`AudioVizState.reducedMotion` keeps the spectrum, the colours and the shapes, and damps what throws
the picture about: the camera's punch, shake, roll and cuts, the trail's swim, and the flash
guard's allowance, which drops to none for the shared light. Every change of drawing becomes a plain
fade. That is not a promise of no flashing: a drawing's own marks and the finishing pass are outside
the guard, and what the flash capture test measures is that the output stays inside the general
policy of at most three flashes a second. A preferred way that a caller
sets still wins, except the strobe, which is never used. The camera still wanders slowly, because a
still picture with a moving spectrum in it reads as broken rather than as calm.

`rememberAudioVizState` starts the setting from the system's own: Reduce Motion on iOS, and Remove
animations on Android, which sets the animator duration scale to zero. The desktop JVM has no
setting it can read on every system, so it starts off there. The value is read when the state is
made; the property stays writable, so an app with a setting of its own sets it.

The reading a drawing sees is slowed down: its smooth values and its power spectrum glide to each
new frame over half a second. The waveform, the hits, the delivered events and the pause stay those
of the newest frame, so a drawing that draws the waveform still follows the music and a pause still
stops the picture.

It also holds back the hits that `Gestures` reads, to about a third of their strength. A drawing
flashes mostly through what it draws on a hit, not through the light it is given, and the captured
output with reduced motion on was once identical to the output without it. Only the drawings that
use `Gestures` feel this. The others get reduced motion from the slowed reading and from their own
use of `motionScale`.

`AudioVizState.visible` draws the background alone. The analysis keeps running and the player keeps
playing, so a viewer who turns the picture off keeps the music.

The reduced motion setting reaches a drawing as `VizRenderState.motionScale`, so a drawing written
outside this repository gets it without knowing about it. The visible setting never reaches a
drawing: the surface draws the background and returns.

## The frame budget

A surface's `RenderQuality` is the governor of the whole composed frame (#682). It measures what
each frame costs on the processor: one drawing, or two during a change, their echo layers, their
fronts and the finishing pass. It compares that with the display's refresh period. A 60 Hz frame
has a budget of 14 ms, and a faster display's budget shrinks with its period, so a 120 Hz frame
has 7 ms. The rest of the period is left to the interface around the surface and to the platform.

When five of the last ten frames run over, it gives up one thing, in this order:

1. the finishing pass's glow;
2. the echo buffer's resolution, down to half the canvas, for a drawing that declares
   `VizQualityControl.EchoResolution` or declares no mapping;
3. half the cap of each spawned pool, for a drawing that declares `VizQualityControl.BoundedPool`;
4. during a change of drawing, the outgoing drawing's echo layer, which is then drawn on every other
   frame and fades by the time it missed.

If the frame is still over after all four, the echo goes on shrinking, to a twentieth of the canvas.
A frame that costs more than twice its budget gives up the glow and shrinks the echo by its measured
cost at once. Timing, the sharp foreground and the flash guard are never given up, and every step
leaves the drawing that is named on screen.

While frames are quick again, under 10 ms at 60 Hz, the steps come back in the reverse order: the
rate and the pools after a second of quick frames each, the echo at two percent a second, and the
glow last. A step comes back only when the frame with it back, by what it saved when it was given
up, would still fit. One that is given up again within five seconds waits twice as long next time.

`RenderQuality.givenUp` says what is given up at the moment. `RenderStats.frame` is the whole
frame's cost, `RenderStats.budget` its budget and `RenderStats.givenUp` what was given up, beside the
other timings, as the standard asks: a cheaper frame with something given up is a trade, not a
faster drawing. The settings panel prints them under its timing bar. `RenderQuality(dynamic = false)`
turns the governor off: nothing is given up and the buffers stay at the scale asked for.

The costs are measured on the processor. On a graphics card the drawing itself happens later,
elsewhere, so a phone's frame can be over its budget while the governor sees it inside. The budget is
not yet proven on a phone; the phone measurements of #683 report the quality the governor chose.

`FrameBudgetTest` drives the real directed surface, finishing pass included, with two drawings in a
change whose costs are injected: 31 ms a frame ungoverned. With the governor the frames of the change
settle inside 14 ms within a second and the steps are given up in the order above; with it off every
frame of the change is over. `FrameAllocationGateTest` bounds what one composed frame allocates on
the managed heap for every drawing in the catalogue.

## The picture survey

`./scripts/audioviz-tests.sh survey` runs the rendering suites, which draw every drawing for
seconds of the test songs and measure the pixels. They take tens of minutes, so CI's gate leaves
them out and `audioviz-survey.yml` runs them once a week (#781). Each suite prints its table and
then one verdict line (#1014).

**Density, change, screen motion and recipe** measure things this standard puts no number on: how
much of the screen is lit and alive, whether two exposures eight seconds apart differ, how far
things travel, and how many genes, grounds and anchors a drawing declares. Their fixed aims, such
as "ink above 0.85 under the drum loop", are the survey's own and not part of the standard. A
drawing short of one is marked `<<` in the table and fails nothing. The verdict holds each drawing
to its own reading in `audioviz-survey-baseline.txt` at the top of the repository: it may get
better and never worse. A reading may sit 0.015 below its floor, because the tables print two
decimals, truncated. The floors are written only by `./scripts/audioviz-tests.sh baseline`, from the
readings the suites printed into `build/reports/audioviz-survey/`, or with `--from DIR` from the
reports of a CI run. No floor moves to fit a drawing, and a commit that moves one says by how much.

**Anchors.** Travel and crossing follow a drawing's anchors, its actors' places on screen. A drawing
with no anchors read zero for both before #1014, which said nothing. Now it declares anchors where
it draws distinct movers, or the baseline marks it `anchorless` with the reason, and only then are
its travel and crossing left out. Anchors are read only by tests; they change nothing on screen.

**Known faults.** The mapping, driver injection and mood suites keep their thresholds. A drawing that
fails one because of a fault in the drawing gets a `known` line in the baseline naming the open
issue that holds it. The suite reports the fault and passes, and fails again once the drawing
passes, so the line goes in the commit that fixes it.

**Draw cost** is a report. It times on the processor what the application draws on the graphics
card, and the standard keeps those two kinds of evidence apart; the frame budget is the governor's
(#682). The grounds keep their guard against a cost that runs away.

**Flash capture** keeps its own verdict, decided in #971 and #972.

## Still open

- No phone has run the visualiser yet. Its graphics backend there, Android 26 to 32 and a lost
  graphics context are unqualified (#683).
