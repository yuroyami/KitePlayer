package io.github.yuroyami.kiteplayer.audioviz.viz.shader

/**
 * Odyssey's picture: one gas giant and its ring, seen through a fixed long lens, with exact sphere
 * and plane tests. [OrbitPose] holds the same geometry on the processor. The field helpers come
 * from [io.github.yuroyami.kiteplayer.audioviz.viz.field.FieldShader], prepended by [ShaderPreset].
 *
 * Colour is worked in linear light and turned into screen values once, at the end, where the light
 * the flash guard allows is applied.
 */
internal object OdysseyShader {

    const val SOURCE: String = """
uniform float4 uPlanet;   // centre, radius
uniform float3 uPole;     // the pole and the ring plane's normal
uniform float3 uEast;     // longitude zero, which faces the camera
uniform float3 uNorth;
uniform float4 uSun;      // direction to the sun, light reflected onto the night side
uniform float4 uLens;     // focal length, ring inner and outer edge in planet radii, detail (0 or 1)
uniform float4 uWaveA;    // age and strength of the first two ring waves
uniform float4 uWaveB;    // age and strength of the other two
uniform float4 uRing;     // ring light, edge glints, optical depth, density lift of the bands
uniform float4 uLook;     // light lift, allowed light, history head, stars
uniform float4 uClouds;   // belt drift in radians, the newest meridian, edge churn, the warm swirl
uniform float3 uSpace;
uniform float3 uUmber;
uniform float3 uAmber;
uniform float3 uGold;
uniform float3 uIce;
uniform shader uHistory;  // 96 columns of time by 24 belts, wrapped
uniform shader uRinglets; // 64 band levels across the ring
uniform shader uProfile;  // 1024 samples across the ring: fine, medium and broad density

const float COLUMNS = 96.0;
const float BELTS = 24.0;
const float PROFILE = 1024.0;
// The near side of the ring over the disc: extra depth and light, so it reads against the clouds.
const float OVER_DISC = 1.8;
const float DISC_LIFT = 1.4;

float sphereAt(float3 o, float3 d, float4 s) {
    float3 oc = o - s.xyz;
    float b = dot(oc, d);
    float h = b * b - (dot(oc, oc) - s.w * s.w);
    if (h < 0.0) return -1.0;
    float t = -b - sqrt(h);
    return t > 0.0 ? t : -1.0;
}

float wrapAngle(float a) {
    return a - 6.2831853 * floor((a + 3.1415927) / 6.2831853);
}

// The dark division near the ring's outer edge, as a share from 0 (open) to 1 (empty).
float gapAt(float q) {
    return smoothstep(0.70, 0.73, q) * (1.0 - smoothstep(0.80, 0.83, q));
}

// The sum of the low hits' waves at ring share q, capped. Each crest is followed by a shallow trough.
// [footprint] is the share of the ring one pixel spans: a wave narrower than a pixel spreads over it
// with the same area, so it neither vanishes nor shimmers on a small screen.
float wavesAt(float q, float footprint) {
    float sum = 0.0;
    float4 ages = float4(uWaveA.x, uWaveA.z, uWaveB.x, uWaveB.z);
    float4 strengths = float4(uWaveA.y, uWaveA.w, uWaveB.y, uWaveB.w);
    float crestWidth = sqrt(0.042 * 0.042 + footprint * footprint);
    float troughWidth = sqrt(0.05 * 0.05 + footprint * footprint);
    for (int i = 0; i < 4; i++) {
        float front = ages[i] / 0.7;
        float a = (q - front) / crestWidth;
        float b = (q - front + 0.14) / troughWidth;
        float crest = exp(-0.5 * a * a) * 0.042 / crestWidth;
        float trough = exp(-0.5 * b * b) * 0.05 / troughWidth;
        sum += strengths[i] * (crest - 0.35 * trough);
    }
    return clamp(sum, -0.5, 1.0);
}

// Ring density at share q. [samples] is how many profile samples one pixel spans, so strips the
// screen cannot resolve read the medium or the broad average instead of shimmering.
float densityAt(float q, float samples) {
    float3 p = uProfile.eval(float2(clamp(q, 0.0, 1.0) * PROFILE, 0.5)).rgb;
    float fine = mix(p.r, p.g, smoothstep(1.5, 4.0, samples));
    return mix(fine, p.b, smoothstep(12.0, 40.0, samples));
}

half4 main(float2 position) {
    float2 p = centred(position);
    p.y = -p.y;
    float pixel = 2.0 / uResolution.y;
    float F = uLens.x;
    float3 d = normalize(float3(p, -F));
    float3 S = uPlanet.xyz;
    float R = uPlanet.w;
    float3 L = uSun.xyz;
    float3 N = uPole;
    float forward = max(dot(d, L), 0.0);

    // Space: near black, with a few faint fixed stars.
    float2 cell = floor(position / 3.0);
    float star = step(0.9975, hash21(cell)) * step(length(fract(position / 3.0) - 0.5), 0.3);
    // A few nearer stars with a soft disc, and a band of far dust they lie in.
    float2 wide = p * 9.0;
    float2 seat = floor(wide);
    float pick = hash21(seat + 3.0);
    float2 off = fract(wide) - 0.5 - 0.6 * (float2(hash21(seat + 11.0), hash21(seat + 17.0)) - 0.5);
    float near = step(0.86, pick) * exp(-dot(off, off) / (0.0008 + 0.0035 * max(pick - 0.9, 0.0) * 10.0));
    float dust = fbm(p * 1.7 + 4.0) * exp(-3.0 * abs(p.y - 0.5 * p.x - 0.25 + 0.5 * (fbm(p * 1.1) - 0.5)));
    // Ambient light the music does not lift, and sunlight it does.
    float3 ambient = uSpace + float3(0.05) * star * hash21(cell + 7.0) * uLook.w;
    ambient += mix(uIce, uAmber, 0.5 * hash21(seat + 5.0)) * near * (0.4 + 5.0 * (pick - 0.86)) * uLook.w;
    float3 lit = mix(uIce, uAmber, 0.35) * dust * dust * 0.09 * uLook.w;

    float tP = sphereAt(float3(0.0), d, uPlanet);
    // The closest approach of this ray to the centre, in pixels from the limb: below 0 inside the disc.
    float tc = dot(S, d);
    float3 nearest = d * tc - S;
    float pixelWorld = tc * pixel / F;
    float h = (length(nearest) - R) / pixelWorld;
    float3 m = normalize(nearest);
    float limbSun = smoothstep(-0.3, 0.45, dot(m, L));

    if (tP > 0.0) {
        float3 X = d * tP;
        float3 n = (X - S) / R;
        float ndl = dot(n, L);
        float lat = asin(clamp(dot(n, N), -1.0, 1.0));
        float lon = atan(dot(n, uNorth), dot(n, uEast));

        // Eddies bend the flow: a slow warp in longitude and latitude, dropped at low quality.
        float2 eddy = float2(0.0);
        if (uLens.w > 0.5) {
            float2 at = float2(lon * 2.4, lat * 16.0 + uClouds.w);
            eddy = float2(fbm(at + 3.1), fbm(at + 7.7)) - 0.5;
        }

        // Each belt is one band's past: now at the newest meridian, older away from it on both
        // sides. The belt edges churn with the bass and wave round the eddies.
        float u = abs(lat) / 1.5707963 * BELTS;
        u += uClouds.z * (fbm(float2(lon * 3.0, lat * 20.0)) - 0.5) + eddy.y * 2.2;
        // Neighbouring belts rub: a row of curling waves runs along each edge, taller with the bass.
        float roll = lon * 13.0 + uClouds.x * 26.0 * sin(lat * 8.5) + 4.0 * eddy.x;
        float curl = sin(roll + 1.1 * sin(roll + lat * 34.0));
        u += curl * (0.12 + 0.5 * uClouds.z);
        float belt = clamp(floor(u), 0.0, BELTS - 1.0);
        float way = mod(belt, 2.0) < 1.0 ? 1.0 : -1.0;

        // A broad swirl of warm belts that the audio does not touch, so a rest still has volume.
        // Neighbouring belts drift the other way.
        float2 swirl = float2((lon + way * uClouds.x) * 2.2, lat * 9.0 + uClouds.w);
        float warp = fbm(swirl * 0.8) * 2.0;
        float zone = sin(lat * 17.0 + warp * 0.9 + eddy.x * 3.0 + curl * (0.18 + 0.7 * uClouds.z));
        float base = 0.5 + 0.40 * zone + 0.34 * (fbm(swirl * 1.7 + warp) - 0.5);
        // Fine streaks drawn out along the flow, bent round the eddies.
        float streak = 0.5;
        if (uLens.w > 0.5) {
            streak = fbm(float2((lon + way * uClouds.x) * 5.0, lat * 110.0) + eddy * float2(14.0, 40.0));
        }

        float lonV = wrapAngle(lon - uClouds.y);
        float age = abs(lonV) / 3.1415927;
        // The storm field shears the belts a little, and adds the storms' own ink.
        float2 fc = float2((lonV / 6.2831853 + 0.5) * uFieldSize.x, (lat / 3.1415927 + 0.5) * uFieldSize.y);
        float ink = uField.eval(fc).r;
        float2 slope = float2(0.0);
        if (uLens.w > 0.5) {
            slope = float2(uField.eval(fc + float2(1.0, 0.0)).r - uField.eval(fc - float2(1.0, 0.0)).r,
                           uField.eval(fc + float2(0.0, 1.0)).r - uField.eval(fc - float2(0.0, 1.0)).r) * 0.5;
        }
        age = clamp(age + clamp(slope.x * 0.4 + slope.y * 0.2, -0.04, 0.04) + eddy.x * 0.06, 0.0, 1.0);
        float v = uHistory.eval(float2(uLook.z - age * (COLUMNS - 2.0) + 0.5, belt + 0.5)).r;
        float value = clamp(mix(base, 0.1 + 0.9 * v, 0.55) + 0.42 * (streak - 0.5) + 0.35 * ink, 0.0, 1.0);
        float3 cloud = value < 0.5 ? mix(uUmber, uAmber, value * 2.0) : mix(uAmber, uGold, value * 2.0 - 1.0);
        float fu = fract(u);
        cloud *= 0.82 + 0.18 * smoothstep(0.0, 0.12, min(fu, 1.0 - fu));
        cloud *= 1.0 + 0.4 * ink * clamp(0.5 + dot(slope, float2(-3.0, 3.0)), 0.0, 1.0);

        // A soft terminator, darkened by the ring's shadow where the sunlight crosses the ring.
        float sunlit = smoothstep(-0.05, 0.14, ndl) * (0.3 + 0.7 * max(ndl, 0.0));
        float ln = dot(L, N);
        if (abs(ln) > 0.0001) {
            float toRing = dot(S - X, N) / ln;
            if (toRing > 0.0) {
                float r = length(X + L * toRing - S) / R;
                float q = (r - uLens.y) / (uLens.z - uLens.y);
                if (q > 0.0 && q < 1.0) {
                    float tau = (uLens.w > 0.5 ? uProfile.eval(float2(q * PROFILE, 0.5)).b : 0.55) * uRing.z;
                    sunlit *= exp(-tau / max(0.09, abs(ln)));
                }
            }
        }
        float night = 1.0 - smoothstep(-0.12, 0.18, ndl);
        ambient = uUmber * uSun.w * night;
        lit = cloud * sunlit * 2.3;
        // The night side glows from inside: each belt shows its band as embers deep in the cloud.
        float ember = fbm(float2((lon + way * uClouds.x * 2.0) * 3.0, lat * 11.0) + eddy * 3.0);
        ember = smoothstep(0.30, 1.0, ember + 0.25 * v);
        float3 coal = uAmber * uAmber / max(max(uAmber.r, uAmber.g), max(uAmber.b, 0.001));
        lit += mix(coal, uAmber, ember) * ember * v * night * 0.5;
        // The aurora: a curtain round the pole that the bands ripple, bass on one side to treble on the other.
        float round2 = abs(wrapAngle(lon * 1.0 + 0.6)) / 3.1415927;
        float tone = uRinglets.eval(float2(clamp(round2, 0.0, 1.0) * 63.0 + 0.5, 0.5)).r;
        float foot = 1.02 + 0.05 * sin(lon * 5.0 + uClouds.x * 9.0) + 0.05 * (fbm(float2(lon * 4.0 + uClouds.x * 5.0, 2.0)) - 0.5);
        float up = lat - foot;
        float reach = 0.05 + 0.20 * tone;
        float curtain = up > 0.0 ? exp(-up / reach) : exp(up / 0.012);
        float folds = 0.45 + 0.55 * fbm(float2(lon * 22.0 + uClouds.x * 20.0, lat * 3.0));
        float3 veil = mix(float3(0.10, 0.95, 0.62), float3(0.55, 0.30, 1.0), clamp(up / (reach * 1.6), 0.0, 1.0));
        lit += veil * curtain * folds * (0.15 + 1.1 * tone) * (0.12 + 0.88 * night);
        // Forward scattering in the high haze, thin on the lit limb.
        lit += uAmber * exp(h / (0.018 * R / pixelWorld)) * limbSun * (0.25 + 1.2 * forward) * 0.6;
    }
    // The limb itself: a thin pale gold line about a pixel wide, and a short warm halo outside it.
    lit += uGold * exp(-0.5 * h * h / 1.4) * limbSun * (0.3 + 1.0 * forward);
    if (h > 0.0) lit += uAmber * exp(-h / (0.006 * R / pixelWorld)) * limbSun * forward * 0.5;

    // The ring, in front of the planet or in open space. A point behind the planet adds nothing.
    float dn = dot(d, N);
    if (abs(dn) > 0.0001) {
        float tR = dot(S, N) / dn;
        if (tR > 0.0 && (tP < 0.0 || tR < tP)) {
            float3 H = d * tR;
            float r = length(H - S) / R;
            float q = (r - uLens.y) / (uLens.z - uLens.y);
            if (q > 0.0 && q < 1.0) {
                float samples = tR * pixel / F / max(abs(dn), 0.05) / (R * (uLens.z - uLens.y)) * PROFILE;
                float waves = wavesAt(q, samples / PROFILE);
                float shifted = q - 0.009 * waves;
                float density = densityAt(shifted, samples) * (1.0 - 0.95 * gapAt(q));
                float2 ringlet = uRinglets.eval(float2(q * 64.0, 0.5)).rg;
                float level = ringlet.r;
                // Pin stripes: 128 narrow ringlets split by thin dark lanes, faded to their mean where
                // a pixel spans more than one lane. A louder ringlet cuts its lanes deeper.
                float lane = fract(shifted * 128.0);
                float pin = smoothstep(0.0, 0.18, lane) * (1.0 - smoothstep(0.82, 1.0, lane));
                float lanes = samples * 128.0 / PROFILE;
                float depth = 0.25 + 0.6 * level;
                density *= mix(1.0 - depth * (1.0 - pin), 1.0 - 0.18 * depth, smoothstep(0.35, 0.9, lanes));
                density *= (1.0 - uRing.w) + uRing.w * 2.0 * level;
                // A wave is a density wave: its crest packs the ice and glows, its trough thins it.
                density = density * (1.0 + 0.6 * waves) + 0.35 * max(waves, 0.0);
                float tau = max(density, 0.0) * uRing.z;
                // Over the disc the near side reads as a solid band, lit from behind by the planet's day side.
                if (tP > 0.0) tau *= OVER_DISC;
                float through = exp(-tau / max(0.09, abs(dn)));
                // The planet's shadow, with a soft edge, and light scattered forward through the ice.
                float3 toS = S - H;
                float along = dot(toS, L);
                float shade = 1.0;
                if (along > 0.0) shade = smoothstep(0.94, 1.06, length(toS - L * along) / R);
                // The ice shifts between cream and pale lilac across the ring.
                float tint = 0.5 + 0.5 * sin(q * 19.0 + 1.3) * sin(q * 7.0);
                float3 hue = mix(float3(1.04, 1.0, 0.92), float3(0.97, 0.96, 1.06), tint);
                // Warm dust inside, clean blue ice outside, and a loud ringlet glows in the planet's gold.
                hue *= mix(float3(1.07, 0.99, 0.91), float3(0.96, 1.0, 1.05), smoothstep(0.05, 0.9, q + 0.12 * (tint - 0.5)));
                hue = mix(hue, uGold / max(max(uGold.r, uGold.g), 0.001) * 1.1, 0.16 * smoothstep(0.55, 0.95, ringlet.g));
                float3 ice = uIce * hue * (0.75 + 0.75 * forward * forward) * uRing.x * 1.25 * shade;
                // The highs pick a few fixed glints on the ring's edges, where light already scatters.
                float edge = max(1.0 - smoothstep(0.0, 0.04, q), smoothstep(0.94, 1.0, q)) + gapAt(q + 0.012) + gapAt(q - 0.012);
                float along2 = atan(dot(H - S, uNorth), dot(H - S, uEast));
                float glint = step(0.985, hash21(float2(floor(q * 180.0), floor(along2 * 90.0)))) * min(edge, 1.0);
                ice += uIce * 1.5 * glint * uRing.y * shade * (0.3 + forward);
                ice *= 1.0 + 1.7 * max(waves, 0.0) + 0.3 * min(waves, 0.0);
                // Spokes: faint fans of fine dust that ride round with the belts, brighter where the ring is loud.
                float turn = along2 - uClouds.x * 2.2 - q * 0.35;
                float fan = smoothstep(0.52, 0.86, fbm(float2(sin(turn) * 5.0 + 9.0, cos(turn) * 5.0 + 9.0)));
                ice *= 1.0 + (0.25 + 1.1 * level) * fan * smoothstep(0.05, 0.3, q) * (1.0 - smoothstep(0.55, 0.95, q));
                // Ringlets louder than the rest of the spectrum shine, quieter ones dim.
                ice *= 0.4 + 1.6 * ringlet.g;
                if (tP > 0.0) ice *= DISC_LIFT;
                ambient *= through;
                lit = lit * through + ice * (1.0 - through);
            }
        }
    }

    // Screen values: the ambient part stays, the sunlit part is lifted by the music, and the
    // whole is scaled by the light the flash guard allows.
    float3 dark = pow(max(ambient, float3(0.0)), float3(1.0 / 2.2));
    float3 full = pow(max(ambient + lit, float3(0.0)), float3(1.0 / 2.2));
    float3 shown = (dark + (full - dark) * uLook.x) * uLook.y;
    return half4(clamp(shown, 0.0, 1.0), 1.0);
}
"""
}
