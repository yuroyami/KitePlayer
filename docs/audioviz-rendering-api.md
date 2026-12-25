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
  choose shorter edge smears or longer exposures. No built-in drawing has a trail today.
  `TrailHalfLifeTest` fails on a trail that cannot survive one frame or that holds the picture for
  seconds, so it is ready for the next drawing that has one.

## Odyssey, a ringed planet

`Odyssey` is a gas giant with a ring, seen from a fixed view and drawn by one shader with exact
sphere and plane tests. Each pixel's line of sight meets the planet, the ring plane, or nothing.

- The planet fills more than a third of the view on the right. Its bright limb enters from the bottom
  and leaves through the right edge.
- The view looks down on the ring a little, so the ring shows as a loop. Its far side runs along
  the top of the view and passes behind the planet. Its near side crosses in front of the planet
  lower down, as a solid band against the clouds. The whole turn of the loop shows inside the
  frame, near the left edge.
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

The catalogue has 16 drawings on desktop, iOS, macOS, the web and Android 13 and newer. On older Android it has 12,
because Alchemy 1, Alchemy 2, Pipe and Odyssey need runtime shaders and have no stand-in. The first
11 are the library's own: Bars, Ocean Mist, Twin Bloom, Contour, Alchemy 1, Alchemy 2, Pipe, Thin
Ice, Glitch, Odyssey and Night Drive. The last 5 are ports of browser visualisers, each faithful to
its original and credited below. Each port's class documentation carries the full credit and a list
of every way it differs from the original.

`AudioVizState` starts on `VizPalette.Artist`, which shows each drawing in the colours of its own
Artist look. Every drawing in the catalogue has one. Pick any other palette to make every drawing
follow that palette instead.

| Drawing | Original | Author | Where | Licence as found |
| --- | --- | --- | --- | --- |
| Silk | Silk (codevember, day 21) | Matt DesLauriers | [page](http://mattdesl.github.io/codevember/21.html), [code](https://github.com/mattdesl/codevember) | MIT |
| Lines | Lines | Silvio Paganini (FLUUUID) | [page](https://labs.fluuu.id/lines/), [code](https://github.com/fluuuid/labs) | ISC, declared in `package.json` |
| Honeycomb | Soundcloud Visualizer | Michael Bromley | [page](https://www.michaelbromley.co.uk/experiments/soundcloud-vis/), [code](https://github.com/michaelbromley/soundcloud-visualizer) | MIT |
| Fracture | Vissonance: Fracture, and Vissonance: Silk as its dust | Tariq Soliman | [page](https://tariqksoliman.github.io/Vissonance/), [code](https://github.com/tariqksoliman/Vissonance) | MIT |
| Iris | Vissonance: Iris; the dots of Audible Visuals: Wavy Spiral, in Iris's rings | Tariq Soliman; Sonia Boller | [page](https://tariqksoliman.github.io/Vissonance/), [code](https://github.com/tariqksoliman/Vissonance); [page](https://soniaboller.github.io/audible-visuals/), [code](https://github.com/soniaboller/soniaboller.github.io) | MIT; Apache 2.0 text in the older [audible-visuals](https://github.com/soniaboller/audible-visuals) repository, copyright line left blank |

Iris also carries Kaleidoscope, this library's own drawing, as its petals. Silk once carried the
stage of Fluctus, another of this library's own drawings, and the name Fluctus still opens Silk.

Tariq Soliman's Silk lives inside Fracture as its dust, because the catalogue's Silk is Matt DesLauriers'
piece.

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

Pipe is one shader, a flight forward through a tube of lit cells. Its forms change with the music;
see "Pipe, a flight forward" below.

Night Drive replaces Neon Lo-Fi and Terrain March. It is a drive along a coast road after sunset,
toward a still striped sun on a level horizon. The road bends gently right toward the sun. Dark
hills and poles with sagging wires stand on the left. The sea lies on the right, behind a rail
with one cyan inlay, and amber lamps stand beside the road. The wet asphalt carries a long,
broken reflection of the sun.

One projection places every part. The camera sits low over the road and looks along the road's
tangent at the car; it never banks, bobs or lifts. A point at road-local x, height y and distance d
lands at `px = W/2 + Fx (delta(d) + x - CAMERA_X) / d` and `py = H horizon + Fy (EYE - y) / d`,
where `delta(d)` is how far the road has turned away from that tangent. The shader inverts the
same equation for each ground pixel, and every mesh and the canvas path use it too. The horizon
stands at 61.5 percent of the height in landscape and at half the height in portrait.

- One analytic shader draws the sky, the sun, the land, the sea and the wet road, with no height
  march. Five mesh batches add the road marks, the far city, the poles and wires, the rail with
  the barrier and the lamp posts, and the lamps' heads.
- The sun stands still. Seven dark bands cross its lower half, wider toward the horizon. Its
  size, place, bands and light never follow a beat.
- The hills on the left are the heard song: the newest quarter second stands in the middle of
  the ridge table, older seconds toward the edges, from a 64-band, 360-row history at 4 Hz of
  media time. The whole land also rises and falls a little with the spectrum heard now. Silence
  and a pause leave the land as it is.
- The music sets the pace. With a supported pulse the road passes about one white lane dash a
  beat at a middle level, and one lamp every two dashes. Without one, the mood sets the pace.
  Louder music drives faster, a drop faster still, and rain slows the car. Every dash, lamp, pole
  and rail post has a fixed world place, so they stream past while the sun and the horizon stay
  still. A pause or a silence stops the car.
- The wet road stays dark asphalt with a faint sheen. Light falls on it in three places only: the
  sun's column, one thin line under each lamp, and the white dashes with the rail's cyan glow.
- The sun's column runs straight down from the horizon. It is made of short ripple dashes,
  brighter near the sun and wider and more broken near the viewer. It is no wider in landscape
  than in a 4:3 view. The slow bass widens it.
- A low hit leaves a warm, broken flare in the sun's column a few units ahead. The flare keeps its
  world place and slides under the car. The hit also flares the column and the lamp lines for a
  moment.
- A body hit lights a run of the rail's inlay and the rail's side of the road.
- The treble breaks the column up and makes fixed grains in it and on the far sea glint.
- Over a few seconds, low bands widen and brighten the column, raise the hills and warm the lower
  sky. High bands add sparkle inside the column, lift the far sea and lighten the sky. No band
  lights the empty lanes.
- A section brings a headland past the sun over about seven seconds. A birth seeds a new one.
- A drop lowers the land and opens the view for about eight seconds.
- A breakdown brings rain within a fraction of a second. The road mirrors the sky, the sun and
  the lamps until the next section or drop.
- The forms are the four regions, Highway, Mountain pass, City and Coast, published through
  `Visualization.forms`. Auto starts on the coast. A morph turns the bend a little.
- Light follows the level, the sky a little more gently than the ground. Both ease over 0.4
  seconds, so the dip between two drum hits never flashes. In a silence the scene keeps 40 percent of its light.
- Night Drive has its own Artist look: an aubergine sky, a berry horizon, an apricot sun with a
  pale crown, violet asphalt, near-black land, one cyan rail and amber lamps. Another palette keeps
  these values and takes its hues with the chroma held low, so a neutral palette stays grey.
- No finished colour holds more than 74 percent of its light in red, in the shader and on the
  canvas path, so nothing on screen is saturated red. Moving marks stay dim near the car, and the
  drawing asks for no surface post (bloom, grain or scan lines).

Auto regions need a supported structural record or sustained contrast in several features, with
at least 60 audible seconds between transition starts. There is no timed exploration carousel.
A critically damped controller converges over approximately 8-16 seconds and preserves motion
when retargeted. Manual regions bypass the dwell only. Flight speed zero stops the car. Pause
freezes the world and the history. Silence rolls the car to a stop within about three seconds.
Reduced motion scales the travel. Travel is a Double and the shader gets its remainder of one
128-unit road period, so the road stays exact after hours of driving.

The thirteen parameters are Scene, Spectrum floor, Musical mountains, Brightness, Tape finish,
Journey pace, Flight speed, Sun size, Sky ribbons, Rain, Hit accents, Neon intensity and Vividness.
Spectrum floor scales how much the bands change the wetness of each lane, Musical mountains the hills, Tape finish a faint static scan
line, Sky ribbons the haze, Rain the wetness, Hit accents the flares and runs, and Neon intensity
the rail. The Mutate now button (`AudioVizState.mutate()`) changes its one gene, Route variation,
which sets the phase of the route's two arcs. Browser instances copy both
the chosen parameters and this layout configuration, retaining independent histories and actors.
Searching for Neon Lo-Fi or Terrain March finds the single Night Drive entry; `VizDirector.startWith`
resolves both former names too. No external app's persisted settings format is assumed.

Night Drive publishes two anchors: the head of the nearest lamp at least four units ahead, and
the tip of the headland on the horizon.

The canvas path draws the same sky and sun with gradients, the same ridge table, and the ground
as one mesh of tonal strips between rows, cut at the material edges and shaded by the shader's
ground without its fine noise. It adds the sun's reflection and the lamps' streaks as tapered
quads. The CPU never shades the full screen. Its background stays under 1,500 triangles and its
foreground meshes stay under 1,500 on API 26-28 (6,000 natively). Runtime views retain the
existing sample 60 FPS cap and browser cap of at most 15 FPS (or a lower configured cap).

`NeonLoFiHistoryTest`, `NeonLoFiWorldTest`, `NeonLoFiLongRunClockTest`, `NeonLoFiMusicTest`,
`NeonLoFiCatalogTest`, `NeonLoFiRenderTest`, `NeonLoFiOcclusionTest`, `NeonLoFiQualificationTest` and
`NeonLoFiLightTest` cover the replacement's clock/history, event accounting, scene policy, route
variation and preview transfer, the projection against an independent reference, the land that
hides the sun on both paths, a still sun and horizon through hits, world-fixed marks, native
phone-sized output, portable output, framing, bounded geometry, finished light and host CPU cost. The light fixture uses decoded linear sRGB and a separate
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

- The coast: a curve crosses the view from the upper left to the lower right, with bends measured
  from the reference picture. A navy channel runs along it, and one red line marks the upper shore.
  As the music plays, new bends run along the coast in place of part of the first ones, and a strong
  bass deepens them. A low hit pushes the red shore toward the water by at most 3.5 percent of the
  short side for about a sixth of a second, and the red line swells with it.
- The motion: the bass moves the coast and the big hills, the middle moves the terraces, and the
  treble moves the fine wrinkles. Loud music moves them faster, and a kick pushes the big shapes on.
  Islands grow, join and part, so the map does not repeat. In silence and under a pause it stands
  still.
- The land: each bank rises in sheets away from the water, and inland knolls keep the high ground
  stepping up into nested islands. A sheet edge carries a fine lip, cream on every second sheet of
  the upper bank and on every sheet of the lower bank. An edge that faces the light catches a lit
  band, and an edge that faces away casts a soft shadow on the sheet below, so steep banks read
  as thick stacked paper.
- The light of the sound: each stretch of coast lights the lips for its own bands, and that light
  climbs inland. Lips with no sound on them rest in a dimmer cream. A kick lifts the terraces a
  little as it passes and sends a thin ring over the water.
- The bands: 24 groups of bands stand as hills, 12 on each bank. A held group closes new contours
  round its summit. Two neighbours held together for a while join over one saddle, and a breakdown
  separates them again.
- The forms are Bay, Cove and Strait. A morph of the evolution pacer glides the inlet of the lower
  shore to the next form; a birth grows a low fold on one bank.
- Reduced motion holds the coast and the land still, and a beat widens the ink and the shadow instead.
- The drawing has an Artist look of its own: navy water, cobalt terraces, cream lips and a
  vermilion shore whose red share stays at or under the print limit.

## Alchemy 1, a memory field

`Alchemy 1` keeps a memory field: a grid of 108 rows and as many columns as the screen's shape asks
for, each cell holding ink and the ink's age. Every frame a drawer writes the signal into it, a flow
carries it, and it fades with a half life of 1.4 seconds. The shader reads the grid with a cubic
B-spline and draws it as banded ink lit from the upper left, with an iso-line at every band, so the
small grid is crisp at the screen's own resolution. The live drawer is stroked on top at native
resolution.

- Drawers: Ring, Radar, Dots, Polygon, Twin, Edge and Fan. Ring and Polygon draw the waveform and
  the bands, Dots and Edge draw the bands, and the rest draw the waveform.
- Flows: Swirl, Kaleido, Tunnel, Burst, Blocks, Shimmer, Julia and Drift. Their speeds follow the
  music's pace, so a ballad swirls slowly and nothing moves in a silence or a pause.
- The form is the pair of drawer and flow, published through `forms`. A morph of the evolution
  pacer (`Evolution`, which paces form changes by how much is happening in the music) changes the
  flow's parameters and may change the drawer. A birth changes the flow with a cross fade over one
  cycle and picks a new drawer. A drop brings Burst. A breakdown brings Dots plus Drift, the Gas
  form, which also draws thin gas filaments over the ink.
- A kick pushes the whole field outward for a moment and sends a ring from the core. A snare flips
  the spin and strikes a lightning arc, at most two a second. A hat throws sparks and specks of ink
  past the ring, which the flow carries away. A drop turns the ink gold from the core out over one
  beat, and the gold cools back from the rim over two cycles.
- The ink takes the cool end of the palette's ramp. Its colour is walked by the ink's age and by
  `Genes.walk`, and turns towards the song's key with the palette. Gold is the one fixed
  accent.
- Under Artist, Alchemy 1 shows its own look: the stops of Prism turned 20 degrees, which is the
  turn Prism takes towards a sure key. The ink is blue-violet, teal green and green-gold on near
  black. No pixel passes 0.65 red in linear light in any palette, so Alchemy 1 never shows a
  saturated red flash.
- The saved name Alchemy and the former name Nebula Field both resolve to Alchemy 1, through
  `VizDirector.startWith` and the browser's search. Alchemy 2, the ink eddy below, comes right
  after it in the catalogue.

`Alchemy1Test` covers the forms on a drum loop, the ink in music and in silence, the push of a kick,
the gold of a drop, the arc limit, red in every palette and the Artist look. `WorldsCatalogueTest`
checks that a low and a high tone draw different pictures, that the loud picture covers at least a
fifth of the frame, that a calm pad is at least 40 percent dimmer than a drum loop, and that two
palettes draw different pictures.

## Alchemy 2, an ink eddy

`Alchemy 2` is a view down into the throat of an emerald ink eddy. A tilted black opening sits a
little right of the middle, and translucent layers of ink fold round it and run off every edge.

- The lip of the opening is an ellipse with its long axis rising to the right by 22 degrees, 0.74
  by 0.47 of the shorter side across. On a phone it stands up, and one dark channel runs down out
  of it. The opening stays fixed on the screen, with no camera movement. Slow harmonics, the
  waveform and the bands push the lip in and out, and a low hit swells it over 0.15 heard seconds.
  The drawn lip is ragged and crisp, most broken below and to the right, with a dark crease where
  the sheets fold over it. The lip never closes the opening. The sheets nearest the lip follow
  its push, eased in heard time like the bands, so their crisp edges never shake with a beat.
- Alchemy 2 keeps a memory field: a grid of 108 rows and as many columns as the screen's shape asks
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
- Under Artist, Alchemy 2 shows its own look: near black, jade, mint and a gold filament. Another
  palette changes the ink. No pixel passes 0.65 red in linear light, so Alchemy 2 never shows a
  saturated red flash.

`Alchemy2Test` covers the ink in music and in silence, the push of a kick, the travel of one stripe
at 0, 0.5, 1 and 2 seconds, a pause, the gold filament, the clear opening at high drive, the
symmetry and the edges, red in every palette, the Artist look, reduced motion, the forms and the
closed lip. `WorldsCatalogueTest` checks that a low and a high tone draw different pictures, that
the loud picture covers at least a fifth of the frame, that a calm pad is at least 40 percent
dimmer than a drum loop, and that two palettes draw different pictures.

## Iris, an eye

`Iris` is an eye drawn with meshes, so it runs on every Android version. Its memory is geometry,
not a field.

- The fibres are Vissonance's Iris: 128 spokes round a pupil, the spectrum mirrored left and right
  with the bass at the top, shaded by depth. Each fibre's hue comes from the palette, spread over at
  least 120 degrees and walked by the genes; its saturation and light follow its own band. A frame
  that carries no fine power spectrum feeds the fibres from its bands instead.
- The petals are the stereo trace folded into wedges: the middle of the two channels along a wedge
  and their difference across it. They are as large as the trace is loud.
- The petals and the rings take the register's colour: where the weight of the spectrum sits turns
  their hue round the palette, so dark music and bright music colour the flower differently.
- The rings are past waveforms. One is born each visual cycle, on each kick and on each change of
  form, and holds the waveform of that moment as 128 dots. It spreads outward at the music's pace
  and fades over eight cycles, so its distance from the middle is how long ago it was born.
- Two dark lids open with the level. A silence closes them to a slit, and so does a breakdown,
  until the next turn.
- The forms are Eye, Flower and Mandala, which take turns at the pace of the evolution pacer, and
  Vortex, which runs for one cycle on a drop or a surge: the pupil opens, the rings fly inward and
  the petals part into a magenta and a cyan image that slide back together.
- A kick dilates the pupil, a snare throws shards off the petal tips, and a hat sparkles there.
- Iris has its own Artist look: the colours of Prism, which Iris showed by default before it had a
  look. Under that look its hues walk the whole circle of Prism.
- No colour holds more than 0.76 of its light in red. A red or orange hue loses chroma until it
  fits, so no palette draws a saturated red.

## Pipe, a flight forward

`Pipe` is one shader: a tube whose wall is lit cells, each ring one past spectrum wrapped round the
tube with the bass along the floor and the treble across the ceiling.

- Rings are born at the far point, one for every sixteenth note, and stream toward the viewer. The
  nearest rings are also lit by the live spectrum, in full at the mouth, so a hit is felt at the camera.
- The tube bends with the stereo balance and the spectral centroid, and the camera banks into the
  bend. Past rings curve into view on the inside of a bend.
- The forms are Round, Square and Hex, which the evolution pacer takes turns through, Chamber (a
  drop doubles the radius for about a cycle at light speed), Throat (a breakdown narrows the tube to
  half speed and lit edges) and Fork (a birth splits the far point and the lane glides to one
  branch over a cycle). The form is published through `Visualization.forms`.
- Cells take their hue from the palette, the cool end at the floor and the warm end at the ceiling,
  walked by the genes, with a new accent at each section. A new peak still burns white. The live
  waveform runs as two rails along the floor, bright at the mouth.
- A kick squeezes the tube and pushes the flight on for a moment, with a small flare on the nearest
  rings. A snare sends a bright ring rushing in from the far point. Hats throw sparks. Light follows
  the level.
- **Look.** Pipe has its own Artist look with the stops of Prism, the colours it showed under
  Artist before it had a look. The sparks still walk Prism's whole hue circle.
- **Flash limits.** The gaps between rings travel with the rings, so each gap darkens the finished
  picture by at most 0.06 in linear light. On dark cells the gaps stay black. A cell jumps up at
  most once in half a second and rises slowly in between. Each stretch of the rails takes a louder
  swing at once and lets it go slowly. The finished colour keeps red under 0.7 of its light, so no
  palette draws a saturated red.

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
- A lit cell rises. Its walls and the gap around its cap turn to glass. Every cap stays dark
  brushed graphite. A dark wall catches the light of a lit cell in front of it.
- A low hit sends a wave of light along the channel. The wave reaches the next cell about 70 ms
  later. Between hits a slow swell of light drifts up the channel.
- The glass shows a scheme of three acid hues. Bands of the hues lie along the channel and flow
  toward its high end as fast as the music is loud. Each low hit turns the hues one step further
  as its wave passes, so the colour moves out from the low end.
- A section change brings a new scheme, a drop one of two hot schemes and a breakdown a cool, darker
  one. The new scheme spreads from the loudest cell as a front, about 75 ms a cell.
- Each face of a prism shows its own place in the scheme, and the foot of a wall shows the next
  hue, so the walls shimmer.
- Under the Artist palette the hues are lime, cyan, ultraviolet, magenta and hot yellow. Under any
  other palette they come from the palette's own range. No glass colour is a saturated red.
- The metal is the same in every palette. Treble puts a pale glint on the bevels of lifted cells.
- The forms are Vein (one channel), Branches (the channel with side branches) and Links (short
  chains of cells along the channel). A section change moves the light to the next form over
  about 1.4 s, a drop brings Branches and a breakdown brings Links. A birth grows a short offshoot
  from the channel. The form is published through `Visualization.forms`.
- Reduced motion keeps a fifth of the lift and puts the rest into the glass light. The drift
  slows too.
- The camera does not move. In silence the hive is an unlit relief and stands still.

## Bars, edge to edge

`Bars` draws the spectrum as flat columns that fill the screen from edge to edge. Behind each column
stand two darker copies of it, its memories, which fall slower and show the hit that just passed.

- A wide view has 24 columns, a square one 18 and a tall one 12. The analyser bands keep the fixed
  height map: the sensitivity in dB, the frequency balance and the height curve. The bands are then
  grouped onto the columns.
- A column is up within a tenth of a second and falls with a time constant of 0.15 s. The two
  memories fall with a constant acceleration, 1.9 and 0.55 of the height a second squared, and never
  sink below the column.
- A column rises at most three times in any second. After three rises it waits near its top, so a sound
  that pulses fast does not make it flash.
- A hit widens its column and pushes the neighbours aside for a moment. A flat light strip marks the
  top of a column that rises. Reduced motion turns both off as it goes to zero.
- Two neighbours share one whole pixel edge, so no line shows between them. There is no camera move,
  trail or glow.
- The forms are Even, with columns of one width, and Deep, with wide bass columns. A morph moves
  between them over several cycles. A birth sends one wave of width through the row. The form is
  published through `Visualization.forms`.
- Under the Artist palette the row runs from amber through orange, pink and violet to blue, on a
  near-black ground. A warm column leaves a plum memory, because a dark orange is a brown.
- Another palette colours the row with its own ramp. A dark part of the ramp is lifted, so a column
  is always lighter than its memories. No colour holds more than 0.76 of its light in red.

## Ocean Mist, a sea that remembers

`Ocean Mist` draws a night sea under a fixed moon. Each sound travels from the near water out to
the horizon.

- The sea is a history of the waveform: 96 rows, 30 for each heard second. The newest row lies at
  the bottom edge, and a row reaches the horizon about three seconds after it was heard. The rows
  are written on heard time, so a pause holds the sea and a seek or a new song clears it.
- Each row keeps what was captured with it: its waveform, its share of a low hit's lift, its part
  of the spectrum, its treble and its level. A low hit lifts the newest rows in a smooth lobe, and
  that crest rolls out with its rows. The hit also leaves light on the crest, which fades in about
  two seconds. Nothing scales the whole sea by the music of the moment.
- The sea is inked in families of fine teal lines read from the rows at fractional ages. A nearer
  line hides what lies behind it. Far lines thin out before they would crowd closer than about
  1.3 pixels. The level sets how bright the lines, the sky and the mist are, so a quiet passage
  reads as a darker night. The moon and its reflection keep their light.
- The moon's reflection is a broken strip of soft silver slivers of many sizes under the moon, with
  a faint sheen on the water below them. It is narrow at the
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
  height and a tall view at 0.35. A tall view shows a narrower piece of the same water, so its
  waves keep their shape and its lines reach the horizon.
- Reduced motion lowers the waves. The lines then hold about half of their light, because a flat row
  passes a place all at once and would flash.
- A soft halo lies round the moon and grows a little with the bass. Faint fixed stars stand in the
  sky. They glint slowly, and more with treble.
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

## Twin Bloom, a garden

`Twin Bloom` is a garden of radial blooms whose petals are bands. It has the spring that answers a
kick with lookahead, the sparkles on a hat, the throw on a drop and the buds of a breakdown.

- The garden starts as one bud on a short stem. Each birth plants a new bloom in the free place
  nearest to where the mix puts it: across from the stereo balance, and further back the brighter
  the sound. The sixth birth replaces the oldest bloom.
- The birth order picks each bloom's height, slant and number of petals, so five neighbours are five
  different flowers. A stem grows with the energy heard since the birth. It has two leaves, and the
  live waveform runs along it.
- The elements of a bloom go from the bass in the inner ring to the treble in the outer ring. The
  length of an element runs from 0.2 of its full length for a silent band to all of it at full
  level. In silence the petals fold in a little more.
- The heart is a seed head. A kick lights the seeds from the middle outward, then reaches each ring
  a moment after the one inside it.
- A petal is folded along its middle and lit from the upper left. A disc hangs on a thread from the
  heart.
- A petal that a snare tears off sinks, rocks from side to side and lies on the ground for four
  seconds while it fades. A small new petal is already in its place, so a bloom does not blink.
- The forms are Bud, Bloom, Field and Storm, named by what the garden shows and published
  through `Visualization.forms`. At each change of form the blooms open or wilt with the slow
  level over two cycles.
- The view is fixed, with no orbit. One sway on the cycle moves the roots half as far as the blooms.
- Each bloom takes its own place on the palette by birth order, walked by the genes and leaned
  toward the key, so a garden holds several flowers. The rings of one bloom sit a step apart on
  the palette. The ground takes the palette's low colour, and each bloom lights it at its root. Light
  follows the level, with a floor in silence.
- Under Artist, Twin Bloom shows its own look: the colours of Prism, and each bloom walks Prism's
  whole hue circle. Another palette colours the garden as before.

## Thin Ice, a lake as big as the song

`Thin Ice` keeps one ring per hit, with the waveform and the spectrum frozen at the hit and the
rings spaced evenly on the beat. It also keeps the white crossings, the cracks, the creep before a
drop and the break on a drop.

- The lake is a map of the mix. Across the screen is the stereo balance. The long side runs from
  bass to treble, from the left of a landscape screen and from the bottom of a portrait one.
- Kicks ring at the bass end, snares in the middle and hats at the treble end. Every hit also goes
  into the shared impulse list.
- The two wells slew to the two loudest quarters of the bands. A well that no hit rang for a beat
  rings by itself, as strong as its quarter is loud, so a held tone still draws the map. A birth
  hands the loudest quarter to the other well.
- A newborn ring bends with the waveform by up to 12 percent of the short side and settles as it
  spreads.
- Hats lay snow into a drift, a memory field with an eight second half life that creeps slowly.
  Snow that falls on a young ring front settles along it. On a device without runtime shaders the
  drift is not drawn.
- The forms are Lake, Frost, Shatter and Underwater, published through `Visualization.forms`. A
  breakdown brings Frost, and lace grows inside the rings. A drop breaks the ice (Shatter), and
  the lake goes under water when the pieces have sunk. Under water the rings are caustic light and
  hats send up bubbles, until the next section or eight cycles freeze a new lake. Each morph turns
  the glide and swaps the wells.
- The camera glides over the lake on the slow cycle and dives over a cycle after a drop. It never
  cuts, and a pause holds it. Light follows the level.
- A hat makes the white crossings glint, at most once every 0.4 heard seconds, so a fast hat line
  stays inside the flash policy.
- Under Prism the rings are cyan and orchid on near-black water. Under Artist, Thin Ice shows its
  own look, which holds the same colours. Any other palette gives its own pair.

## Fracture, a shattered corridor

`Fracture` keeps its flight down a corridor whose floor and ceiling are the spectrum. It keeps
the page's loudness laws for the flight, the squeeze and the hue, and the page's clipping. The
one slit is now a cracked plane of many shards.

- Each of the 64 strips shows its own time slice of the spectrum, four heard seconds across the
  corridor, so the corridor is a spectrogram you fly into. Each shard tilts by its own level,
  alternate shards the other way.
- The roll turns one way in the first half of each cycle and back in the second, faster when
  louder. A morph turns the roll and every shard's tilt the other way.
- Tariq Soliman's Silk flies over the corridor as glass dust: one hexagon per band of 512, with
  its log scale, its thirty unit climb and its four way mirror. Fracture absorbed it.
- Twelve cracks of light lie on the floor and the ceiling. The main crack runs down the middle of
  the floor and carries the live waveform. A kick runs four cracks again from their start, a
  snare flips a pane of four shards, a hat glints the dust, and a birth grows a new crack network.
- The forms are Corridor, Spiral (the roll at full speed), Shatter (a drop bursts the shards
  outward for one cycle) and Fuse (a breakdown stops the tilt and the roll, and the cracks heal
  into one plane until the music turns). They are published through `Visualization.forms`.
- The flight runs at half the page's speed with no drive and at the page's speed at full drive.
  Nothing rolls on the level alone.
- On Prism the strips keep the page's one hue from the loudness. On any other palette each column
  takes its hue from the palette by band and by the slow colour walk. The hue turns up to 30
  degrees toward the key.
- The page's white clear is a dim space now, and the flat ground keeps a faint glow near the
  camera. Light follows the level, with a quarter kept in a silence.
- Under Artist, Fracture shows its own look. The look holds Prism's colours, so Fracture looks the
  same under Artist as on Prism.

## Glitch, clean scan fields that tear on a hit

`Glitch` draws a clean signal, so that a fault on a hit stands out.

- A white trace of the newest waveform runs across a band of dirty black in the middle third. The
  trace smooths the mono scope with a Gaussian into 48 points, with the shared gain applied once
  and a fixed display range of 10. The slow part of the window is taken out, so the trace is a
  smooth wave around a zero axis that never moves. Each point eases toward its new height with a
  0.1 s time constant, so hiss stays small and one shape flows into the next. The line is drawn
  as a curve through the points.
- A low hit swells the shape, lands faster and thickens the line by up to 0.8 of its width, so the
  kick is the clearest move. A pause holds the shape, and a seek or a new song clears it.
- The trace's light is capped so that its densest strip gives one flash cell at most 0.08 of linear
  light, and the band never flashes.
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

The factor falls at once and comes back slowly, by at most 0.09 of the light in 0.3 seconds. A
drawing whose light does not follow the level multiplies a steady light by it, so a factor that
jumped back would be a flash of its own (#1456). The guard counts in linear light, and
`lightScale` is the same decision as a factor on an encoded colour or on an alpha.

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

It counts by place, the way a flash analyser does. The picture is cut into 16 by 9 cells. Each
pixel is compared with itself 0.3 seconds earlier, which is the time a flash takes at the policy's
own rate. A change of at least 0.10 in light is a swing, and two opposing swings are one flash at
that pixel. A cell flashes as often as a quarter of its pixels do, and the reading is the busiest
cell. So a small bright patch counts as much as the whole screen, which is what refusing the area
exception means in practice (#971).

`CellFlashClipsTest` is what makes that number worth anything. It feeds the counter clips whose
answer is known, and every clip that must fail has a twin that must pass: a full-field flash four
and three times a second, a patch of a twentieth of the picture, a fine checkerboard that inverts
in place, and patterns that move.

Three earlier versions of this counter each gave a different verdict on the catalogue, and none of
them had been measured against anything. The first averaged the whole frame, which reads a drawing
whose bars grow on the beat as a flash and called seventeen drawings of the old 78-drawing
catalogue unsafe. The second compared
each frame with the last turning point, which cannot tell a jump after a long rest from a slow
drift, and called sixty-five of the old catalogue unsafe. Brightness changes were made against the first reading and
then taken back out. Calibrate the counter before trusting it about a drawing.

**What it cannot see, measured.** A drawing draws its own bright marks, and the guard reads only
the shared light, so a picture that flashes through what it draws passes the guard. Each drawing
has to keep its own marks inside the policy. The capture test last ran on 2026-12-23, on the 16
drawings of the catalogue, on the JVM with software drawing at 160 by 100. None of them crosses the
policy in the captured output, and none flashes saturated red. It reads each drawing on the drum
loops, on chords that are held, repeated and cut short, on a song that breaks down and drops, on ten
seconds of real music, in every palette, on a phone in portrait, with every control at its highest,
on the canvas path, and while the palette changes twice a second (#1105, #1259, #1456). With reduced
motion on, every drawing stays inside the policy too.

Contour, Pipe, Odyssey and Bars crossed the policy when this counter was new, at up to eight flashes
(#971). The count by cells stayed, and the drawings changed: their own marks move or light up less
often where they would pass a cell too fast. Several drawings reach three, the limit itself.

These songs are not every kind of music. Measured by hand with the same counter on 2026-12-23, the
drum loop without its hats at 190 beats a minute brings Alchemy 1 and Pipe to four, and hats alone at
150 bring Twin Bloom to four. The other drawings stay at three or less on both.

The test also prints the widest area that swung together for every drawing, so one that is close to
the limit is visible before it crosses it.

**The allowed light reaches every drawing.** The guard cannot dim a finished frame. It lowers
`VizRenderState.lightScale`, and each drawing scales its own light by it. `FlashGuardReachTest`
renders every drawing at full and at half the allowed light, and the half render must be dimmer.

**Changes of drawing.** A change composes two scenes, and the capture test renders one at a time.
Each drawing of a change keeps its own finishing pass on its own share of the screen, so the glow of
one never lies over the other. A drawing that paints the whole screen is also mixed as the picture it
shows alone: its front goes into the same layer as its echo layer. A front faded on its own lay over
its own half-faded picture and lit it, which made changes into Alchemy 1 flash four times a second.
Other drawings sit on the ground, and their fronts still fade over the mixed picture.
`TransitionPairsTest` runs pairs of drawings through real directed changes and counts general and
saturated red flashes. The gate runs 24 pairs, and setting `AUDIOVIZ_ALL_PAIRS` runs all 240.
`StrobeCut` alternates the two scenes about four times inside one change, so it is out of every
default profile; it stays in `VizTransition` for a caller that asks for it by name and owns that
decision.

## Reduced motion, and turning the picture off

`AudioVizState.reducedMotion` keeps the spectrum, the colours and the shapes, and damps what throws
the picture about: the camera's punch, shake, roll and cuts, the trail's swim, and the flash
guard's allowance, which drops to none for the shared light. Every change of drawing becomes a plain
fade. That is not a promise of no flashing: a drawing's own marks and the finishing pass are outside
the guard, and what the flash capture test measures is that the output stays inside the general
policy of at most three flashes a second. A preferred way that a caller
sets still wins, except the strobe, which is never used. The camera still wanders slowly, because a
still picture with a moving spectrum in it reads as broken rather than as calm.

`rememberAudioVizState` starts the setting from the system's own: Reduce Motion on iOS and
macOS, the `prefers-reduced-motion` query in a browser, and Remove animations on Android, which
sets the animator duration scale to zero. The desktop JVM has no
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
