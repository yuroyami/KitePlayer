package io.github.yuroyami.kiteplayer.audioviz.viz.shader

/**
 * The SkSL of Pipe: a dark ceramic tunnel seen from inside, with hoops of light that travel toward
 * the viewer.
 *
 * Each pixel is moved into the bend's frame and solved for the ring it lies on, as in
 * [BendProjection]. The ring's radius is a depth, and the depth is an age: the shader reads the
 * nearest hoop at that age from [HoopHistory]'s lookup picture and turns the time between them into
 * pixels with the local growth of the radius and the slope of the ellipse. The wall itself is a
 * smooth dark glaze with uneven ribs, a broad sheen that follows the tube, a floor lobe and a
 * bright rim where the near edge of the tube turns.
 * All light is worked in linear light and encoded at the end.
 */
internal object CeramicShader {

    const val SOURCE: String = """
// The far bend and the shorter side, in pixels, and the cosine of the frame's turn.
uniform float4 uView;
// The sine of the turn, the squash, the radius at the farthest corner and a 1080p pixel in pixels.
uniform float4 uTurn;
// The bend vector b, the lip's scale and the quality: one in full, zero at the low tier.
uniform float4 uBend;
// Perspective: K, the far and near depths, and the seconds of travel.
uniform float4 uDepth;
// The lookup: the oldest age, the samples, the window and the neighbour span, in seconds.
uniform float4 uAges;
// The ambient light, the lift, the light of the hoops and the glaze.
uniform float4 uLight;
// The held bass on the floor, the afterglow in seconds, the sheen layout and the drift.
uniform float4 uWall;
// The angles of the floor, of the hot side of a hoop and of the lip, and the treble.
uniform float4 uAngles;
// Eight groups of bands round the tunnel, from the floor to the ceiling.
uniform float4 uBandsA;
uniform float4 uBandsB;
// The expansion joint's depth and how far it shows, the rib light's share, and the hoops' share.
uniform float4 uJoint;
// The rim: its radius, the angle of its lower arc, its strength, and the middle of the near edge.
uniform float4 uRim;
// The near edge of the turn, in pixels from the bend: its normal, its offset and its curvature.
uniform float4 uEdge;
// The turn of the broad sheen round the tube, in radians.
uniform float uSheen;
uniform float3 uBlack;
uniform float3 uSmoke;
uniform float3 uClay;
uniform float3 uBone;
uniform float3 uCool;
uniform shader uLut;

const float PI = 3.14159265;
const float TAU = 6.2831853;

float gauss(float d, float s) {
    float x = d / s;
    return exp(-0.5 * x * x);
}

// The difference of two angles, from -PI to PI.
float turnBetween(float a, float b) {
    return mod(a - b + PI, TAU) - PI;
}

// One sample of the hoop lookup, read against the pixel's age: the signed time from its hoop, the
// hoop's peak, its kind twice plus its colour, and the light of its close neighbours.
float4 hoopSample(float j, float age) {
    if (j < 0.0 || j > uAges.y - 1.0) return float4(99.0, 0.0, 0.0, 0.0);
    float4 a = float4(uLut.eval(float2(j + 0.5, 0.5)));
    if (a.b < 0.5 / 255.0) return float4(99.0, 0.0, 0.0, 0.0);
    float4 m = float4(uLut.eval(float2(j + 0.5, 1.5)));
    float hi = floor(a.r * 255.0 + 0.5);
    float lo = floor(a.g * 255.0 + 0.5);
    float dist = ((hi * 256.0 + lo) / 65535.0 * 2.0 - 1.0) * uAges.z;
    float sampleAge = j * uAges.x / (uAges.y - 1.0);
    float dt = age - (sampleAge - dist);
    float peak = (floor(a.b * 255.0 + 0.5) - 1.0) / 254.0;
    float kind = m.r > 0.5 ? 2.0 : 0.0;
    return float4(dt, peak, kind + m.g, m.b);
}

// The nearer hoop of the two samples round an age.
float4 nearestHoop(float age) {
    if (age < -uAges.z || age > uAges.x + uAges.z) return float4(99.0, 0.0, 0.0, 0.0);
    float f = clamp(age, 0.0, uAges.x) / uAges.x * (uAges.y - 1.0);
    float j = floor(f);
    float4 a = hoopSample(j, age);
    float4 b = hoopSample(j + 1.0, age);
    return abs(b.x) < abs(a.x) ? b : a;
}

// The ring radius of a point of the view: the inverse projection.
float radiusAt(float2 position) {
    float2 d = (position - uView.xy) / uView.z;
    float2 q = float2(d.x * uView.w - d.y * uTurn.x, d.x * uTurn.x + d.y * uView.w);
    q.y /= uTurn.y;
    float A = 1.0 - dot(uBend.xy, uBend.xy);
    float c = dot(q, uBend.xy);
    return max((sqrt(c * c + A * dot(q, q)) - c) / A, 1e-4);
}

// The age of the surface at radius r, and how fast the radius grows there per heard second.
float2 ageAt(float r) {
    float z = uDepth.x / r;
    float span = log(uDepth.y / uDepth.z);
    float a = log(uDepth.y / z) / span;
    return float2(a * uDepth.w, r * span / uDepth.w);
}

half4 main(float2 position) {
    float side = uView.z;
    float2 d = (position - uView.xy) / side;
    float2 q = float2(d.x * uView.w - d.y * uTurn.x, d.x * uTurn.x + d.y * uView.w);
    q.y /= uTurn.y;
    float2 b = uBend.xy;
    float A = 1.0 - dot(b, b);
    float c = dot(q, b);
    float r = max((sqrt(c * c + A * dot(q, q)) - c) / A, 1e-4);
    float2 u = (q - b * r) / r;
    float theta = atan(u.y, u.x);
    // Pixels across one unit of radius here: the ellipse's slope at this angle.
    float pxPerR = side * (1.0 + dot(u, b)) / length(float2(u.x, u.y / uTurn.y));
    float z = uDepth.x / r;
    float2 aged = ageAt(r);
    float age = aged.x;
    float pxPerSecond = aged.y * pxPerR;
    float px = uTurn.w;
    float full = uBend.w;

    // Around the tunnel: zero on the floor, one on the ceiling.
    float fromFloor = abs(turnBetween(theta, uAngles.x));
    float around = fromFloor / PI;
    float fromHot = abs(turnBetween(theta, uAngles.y));

    // The lip hides the deep arc on the far side of the bend, tapering into darkness.
    float lipR = mix(0.08, 0.42, gauss(abs(turnBetween(theta, uAngles.z)), 0.8)) * uBend.z;
    float open = smoothstep(lipR * 0.8, lipR * 1.2, r);
    // The far wall is darker.
    float deep = smoothstep(0.05, 0.7 * uBend.z, r) * open;

    // Eight groups of bands round the tunnel, interpolated.
    float g = around * 7.0;
    float bands = uBandsA.x * max(0.0, 1.0 - abs(g)) + uBandsA.y * max(0.0, 1.0 - abs(g - 1.0))
        + uBandsA.z * max(0.0, 1.0 - abs(g - 2.0)) + uBandsA.w * max(0.0, 1.0 - abs(g - 3.0))
        + uBandsB.x * max(0.0, 1.0 - abs(g - 4.0)) + uBandsB.y * max(0.0, 1.0 - abs(g - 5.0))
        + uBandsB.z * max(0.0, 1.0 - abs(g - 6.0)) + uBandsB.w * max(0.0, 1.0 - abs(g - 7.0));

    // The glaze: a broad light, a low floor lobe, a held bass on the floor and the bands.
    float floorLobe = gauss(fromFloor, 0.75);
    float base = 0.003 + 0.05 * gauss(fromHot, 0.9) + 0.05 * floorLobe
        + 2.6 * uWall.x * gauss(fromFloor, 0.5) + 0.34 * bands;

    // Slow, broad light that flows along the glaze toward the viewer.
    float flow = 0.85 + 0.3 * noise2(float2(log(z) * 0.9 + uWall.w * 0.6, theta * 0.5));
    base *= flow;

    // A broad sheen that follows the curve of the tube; the second layout splits it in two.
    float sheen = gauss(turnBetween(theta, uRim.y + 0.25 - 0.35 * uWall.z + uSheen), 0.45)
        + 0.2 * gauss(turnBetween(theta, uAngles.y + 0.45), 0.35)
        + 0.6 * uWall.z * gauss(turnBetween(theta, uAngles.x + 1.75), 0.3);
    float env = sheen * flow * smoothstep(0.15, 0.6, r);

    // The ribs: the nearest of three, at uneven depths that thin out toward the viewer.
    float kf = log(z / 0.38) / log(1.3);
    float k0 = floor(kf + 0.5);
    float ribPx = 1e4;
    float ribK = -1.0;
    float ribW = 1.0;
    for (int i = 0; i < 3; i++) {
        float k = k0 + float(i) - 1.0;
        float zk = 0.38 * pow(1.3, k + 0.25 * sin(k * 2.39 + 0.7));
        float rk = uDepth.x / zk;
        float dp = (r - rk) * pxPerR;
        if (k >= 0.0 && k <= 12.0 && abs(dp) < abs(ribPx)) {
            ribPx = dp;
            ribK = k;
            ribW = max(1.0 * px, 0.006 * rk * pxPerR);
        }
    }
    float s = ribPx / ribW;
    // A shallow moulding: a lit crest on the side toward the viewer, a dark groove behind it.
    float crest = exp(-s * s * 1.5) * smoothstep(-1.5, 0.6, s);
    float groove = exp(-(s + 1.3) * (s + 1.3) * 3.0);
    float ribLight = 0.0;
    if (ribK >= 0.0) ribLight = float(uLut.eval(float2(ribK + 0.5, 2.5)).r);

    // The expansion joint a birth uncovers: a recessed band with a lit far edge.
    float jointPx = (r - uDepth.x / uJoint.x) * pxPerR;
    float jointW = max(1.2 * px, 0.05 * (uDepth.x / uJoint.x) * pxPerR);
    float joint = uJoint.y * (1.0 - smoothstep(jointW * 0.6, jointW, abs(jointPx)));
    float jointEdge = uJoint.y * gauss(jointPx + jointW, 0.8 * px + 0.15 * jointW);

    float3 wall = uSmoke * base + mix(uSmoke, uCool, 0.45) * env * uLight.w * (0.1 + 0.1 * uAngles.w)
        + uClay * crest * (0.004 + 0.1 * uAngles.w);
    wall *= (1.0 - 0.3 * groove) * (1.0 - 0.85 * joint);
    wall += uClay * jointEdge * 0.4;
    wall = wall * deep;
    // Behind the lip the wall falls away into darkness without a hard edge.
    wall += uSmoke * 0.05 * smoothstep(0.0, 1.0, r / lipR) * (1.0 - open);
    // The wall takes less of the music's lift than the hoops do, so the glaze stays dark when it is loud.
    float3 colour = (uBlack + wall) * (uLight.x + 0.6 * uLight.y);

    // A lit rib: a narrow line of warm light along its crest.
    float ribCore = gauss(ribPx, max(0.5, 0.75 * px)) + 0.05 * gauss(ribPx, 2.5 * px + 1.0);
    colour += uBone * ribLight * ribCore * open * uLight.z * uJoint.z;

    // The hoops: the two samples round this age, each a thin sharp line with a near-white core and a tight glow.
    // The brighter of the two wins at each pixel, so a line's glow never stops where the other hoop becomes the nearer one.
    float hot = (0.04 + 0.96 * gauss(fromHot, 1.25)) * smoothstep(0.45, 1.0, 1.0 + dot(u, b));
    float hoopFade = smoothstep(0.03, 0.06, r) * (1.0 - smoothstep(0.75, 1.0, r / uTurn.z));
    float travel = pxPerSecond / 60.0;
    // Far hoops are thinner than a pixel: their true width shrinks with depth, and the pixel's footprint
    // spreads that light over about one pixel, so a far hoop is dimmer and wider instead of broken.
    // A small low-quality frame has every hoop within a few pixels, so it keeps them all at full width.
    float trueWidth = max(0.5, 0.75 * px) * clamp(pxPerSecond / (0.35 * side), mix(1.0, 0.12, full), 1.0);
    float footprint = 0.7 * (1.0 - smoothstep(0.08 * side, 0.3 * side, pxPerSecond));
    float span = clamp(age, 0.0, uAges.x) / uAges.x * (uAges.y - 1.0);
    float first = floor(span);
    float4 nearest = nearestHoop(age);
    float3 hoopColour = float3(0.0);
    if (age >= -uAges.z && age <= uAges.x + uAges.z && hoopFade > 0.0) {
        for (int i = 0; i < 2; i++) {
            float4 hoop = hoopSample(first + float(i), age);
            if (hoop.y <= 0.0) continue;
            float body = hoop.z >= 2.0 ? 1.0 : 0.0;
            float tint = hoop.z - 2.0 * body;
            float dpx = hoop.x * pxPerSecond;
            // Near the viewer a hoop moves several pixels a frame: spread it over that path, at the same energy.
            float sharp = trueWidth * (1.0 - 0.27 * body);
            float core = sqrt(sharp * sharp + footprint * footprint + 0.015 * travel * travel);
            float light = 2.9 * sharp / core * gauss(dpx, core) + 0.1 * gauss(dpx, 2.5 * px + 0.8 + 0.12 * travel);
            float tail = min(uWall.y * pxPerSecond, 0.012 * side);
            if (dpx < 0.0 && tail > 0.5) light += 0.05 * exp(dpx / tail);
            // Hoops too close to resolve far away fade toward their shared light, once per pixel.
            if (hoop.x == nearest.x) {
                float unresolved = 1.0 - smoothstep(1.0, 4.0, uAges.w * pxPerSecond);
                light += hoop.w * unresolved * 0.5 * gauss(dpx, max(core, uAges.w * pxPerSecond));
            }
            float3 hue = mix(mix(uClay, uBone, 0.55 + 0.45 * tint), uCool, body);
            // Near the viewer, where a hoop sweeps much of the frame, a body hoop is a quieter line, so the
            // drums' two kinds of hit never stack into a flicker.
            float3 line = hue * hoop.y * light * (1.0 - 0.5 * body * smoothstep(0.25, 0.6, r)) * hot * hoopFade * open * uLight.z * uJoint.w;
            // The hottest part of the line burns toward white.
            line += float3(0.7) * hoop.y * sharp / core * gauss(dpx, 0.6 * core) * hot * hot * hoopFade * open * uLight.z * uJoint.w * (1.0 - body);
            hoopColour = max(hoopColour, line);
        }
    }
    colour += hoopColour;

    // The wet floor: below each hoop, a row of short warm vertical streaks runs down and fades.
    float floorSide = gauss(fromFloor, 0.6);
    if (full > 0.5 && floorSide > 0.05) {
        // How much of the ring's growth points straight down the screen here.
        float2 grow = float2(radiusAt(position + float2(1.0, 0.0)) - r, radiusAt(position + float2(0.0, 1.0)) - r);
        float downward = max(grow.y / max(length(grow), 1e-6), 0.25);
        float reach = 0.16 * side;
        // Pixels below a hoop are nearer the viewer, so older: the hoops above this pixel are a few samples back.
        float back = clamp(age - 0.4 * reach * downward / max(pxPerSecond, 1e-3), 0.0, uAges.x) / uAges.x * (uAges.y - 1.0);
        float sheet = 0.0;
        for (int i = -1; i < 2; i++) {
            float4 mirror = hoopSample(floor(back) + float(i), age);
            if (mirror.y <= 0.0) continue;
            float drop = mirror.x * pxPerSecond / downward;
            float down = smoothstep(-1.0 * px, 3.0 * px, drop) * exp(-max(drop, 0.0) / (0.3 * reach))
                * (1.0 - smoothstep(0.6 * reach, reach, drop));
            // Ripples of the wet floor break the smear into vertical streaks.
            float streaks = smoothstep(0.3, 0.75, noise2(float2(position.x / (3.0 * px + 1.5), mirror.x * 4.0)));
            float rh = max(r - drop * downward / pxPerR, 1e-3);
            // Strongest under the nearest hoops.
            float near = smoothstep(0.06, 0.3, rh);
            float amount = mirror.y * down * (0.1 + 0.9 * streaks) * near * (1.0 - 0.5 * (mirror.z >= 2.0 ? 1.0 : 0.0));
            sheet += amount;
        }
        float fade = 1.0 - smoothstep(0.85, 1.0, r / uTurn.z);
        float lit = sheet * fade * floorSide * open * uLight.z * uJoint.w * uLight.w;
        colour += mix(uClay, uBone, 0.55) * 0.45 * (1.0 - exp(-2.5 * lit));
    }

    // The rim low on the left, where the nearest ring turns out of the frame.
    float rimPx = (r - uRim.x) * pxPerR;
    float rim = (gauss(rimPx, 1.5 * px + 0.006 * side) + 0.2 * gauss(rimPx, 0.035 * side))
        * gauss(turnBetween(theta, uRim.y), 0.35);
    colour += mix(uClay, uBone, 0.5) * rim * uRim.z * (uLight.x + uLight.y) * uLight.w;

    // The near edge of the turn hides the far side of every ring. Past it is the dark outside of the
    // tube, and the edge itself catches a bright crescent of light, strongest at the top.
    float2 fromBend = position - uView.xy;
    float along = dot(fromBend, float2(-uEdge.y, uEdge.x)) - uRim.w;
    float edge = dot(fromBend, uEdge.xy) - uEdge.z - uEdge.w * along * along;
    float past = smoothstep(-0.8 * px, 0.8 * px, edge);
    float rise = smoothstep(0.3 * side, -0.6 * side, along);
    float3 outside = uBlack * (uLight.x + uLight.y) + uSmoke * 0.07 * gauss(edge, 0.2 * side) * (uLight.x + uLight.y);
    colour = mix(colour, outside, past);
    float crescent = gauss(edge, 1.4 * px + 0.004 * side) + 0.25 * gauss(edge - 0.012 * side, 0.02 * side);
    colour += mix(uClay, uBone, 0.6) * crescent * (0.25 + 0.75 * rise) * uRim.z * 2.2 * (uLight.x + uLight.y) * uLight.w;

    // The sRGB curve, with its straight part near black, so the darkest ceramic stays dark.
    float3 lin = clamp(colour, 0.0, 1.0);
    float3 encoded = mix(lin * 12.92, 1.055 * pow(lin, float3(1.0 / 2.4)) - 0.055, step(float3(0.0031308), lin));
    return half4(half3(encoded), 1.0);
}
"""
}
