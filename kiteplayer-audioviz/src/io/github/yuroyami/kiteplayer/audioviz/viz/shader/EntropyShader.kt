package io.github.yuroyami.kiteplayer.audioviz.viz.shader

/** The program of [Entropy]. */
internal object EntropyShader {
    const val SOURCE = """
// The Julia constant and the middle of the figure in centred units.
uniform float4 uFigure;
// Zoom, turn, how far the disorder has eaten in from the rim (its radius), and the disorder itself.
uniform float4 uState;
// The turn of the rays, strands to a turn (wide and fine), and the swell of the last low hit.
uniform float4 uRays;
// The front of a low hit: radius and push. Then the drift of the dust and the drift of the noise.
uniform float4 uShock;
// The bass, the middle, the level and the treble, eased so that no light or line jumps with a beat.
uniform float4 uCalm;
// The spectrum, eased the same way.
uniform shader uSoft;
uniform float uLight;
uniform float3 uDeep;
uniform float3 uBright;
uniform float3 uPale;
uniform float3 uHot;
uniform float3 uVoid;

float soft(float where) {
    return uSoft.eval(float2(0.5 + clamp(where, 0.0, 1.0) * 63.0, 0.5)).r;
}

// A bounded Julia orbit. The distance to its circular trap draws the lace, and the crossings of the axes fill it.
float2 julia(float2 z, float2 c) {
    float trap = 10.0;
    float glow = 0.0;
    float reached = 0.0;
    for (int i = 0; i < 18; i++) {
        float d = dot(z, z);
        if (d > 16.0) break;
        if (i > 3) trap = min(trap, abs(d - (0.72 + 0.1 * uCalm.y)) / (1.0 + d));
        glow += 0.012 / (0.018 + abs(z.x * z.y));
        z = float2(z.x * z.x - z.y * z.y, 2.0 * z.x * z.y) + c;
        reached += 1.0;
    }
    float lace = 0.008 / (0.008 + trap);
    return float2(lace * lace, glow * 0.22 * smoothstep(2.0, 9.0, reached));
}

// A slow stream of noise that carries what has come loose.
float2 stream(float2 p, float t) {
    float a = noise2(p * 1.7 + float2(t, 4.0)) + 0.5 * noise2(p * 3.9 - float2(2.0, t * 1.4));
    float b = noise2(p * 1.7 + float2(9.0, -t)) + 0.5 * noise2(p * 3.9 + float2(t * 1.3, 7.0));
    return float2(a, b) * 1.3333 - 1.0;
}

half4 main(float2 position) {
    float2 p = (centred(position) - uFigure.zw) / uState.x;
    float seen = length(p);
    float2 way = p / max(seen, 1e-4);
    // A low hit pushes a ring of the picture outward as it passes.
    float push = (seen - uShock.x) / 0.2;
    p -= way * uShock.y * exp(-push * push);

    float disorder = uState.w;
    // The disorder eats in from the rim. Its edge is ragged, and what is behind it streams away.
    float2 flow = stream(p, uShock.w);
    float eaten = smoothstep(-0.32, 0.32, length(p) + 0.34 * flow.x - uState.z);
    float2 loose = p + flow * eaten * (0.1 + 0.42 * disorder);

    // Where it is eaten, the picture breaks into grains, a cell at a time.
    const float GRAIN = 0.026;
    float2 lane = loose + float2(uShock.z * 0.35, -uShock.z * 0.2) * eaten;
    float2 cell = floor(lane / GRAIN);
    float dice = hash21(cell + 3.0);
    float gone = smoothstep(dice - 0.08, dice + 0.08, eaten * 1.12);
    float2 seat = (cell + 0.5 + 0.56 * (float2(hash21(cell + 17.0), hash21(cell + 41.0)) - 0.5)) * GRAIN;
    float2 from = seat - (lane - loose);
    float away = length(lane - seat);
    float size = GRAIN * (0.3 - 0.17 * eaten) * (0.65 + 0.7 * dice);
    float pixel = 2.0 / uResolution.y / uState.x;
    float dot1 = 1.0 - smoothstep(size - pixel, size + pixel, away);
    dot1 += 0.32 * exp(-away * away / (GRAIN * GRAIN * 0.12));
    float2 q = mix(loose, from, step(0.5, gone));

    float t = uMusicTime * 0.13;
    q = rotate(q, uState.y);
    float radius = length(q);
    float angle = atan(q.y, q.x);
    float along = angle / 6.2831853 + 0.5;

    // The lace. Its two lobes turn with the figure, and its heart stays dark.
    float2 z = rotate(q, -0.72) * 0.78;
    z += float2(sin(q.y * 4.0 + t), sin(q.x * 4.0 - t)) * 0.055 * uCalm.y;
    float lobes = smoothstep(-0.8, 0.2, sin(angle * 2.0 + 3.0));
    float outside = smoothstep(0.16, 0.7, radius);
    float2 figure = julia(z, uFigure.xy) * lobes * outside;
    float lace = figure.x;
    float veil = figure.y;

    // The rays and the strands keep to what is still in order.
    float order = 1.0 - eaten;
    float spectrum = soft(abs(along * 2.0 - 1.0));
    float strand = pow(0.5 + 0.5 * sin(angle * uRays.z + spectrum * 9.0 + uRays.x * 3.0), 20.0);
    strand += 0.7 * pow(0.5 + 0.5 * sin(angle * uRays.y + radius * 7.0 - uRays.x), 10.0);
    float fan = pow(0.5 + 0.5 * sin(angle * 2.0 + 0.1 + uRays.x), 2.0);
    float rays = strand * fan * (0.1 + 0.9 * spectrum) * exp(-abs(radius - 0.6) * 0.8) * (0.45 + 0.55 * uCalm.z) * order;
    float core = pow(0.5 + 0.5 * sin(angle * 24.0 + radius * 27.0 - uRays.x * 2.0), 14.0) * exp(-radius * 5.0) * order;

    // The waveform runs round the figure as one ring. Disorder frays it into threads that wander apart.
    float2 w = rotate(p, uState.y);
    float ringAngle = atan(w.y, w.x);
    float ringAlong = ringAngle / 6.2831853 + 0.5;
    float seam = smoothstep(0.0, 0.05, ringAlong) * smoothstep(0.0, 0.05, 1.0 - ringAlong);
    // Only the wiggle of the waveform is kept. Its slow swing moved the whole bright ring, which flashed.
    float wave = scopeAt(ringAlong) - 0.25 * (scopeAt(ringAlong - 0.025) + scopeAt(ringAlong + 0.025)
        + scopeAt(ringAlong - 0.055) + scopeAt(ringAlong + 0.055));
    wave = clamp(wave, -1.0, 1.0) * seam;
    float base = 0.62 + 0.07 * sin(ringAngle * 3.0 + t) + 0.045 * sin(ringAngle * 7.0 - t * 1.3) + 0.09 * uCalm.x
        + 0.05 * soft(abs(ringAlong * 2.0 - 1.0))
        + 0.009 * sin(ringAngle * 89.0 + soft(abs(ringAlong * 2.0 - 1.0)) * 9.0) * (0.3 + uCalm.w);
    float fray = disorder * disorder;
    float ringed = length(w);
    float ring = 0.0;
    float spark = 0.0;
    for (int i = 0; i < 4; i++) {
        float k = float(i);
        float stray = (k - 1.0) * 0.3 * fray + fray * 0.26 * (noise2(float2(ringAngle * 1.6 + k * 11.0 + 20.0, uShock.w * 1.5 + k)) - 0.5) * seam;
        float gap = abs(ringed - base - stray - wave * (0.045 + 0.02 * k * disorder));
        float share = i == 1 ? 1.0 : smoothstep(0.02, 0.1, abs(stray));
        float line = pixel * 1.3 / (gap + pixel * 1.3) + 0.0035 / (gap + 0.03);
        ring = max(ring, line * share * (1.0 - 0.55 * fray));
        spark = max(spark, pow(0.5 + 0.5 * cos(ringAngle * 41.0 + t * 1.7 + k), 16.0) * pixel * 3.0 / (gap + pixel * 3.5) * share);
    }

    // Grains keep the light of the place they came from, and warm as they age.
    float grained = mix(1.0, dot1 * 2.1, gone);
    float heat = gone * smoothstep(0.25, 1.0, eaten * (0.45 + 0.65 * disorder) + 0.35 * (dice - 0.5));
    // The filled lobes are rolled off, so the lace still reads over them.
    float body = veil / (1.0 + 0.75 * veil);
    float3 thread = mix(uBright, uHot, heat);
    float3 colour = mix(uDeep, mix(uDeep, uHot, 0.75), heat) * (body * 0.95 + lace * 1.2) * grained;
    colour += thread * (lace * lace * 1.5 + 0.42 * body * body) * grained;
    colour += uPale * pow(lace, 5.0) * 0.8 * grained;
    // Loose dust drifts over the dark as well.
    float stray1 = gone * step(0.82, hash21(cell + 71.0)) * dot1;
    colour += mix(uBright, uHot, hash21(cell + 5.0) * disorder) * stray1 * (0.18 + 0.5 * eaten * disorder);
    colour += (uDeep * 0.7 + uBright * 1.1) * (rays * 2.4 + core * 1.3);
    float bright = clamp(ring, 0.0, 1.0);
    colour += mix(uBright, uHot, 0.6 * fray) * ring * 0.75 + uPale * (pow(bright, 5.0) * 0.9 + spark * 0.9);

    float star = pow(hash21(floor(position * 0.5) + uSeed), 90.0) * 0.4;
    colour += uVoid * (0.6 + 0.8 * exp(-seen * seen * 0.9)) + uPale * star * 0.8;
    colour = max(colour, 0.0) * uLight;
    // A soft shoulder keeps the hue of the bright blue instead of cutting it to white.
    colour = colour / (1.0 + max(max(colour.r, colour.g), colour.b) * 0.22) * 1.2;
    return half4(holdRed(clamp(colour, 0.0, 1.0), 0.68, 0.15), 1.0);
}
"""
}
