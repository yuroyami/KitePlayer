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

    /** The sun's bands: how many, where the first sits and how far they reach down, in radii from the centre. */
    const val STRIPES = 7
    const val STRIPE_FROM = -0.05f
    const val STRIPE_SPAN = 0.72f
    /** A band's half width at the first band, and how much it grows by the last. */
    const val GAP_MIN = 0.028f
    const val GAP_GROW = 0.025f
    /** How much of the sky's light shows through a band. */
    const val GAP_SHADE = 0.3f
    /** How brightly a body hit's rail and the rain light the road. */
    const val RAIL_WASH = 0.05f
    const val RAIN_MIRROR = 0.35f
    /** How brightly a sparkle in the sun's column glints at full treble. */
    const val GLINT = 1.4f
    /** How brightly a glint on the far sea shines. */
    const val SEA_GLINT = 0.25f
    /** How much wider the sun's reflection grows at full bass. */
    const val BASS_WIDTH = 0.8f
    /** How much brighter the sun's column grows at full bass. */
    const val BASS_LIGHT = 0.6f
    /** The widest aspect the column's width follows, so a landscape view keeps it narrow. */
    const val REFLECT_ASPECT = 0.75f
    /** How much a low hit's puddle flares the column and the lamp lines, and the most puddle that counts. */
    const val PUDDLE_FLARE = 2.5f
    const val PUDDLE_CAP = 0.8f
    /** The faint, smooth sheen of the wet asphalt away from the reflections. */
    const val SHEEN = 0.03f
    /** The rail's steady cyan glow on the road, and the light of a lamp's line. */
    const val RAIL_GLOW = 0.14f
    const val LAMP_LINE = 0.6f
    /** How much the low lanes widen and brighten the column, and how much the high lanes add to its sparkle and the sea's sheen. */
    const val LOW_WIDTH = 1.2f
    const val LOW_LIGHT = 1.5f
    const val HIGH_SPARKLE = 2f
    const val HIGH_SEA = 0.25f
    /** How much the slow low and high lanes tint the sky, and how far up from the horizon. */
    const val SKY_LOW_TINT = 0.6f
    const val SKY_HIGH_TINT = 0.5f
    const val SKY_TINT_REACH = 0.4f
    /** The light of the sun's column on the wet road. */
    const val COLUMN_LIGHT = 0.8f

    val SOURCE = """
const int STRIPES = $STRIPES;
const float STRIPE_FROM = $STRIPE_FROM;
const float STRIPE_SPAN = $STRIPE_SPAN;
const float GAP_MIN = $GAP_MIN;
const float GAP_GROW = $GAP_GROW;
const float GAP_SHADE = $GAP_SHADE;
const float RAIL_WASH = $RAIL_WASH;
const float RAIN_MIRROR = $RAIN_MIRROR;
const float GLINT = $GLINT;
const float SEA_GLINT = $SEA_GLINT;
const float BASS_WIDTH = $BASS_WIDTH;
const float BASS_LIGHT = $BASS_LIGHT;
const float REFLECT_ASPECT = $REFLECT_ASPECT;
const float PUDDLE_FLARE = $PUDDLE_FLARE;
const float PUDDLE_CAP = $PUDDLE_CAP;
const float SHEEN = $SHEEN;
const float RAIL_GLOW = $RAIL_GLOW;
const float LAMP_LINE = $LAMP_LINE;
const float COLUMN_LIGHT = $COLUMN_LIGHT;
const float LOW_WIDTH = $LOW_WIDTH;
const float LOW_LIGHT = $LOW_LIGHT;
const float HIGH_SPARKLE = $HIGH_SPARKLE;
const float HIGH_SEA = $HIGH_SEA;
const float SKY_LOW_TINT = $SKY_LOW_TINT;
const float SKY_HIGH_TINT = $SKY_HIGH_TINT;
const float SKY_TINT_REACH = $SKY_TINT_REACH;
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
uniform float4 nScene; // sea, rain, the puddle's eased flare, tape finish
uniform float4 nStainA; // wetness of the road's eight stains, left to right
uniform float4 nStainB;
uniform float4 nLampA; // head x and y, distance, light
uniform float4 nLampB;
uniform float4 nLampC;
uniform float4 nLampD;
uniform float4 nRail;  // the rail's colour and its light
uniform float nBass;   // the slow bass, which widens the reflection
uniform float2 nVoice; // the low and high lanes over several seconds
uniform shader nRidges;

// The shoulder, a red limit and the sRGB transfer, as NeonLoFiPaint.display.
float3 nDisplay(float3 light) {
    float3 t = max(float3(0.0), light);
    float peak = max(t.r, max(t.g, t.b));
    float rolled = 0.75 + 0.25 * (1.0 - exp(-(peak - 0.75) / 0.25));
    t *= peak > 0.75 ? rolled / peak : 1.0;
    t = min(holdRedLight(t, 0.74, 0.5), float3(1.0));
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

// Long clouds that catch the sun from below. The bands light them from left to right, bass to treble,
// and the drive carries them slowly. The pattern repeats on the travel's own period.
float3 nClouds(float3 col, float2 p) {
    float hz = nView.x;
    float up = (hz - p.y) / hz;
    float row = p.y * 15.0 + 1.6 * nNoise(float2(3.0, p.x * 1.5 + nRoute.z * 0.0625), 8.0);
    float at = p.x * 1.5 + nRoute.z * 0.0625;
    float body = 0.6 * nNoise(float2(row, at), 8.0) + 0.28 * nNoise(float2(row * 2.3 + 9.0, at * 3.0), 24.0) +
        0.12 * nNoise(float2(row * 5.0 + 21.0, at * 8.0), 64.0);
    float below = 0.6 * nNoise(float2(row + 0.55, at), 8.0) + 0.28 * nNoise(float2(row * 2.3 + 10.2, at * 3.0), 24.0) + 0.06;
    float band = nStain((p.x * uResolution.y / uResolution.x - 0.5) * 6.4);
    float cover = smoothstep(0.50 - 0.10 * band, 0.74, body) * smoothstep(0.05, 0.22, up) * (1.0 - 0.55 * smoothstep(0.7, 1.0, up));
    // The side that faces the sun glows, and the glow rises where the band under it is loud.
    float lip = clamp((body - below) * 3.0 + 0.35, 0.0, 1.0);
    float near = exp(-length(p - nSun.xy) / (nSun.z * 3.5));
    float3 dark = mix(col * 0.62, nSkyTop, 0.35);
    float3 lit = mix(nSkyLow, nSunLow, 0.35 + 0.5 * near) * (0.35 + 0.9 * near + 1.1 * band);
    return mix(col, mix(dark, lit, lip), cover * 0.8);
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
    // Over several seconds low music warms the lower sky and high music lightens it.
    sky += (nSunLow * SKY_LOW_TINT * nVoice.x + nSunTop * SKY_HIGH_TINT * nVoice.y) * exp(-max(hz - p.y, 0.0) / SKY_TINT_REACH);
    return sky + nSunLow * 0.12 * glow + mix(nSkyLow, nSunLow, 0.3) * haze * 0.12;
}

float3 nSky(float2 p, float aspect) {
    float hz = nView.x;
    float aa = 1.0 / uResolution.y;
    float3 col = nAir(p);
    // The first stars, high up where the sky is dark.
    float2 seat = floor(p * 46.0);
    float2 away = fract(p * 46.0) - 0.25 - 0.5 * float2(hash21(seat + 5.0), hash21(seat + 9.0));
    float star = step(0.93, hash21(seat)) * exp(-dot(away, away) * 420.0) * smoothstep(0.35, 0.95, (hz - p.y) / hz);
    col += mix(nSkyLow, nSunTop, 0.6) * star * (0.25 + 0.5 * nVoice.y);
    col = nClouds(col, p);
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
    // Mist lies at the foot of the near hills, and a few windows are lit in them while the highs play.
    float3 hill = mix(nLand, nAir(float2(p.x, hz)) * 0.3, exp(-above / 0.018) * 0.5);
    hill += nSunLow * 0.05 * exp(-max(nearRidge - above, 0.0) / 0.006) * exp(-abs(p.x - nSun.x) / (nSun.z * 2.5));
    float2 home = floor(float2(p.x * 90.0, above * 120.0));
    float2 pane = fract(float2(p.x * 90.0, above * 120.0)) - 0.5;
    float window = step(0.955, hash21(home + 31.0)) * exp(-dot(pane, pane) * 26.0) * step(0.004, above) * (1.0 - smoothstep(nearRidge * 0.45, nearRidge * 0.7, above));
    hill += nLamp * window * (0.25 + 0.6 * hash21(home + 3.0)) * (0.5 + 0.8 * nRoute.w);
    col = mix(col, hill, 1.0 - smoothstep(nearRidge - aa, nearRidge + aa, above));
    return col * nLight.y;
}

// A lamp's streak on the wet road: a band down from its foot toward the viewer, on the asphalt only.
float nLampStreak(float4 lamp, float2 p, float x, float d, float zw) {
    if (lamp.w <= 0.0) return 0.0;
    float hz = nView.x;
    float foot = hz + nView.z * nView.w / lamp.z;
    float mirror = 2.0 * foot - lamp.y;
    float reach = (mirror - foot) * (0.6 + 0.4 * nLight.z);
    float w = 0.12 * nView.y / lamp.z;
    float across = (p.x - lamp.x) / w;
    float down = smoothstep(foot, foot + (mirror - foot) * 0.15, p.y) * (1.0 - smoothstep(foot + reach * 0.5, foot + reach, p.y));
    float ripple = mix(1.0, smoothstep(0.3, 0.72, nNoise(float2(across * 1.4 + 7.0, zw * 4.0), 512.0)), smoothstep(3.0, 20.0, d) * 0.8);
    return exp(-nSq(across)) * down * ripple * lamp.w * (1.0 - smoothstep(5.2, 5.8, x));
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
    // Long swells roll in, taller with the bass, and their faces hold the sky's light.
    float swell = nNoise(float2(x * 0.09, zw * 0.5), 64.0) * 0.6 + nNoise(float2(x * 0.3 + 4.0, zw * 2.0), 256.0) * 0.4;
    water += nAir(float2(p.x, hz)) * smoothstep(0.62 - 0.14 * nBass, 0.85, swell) * (0.16 + 0.35 * nBass) * smoothstep(9.0, 26.0, d) * (1.0 - smoothstep(110.0, 240.0, d));
    float3 off = x < 0.0 ? mix(shoulder, land, smoothstep(3.5, 3.9, -x)) : mix(mix(shoulder, land, smoothstep(3.5, 3.9, x)), water, sea);
    float3 col = mix(off, asphalt, road);
    // Wet surfaces: the road and the sea. A loud band's lane reflects a little more.
    float stain = nStain(x);
    float wet = nLight.z * (0.75 + 0.35 * stain) * road + sea * 0.9 + (1.0 - road) * (1.0 - sea) * 0.15;
    float far = 1.0 - smoothstep(40.0, 160.0, d);
    // Away from the reflections the wet asphalt keeps only a faint, smooth sheen.
    col += mix(nSkyLow, nSunLow, 0.3) * SHEEN * wet * road * far;
    // A body hit lights the rail's side, and rain mirrors the sky.
    float close = 1.0 - smoothstep(15.0, 70.0, d);
    col += nRail.rgb * nRail.w * RAIL_WASH * smoothstep(-1.0, 3.2, x) * max(road, sea) * close;
    col += mix(nSkyTop, nSkyLow, 0.5) * nScene.y * RAIN_MIRROR * road * far;
    // A low hit's puddle flares the sun's column and the lamps' lines for a moment.
    float flare = 1.0 + PUDDLE_FLARE * min(nScene.z, PUDDLE_CAP);
    // The sun's column: one narrow band straight under the sun, no wider in landscape than in 4:3.
    // The slow bass widens and brightens it, the treble narrows it.
    float t = clamp(below / (1.0 - hz), 0.0, 1.0);
    float width = mix(0.0075, 0.055, pow(t, 0.8)) * min(aspect, REFLECT_ASPECT) * (1.0 - 0.5 * treble) *
        (1.0 + BASS_WIDTH * nBass + LOW_WIDTH * nVoice.x) * (1.0 + 0.3 * (flare - 1.0));
    float across = (p.x - nSun.x) / width;
    float column = exp(-nSq(across)) * (1.0 + BASS_LIGHT * nBass + LOW_LIGHT * nVoice.x);
    // Short horizontal ripple dashes stacked down the column. Near the car they grow longer and
    // softer, so a dash passing by never flashes a cell.
    float nearRipple = 1.0 - smoothstep(6.0, 28.0, d);
    float rough = mix(nNoise(float2(across * 1.4, zw * 4.0), 512.0), nNoise(float2(across * 0.9, zw), 128.0), nearRipple);
    float contrast = clamp(mix(0.85, 0.12, nearRipple) * (1.0 + 0.6 * treble), 0.0, 0.95);
    float broken = mix(1.0, smoothstep(0.3, 0.72, rough), contrast);
    float fresnel = mix(0.55, 1.0, smoothstep(3.0, 40.0, d));
    float sheen = column * fresnel * broken * nLight.w * wet * flare;
    col += nWarm * sheen * COLUMN_LIGHT;
    // The treble sets fine sparkles on the ripples inside the column, away from the car.
    float2 grainCell = float2(floor(across * 3.0), mod(floor(zw * 3.0), Z_PERIOD * 3.0));
    float grain = step(0.88 - 0.2 * treble, hash21(grainCell)) * exp(-nSq(across / 1.6));
    col += nSunTop * grain * (treble + HIGH_SPARKLE * nVoice.y) * GLINT * wet * nLight.w * smoothstep(10.0, 18.0, d) * (1.0 - smoothstep(60.0, 120.0, d));
    // The rail's cyan glow on the wet road beside it, brighter for a moment after a body hit.
    col += nRail.rgb * exp(-nSq((x - 3.15) / 0.35)) * wet * (RAIL_GLOW + 0.3 * nRail.w) * (1.0 - smoothstep(10.0, 60.0, d));
    // One short, thin line under each lamp, broken by the same ripples.
    float lamps = nLampStreak(nLampA, p, x, d, zw) + nLampStreak(nLampB, p, x, d, zw) +
        nLampStreak(nLampC, p, x, d, zw) + nLampStreak(nLampD, p, x, d, zw);
    col += nLamp * lamps * wet * LAMP_LINE * flare;
    // The high lanes lift the far sea's sheen.
    col += nAir(float2(p.x, hz)) * sea * HIGH_SEA * nVoice.y * smoothstep(8.0, 40.0, d);
    // Distant glints on the sea, more of them and finer while the treble is high.
    float2 cell = float2(floor(x * 0.5), floor(zw * 1.5));
    float spark = step(0.975 - 0.22 * treble, hash21(float2(cell.x, mod(cell.y, 192.0))));
    col += nSunTop * spark * sea * smoothstep(20.0, 60.0, d) * (1.0 - smoothstep(150.0, 260.0, d)) * SEA_GLINT * (0.5 + treble);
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
