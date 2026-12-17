package io.github.yuroyami.kiteplayer.audioviz.viz.shader

/**
 * Night Drive's background in one analytic pass: the sky, the striped sun, the land, the sea and
 * the wet road. No height marching, bake, readback or depth refinement.
 *
 * Every length is a share of the view's height, so a fixture renders the same at any size of the
 * same aspect. The ground inverts the projection of [NeonLoFiFlight] exactly: a row gives the
 * distance, a column the road-local x, and `nDelta` is the same route as `NeonLoFiFlight.delta`.
 * World noise along the road repeats every [NeonLoFiSky.Z_PERIOD] units, and the host hands the
 * travel's remainder of that period, so the pattern never jumps however long the drive.
 */
internal object NeonLoFiSky {
    /** The period of every pattern along the road, in world units. */
    const val Z_PERIOD = 128.0

    /** How brightly a loud band's wet lane mirrors the horizon glow. */
    const val STAIN = 1.2f
    /** The sun's bands: how many, where the first sits and how far they reach down, in radii from the centre. */
    const val STRIPES = 7
    const val STRIPE_FROM = -0.05f
    const val STRIPE_SPAN = 0.72f
    /** A band's half width at the first band, and how much it grows by the last. */
    const val GAP_MIN = 0.028f
    const val GAP_GROW = 0.025f
    /** How much of the sky's light shows through a band. */
    const val GAP_SHADE = 0.3f
    /** How brightly a low hit's puddle, a body hit's rail and the rain light the road. */
    const val PUDDLE_WASH = 0.04f
    const val RAIL_WASH = 0.05f
    const val RAIN_MIRROR = 0.35f
    /** How brightly a grain of the wet asphalt glints at full treble. */
    const val GLINT = 0.35f
    /** How brightly a glint on the far sea shines. */
    const val SEA_GLINT = 0.25f
    /** How much wider the sun's reflection grows at full bass. */
    const val BASS_WIDTH = 0.8f
    /** How much brighter and longer the reflection's streaks grow at full bass. */
    const val BASS_LIGHT = 0.3f
    /** The widest aspect the reflection's width follows, so a landscape view keeps it narrow. */
    const val REFLECT_ASPECT = 0.75f
    /** How far the bass spreads the reflection's side streaks, and how bright they are. */
    const val SPREAD_BASS = 2f
    const val SPREAD_LIGHT = 1f
    /** How much a low hit's puddle lights the side streaks. */
    const val PUDDLE_SPREAD = 1.6f
    /** The most puddle the wheel tracks' streaks show, whatever the Hit accents control asks. */
    const val PUDDLE_CAP = 0.7f
    /** The pitch of the wet road's vertical streaks, as a share of the view's height. */
    const val STREAK_PITCH = 0.011f

    val SOURCE = """
const float STAIN = $STAIN;
const int STRIPES = $STRIPES;
const float STRIPE_FROM = $STRIPE_FROM;
const float STRIPE_SPAN = $STRIPE_SPAN;
const float GAP_MIN = $GAP_MIN;
const float GAP_GROW = $GAP_GROW;
const float GAP_SHADE = $GAP_SHADE;
const float PUDDLE_WASH = $PUDDLE_WASH;
const float RAIL_WASH = $RAIL_WASH;
const float RAIN_MIRROR = $RAIN_MIRROR;
const float GLINT = $GLINT;
const float SEA_GLINT = $SEA_GLINT;
const float BASS_WIDTH = $BASS_WIDTH;
const float BASS_LIGHT = $BASS_LIGHT;
const float REFLECT_ASPECT = $REFLECT_ASPECT;
const float STREAK_PITCH = $STREAK_PITCH;
const float SPREAD_BASS = $SPREAD_BASS;
const float SPREAD_LIGHT = $SPREAD_LIGHT;
const float PUDDLE_SPREAD = $PUDDLE_SPREAD;
const float PUDDLE_CAP = $PUDDLE_CAP;
const float Z_PERIOD = $Z_PERIOD;
uniform float3 nSkyTop;
uniform float3 nSkyLow;
uniform float3 nSunTop;
uniform float3 nSunLow;
uniform float3 nAsphalt;
uniform float3 nLand;
uniform float3 nFarLand;
uniform float3 nSea;
uniform float3 nLamp;
uniform float3 nWarm;
uniform float4 nLight; // ground exposure, sky exposure, wetness, visible share of the sun
uniform float4 nView;  // horizon, Fx / H, Fy / H, eye height
uniform float4 nSun;   // centre x and y, radius, haze
uniform float4 nArcs;  // each arc's sine and cosine at the car
uniform float4 nArcK;  // each arc's amplitude and angular frequency
uniform float4 nRoute; // bend, camera x, travel modulo the period, treble
uniform float4 nScene; // sea, rain, puddle, tape finish
uniform float4 nStainA; // wetness of the road's eight stains, left to right
uniform float4 nStainB;
uniform float4 nLampA; // head x and y, distance, light
uniform float4 nLampB;
uniform float4 nLampC;
uniform float4 nLampD;
uniform float4 nRail;  // the rail's colour and its light
uniform float nBass;   // the slow bass, which widens the reflection
uniform shader nRidges;

// The shoulder, a red limit and the sRGB transfer, as NeonLoFiPaint.display.
float3 nDisplay(float3 light) {
    float3 t = max(float3(0.0), light);
    float peak = max(t.r, max(t.g, t.b));
    float rolled = 0.75 + 0.25 * (1.0 - exp(-(peak - 0.75) / 0.25));
    t *= peak > 0.75 ? rolled / peak : 1.0;
    float sum = t.r + t.g + t.b;
    if (sum > 0.0 && t.r > 0.74 * sum) {
        float lift = (t.r / 0.74 - sum) * 0.5;
        t.g += lift; t.b += lift;
    }
    t = min(t, float3(1.0));
    return mix(12.92 * t, 1.055 * pow(max(t, float3(0.00001)), float3(1.0 / 2.4)) - 0.055, step(float3(0.0031308), t));
}

// How far the road d ahead has turned away from the car's tangent, as NeonLoFiFlight.delta.
float nDelta(float d) {
    float s = nRoute.x * d * d * 0.5;
    s += nArcK.x * (nArcs.x * (cos(nArcK.y * d) - 1.0) + nArcs.y * (sin(nArcK.y * d) - nArcK.y * d));
    s += nArcK.z * (nArcs.z * (cos(nArcK.w * d) - 1.0) + nArcs.w * (sin(nArcK.w * d) - nArcK.w * d));
    return s;
}

// The square of [v]; pow with a negative base is undefined in SkSL.
float nSq(float v) { return v * v; }

// Value noise whose cells repeat every period rows, so world patterns survive the travel's wrap.
float nNoise(float2 q, float period) {
    float2 cell = floor(q);
    float2 into = fract(q);
    into = into * into * (3.0 - 2.0 * into);
    float y0 = mod(cell.y, period);
    float y1 = mod(cell.y + 1.0, period);
    float a = hash21(float2(cell.x, y0));
    float b = hash21(float2(cell.x + 1.0, y0));
    float c = hash21(float2(cell.x, y1));
    float d = hash21(float2(cell.x + 1.0, y1));
    return mix(mix(a, b, into.x), mix(c, d, into.x), into.y);
}

// The air: the sky's gradient, the static glow round the sun and the haze along the horizon.
float3 nAir(float2 p) {
    float hz = nView.x;
    float up = clamp((hz - p.y) / hz, 0.0, 1.0);
    float3 sky = mix(nSkyLow, nSkyTop, smoothstep(0.0, 0.75, pow(up, 0.5)));
    float r = nSun.z;
    float beyond = max(length(p - nSun.xy) - r, 0.0);
    float glow = exp(-beyond / (r * 0.8)) * 0.5 + exp(-beyond / (r * 3.2)) * 0.2;
    float haze = exp(-max(hz - p.y, 0.0) / 0.045) * (0.45 + 0.5 * nSun.w);
    return sky + nSunLow * 0.12 * glow + mix(nSkyLow, nSunLow, 0.3) * haze * 0.12;
}

float3 nSky(float2 p, float aspect) {
    float hz = nView.x;
    float aa = 1.0 / uResolution.y;
    float3 col = nAir(p);
    // The sun stands still: its size, stripes and light never follow a beat.
    float r = nSun.z;
    float dist = length(p - nSun.xy);
    float disc = 1.0 - smoothstep(r - aa, r + aa, dist);
    float yy = (p.y - nSun.y) / r;
    float pixel = aa / r;
    float cut = 1.0;
    // Seven bold bands across the lower half, thin near the middle and wider toward the horizon.
    for (int k = 0; k < STRIPES; k++) {
        float fk = float(k) / float(STRIPES - 1);
        float centre = STRIPE_FROM + STRIPE_SPAN * fk;
        float gapHalf = GAP_MIN + GAP_GROW * fk;
        cut *= smoothstep(gapHalf - pixel, gapHalf + pixel, abs(yy - centre));
    }
    float3 sun = mix(nSunTop, nSunLow, smoothstep(-0.85, 0.9, yy)) * 1.7;
    col = mix(col, mix(col * GAP_SHADE, sun, cut), disc);
    // The land: the far ridge, then the near ridge and the headland, from the host's table.
    float u = clamp(p.x / aspect, 0.0, 1.0) * 255.0 + 0.5;
    float above = hz - p.y;
    float farRidge = nRidges.eval(float2(u, 1.5)).r * 0.5;
    float nearRidge = nRidges.eval(float2(u, 0.5)).r * 0.5;
    float3 farLand = mix(nFarLand, nAir(float2(p.x, hz)) * 0.55, exp(-above / 0.035) * 0.6);
    col = mix(col, farLand, 1.0 - smoothstep(farRidge - aa, farRidge + aa, above));
    col = mix(col, nLand, 1.0 - smoothstep(nearRidge - aa, nearRidge + aa, above));
    return col * nLight.y;
}

// Thin vertical streaks of the wet road: columns fixed on screen, broken along the road as it streams
// past, so reflected light stretches toward the viewer instead of spreading as a wash.
// [from] sets how sparse they are: a higher value leaves fewer, thinner streaks.
float nStreaks(float px, float zw, float pitch, float from) {
    float n = nNoise(float2(px / pitch, zw * 0.5), 64.0);
    return smoothstep(from, from + 0.3, n);
}

float nStain(float x) {
    float at = clamp((x + 3.25) / 6.5, 0.0, 1.0) * 8.0 - 0.5;
    float s = 0.0;
    s += nStainA.x * max(0.0, 1.0 - abs(at - 0.0));
    s += nStainA.y * max(0.0, 1.0 - abs(at - 1.0));
    s += nStainA.z * max(0.0, 1.0 - abs(at - 2.0));
    s += nStainA.w * max(0.0, 1.0 - abs(at - 3.0));
    s += nStainB.x * max(0.0, 1.0 - abs(at - 4.0));
    s += nStainB.y * max(0.0, 1.0 - abs(at - 5.0));
    s += nStainB.z * max(0.0, 1.0 - abs(at - 6.0));
    s += nStainB.w * max(0.0, 1.0 - abs(at - 7.0));
    return s;
}

// A lamp's streak on the wet road: a band down from its foot toward the viewer, on the asphalt only.
float nLampStreak(float4 lamp, float2 p, float x, float d, float zw) {
    if (lamp.w <= 0.0) return 0.0;
    float hz = nView.x;
    float foot = hz + nView.z * nView.w / lamp.z;
    float mirror = 2.0 * foot - lamp.y;
    float reach = (mirror - foot) * (1.0 + nLight.z);
    float w = 0.18 * nView.y / lamp.z;
    float across = exp(-nSq((p.x - lamp.x) / w));
    float down = smoothstep(foot, foot + (mirror - foot) * 0.25, p.y) * (1.0 - smoothstep(foot + reach * 0.5, foot + reach, p.y));
    float ripple = mix(1.0, smoothstep(0.25, 0.75, nNoise(float2(x * 0.7, zw * 5.0), 640.0)), smoothstep(5.0, 25.0, d) * 0.8);
    return across * down * ripple * lamp.w * (1.0 - smoothstep(5.2, 5.8, x));
}

float3 nGround(float2 p, float aspect) {
    float hz = nView.x;
    float below = max(p.y - hz, 0.00001);
    float d = nView.z * nView.w / below;
    float x = (p.x - 0.5 * aspect) * d / nView.y - nDelta(d) + nRoute.y;
    float zw = nRoute.z + d;
    float foot = d / (uResolution.y * nView.y);
    float treble = nRoute.w;
    // The materials: wet violet asphalt, a recessed shoulder, the hills on the left, the sea on the right.
    float road = 1.0 - smoothstep(3.25 - foot, 3.25 + foot, abs(x));
    float sea = smoothstep(3.9, 6.0, x) * nScene.x;
    float detail = 1.0 - smoothstep(20.0, 60.0, d);
    float mottle = nNoise(float2(x * 0.6, zw * 0.5), 64.0);
    float3 asphalt = nAsphalt * (0.88 + 0.2 * mottle * detail);
    // Tyre strips: the wheels have polished two darker, glossier bands in each lane.
    float tyres = exp(-nSq((abs(abs(x) - 1.62) - 0.85) / 0.32)) * detail;
    asphalt *= 1.0 - 0.18 * tyres;
    float3 shoulder = nAsphalt * 0.7;
    float3 land = nLand * 1.25;
    float3 water = mix(nSea, nAir(float2(p.x, hz)) * 0.35, smoothstep(8.0, 160.0, d));
    float3 off = x < 0.0 ? mix(shoulder, land, smoothstep(3.5, 3.9, -x)) : mix(mix(shoulder, land, smoothstep(3.5, 3.9, x)), water, sea);
    float3 col = mix(off, asphalt, road);
    // Wet surfaces: the road with its stains, and the sea.
    float stain = nStain(x);
    float wet = nLight.z * (0.75 + 0.35 * stain) * road + sea * 0.9 + (1.0 - road) * (1.0 - sea) * 0.15;
    // The road's reflections gather in thin vertical streaks rather than broad washes.
    float lines = nStreaks(p.x, zw, STREAK_PITCH, 0.5);
    // The bands' wet lanes mirror the glow over the horizon in thin streaks, more of them on a louder lane.
    float sparse = nStreaks(p.x + 0.21, zw, STREAK_PITCH, 0.62 - 0.45 * min(stain, 1.0));
    col += mix(nSkyLow, nSunLow, 0.3) * stain * STAIN * road * mix(0.08, 2.0, sparse) * (1.0 - smoothstep(40.0, 120.0, d));
    // A low hit's puddle lights streaks along the wheel tracks, a body hit lights the rail's side,
    // and rain mirrors the sky.
    float close = 1.0 - smoothstep(15.0, 70.0, d);
    float tracks = exp(-nSq((abs(x - nRoute.y) - 0.85) / 0.6));
    float glints = nStreaks(p.x + 0.53, zw, STREAK_PITCH, 0.58);
    // The track streaks are bright, so a strong Hit accents control may not push them further.
    col += nWarm * min(nScene.z, PUDDLE_CAP) * PUDDLE_WASH * road * close * tracks * glints * 12.0;
    col += nRail.rgb * nRail.w * RAIL_WASH * smoothstep(-1.0, 3.2, x) * max(road, sea) * close;
    col += mix(nSkyTop, nSkyLow, 0.5) * nScene.y * RAIN_MIRROR * road * mix(0.3, 1.8, lines) * (1.0 - smoothstep(40.0, 160.0, d));
    // Fixed grains of the wet asphalt glint while the treble is high, away from the car.
    float grain = step(0.8, hash21(float2(floor(x * 2.5), mod(floor(zw), Z_PERIOD))));
    col += nSunTop * grain * treble * GLINT * road * smoothstep(5.0, 9.0, d) * (1.0 - smoothstep(30.0, 60.0, d));
    // The sun's reflection: a narrow band under it, widening toward the viewer, broken by ripples
    // stretched sideways. Near the car the ripples soften, so a pixel never blinks as they pass.
    float t = clamp(below / (1.0 - hz), 0.0, 1.0);
    float width = mix(0.0075, 0.055, pow(t, 0.8)) * min(aspect, REFLECT_ASPECT) * (1.0 - 0.3 * treble) * (1.0 + BASS_WIDTH * nBass);
    float column = exp(-nSq((p.x - nSun.x) / width));
    // Inside the column the light runs in streaks toward the viewer, with a steady core under the sun.
    float core = exp(-nSq((p.x - nSun.x) / (width * 0.3)));
    float shimmer = nStreaks(p.x - nSun.x + 0.37, zw, STREAK_PITCH * 0.7, 0.42);
    column *= max(core, mix(0.2, 1.3, shimmer)) * (1.0 + BASS_LIGHT * nBass);
    // The bass spreads the light sideways in thin streaks across the lanes, wider on a wide view,
    // and a low hit's puddle lights those streaks up.
    float spreadWidth = mix(0.0075, 0.055, pow(t, 0.8)) * aspect * (0.3 + SPREAD_BASS * nBass) * (1.0 - 0.3 * treble);
    column += exp(-nSq((p.x - nSun.x) / spreadWidth)) * shimmer * (SPREAD_LIGHT + PUDDLE_SPREAD * nScene.z);
    float fresnel = mix(0.55, 1.0, smoothstep(3.0, 40.0, d));
    float rough = nNoise(float2(x * 0.9, zw * 4.0), 512.0);
    float contrast = clamp(mix(0.15, 0.8, smoothstep(6.0, 30.0, d)) * (1.0 + 0.5 * treble), 0.0, 0.95);
    float broken = mix(1.0, smoothstep(0.3, 0.72, rough), contrast);
    float sheen = column * fresnel * broken * nLight.w * wet * (1.0 + 0.5 * nScene.z);
    col += nWarm * sheen * 0.5;
    // The rail's cyan sheen on the wet road beside it, brighter for a moment after a body hit.
    col += nRail.rgb * exp(-nSq((x - 3.15) / 0.3)) * wet * (0.05 + 0.3 * nRail.w) * (1.0 - smoothstep(10.0, 60.0, d));
    // The lamps' shorter streaks, under the lamps the host found on the road.
    float lamps = nLampStreak(nLampA, p, x, d, zw) + nLampStreak(nLampB, p, x, d, zw) +
        nLampStreak(nLampC, p, x, d, zw) + nLampStreak(nLampD, p, x, d, zw);
    col += nLamp * lamps * wet * 0.4 * mix(0.5, 1.3, lines);
    // Distant glints on the sea, more of them and finer while the treble is high.
    float2 cell = float2(floor(x * 0.5), floor(zw * 1.5));
    float spark = step(0.975 - 0.07 * treble, hash21(float2(cell.x, mod(cell.y, 192.0))));
    col += nSunTop * spark * sea * smoothstep(20.0, 60.0, d) * (1.0 - smoothstep(150.0, 260.0, d)) * SEA_GLINT;
    // Far away the ground fades into the air over the horizon; the land keeps more of its dark.
    float fog = smoothstep(45.0, 300.0, d) * mix(0.45, 1.0, max(road, sea));
    return mix(col * nLight.x, nAir(float2(p.x, hz)) * nLight.y * 0.7, fog);
}

half4 main(float2 position) {
    float2 p = position / uResolution.y;
    float aspect = uResolution.x / uResolution.y;
    float3 col = p.y < nView.x ? nSky(p, aspect) : nGround(p, aspect);
    // The tape finish: a faint, static scan line, the same in every frame.
    col *= 1.0 - 0.06 * nScene.w * step(0.5, fract(position.y * 0.5));
    return half4(nDisplay(col), 1.0);
}
""".trimIndent()
}
