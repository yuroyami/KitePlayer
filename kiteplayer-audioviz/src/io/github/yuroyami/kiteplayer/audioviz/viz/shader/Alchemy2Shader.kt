package io.github.yuroyami.kiteplayer.audioviz.viz.shader

/**
 * Alchemy 2's picture: the memory field's history of crests as a jade fill, translucent sheets laid
 * over it along a sweep that parts round the opening, each palest behind a crisp fold edge, and the
 * black opening cleared at a ragged lip. The field helpers come from
 * [io.github.yuroyami.kiteplayer.audioviz.viz.field.FieldShader], prepended by [ShaderPreset].
 *
 * Positions match [InkRim]: centred units, y down. `uRim` holds the lip's push along its normal in
 * red, the eased bands in green and the eased push in blue, one texel for each of its 256 samples
 * with a wrap texel at each end.
 */
internal object Alchemy2Shader {

    const val SOURCE: String = """
uniform shader uRim;
uniform float4 uEll;
uniform float4 uTilt;
uniform float4 uFlow;
uniform float4 uLight;
uniform float4 uGround;
uniform float4 uSkirt;

// No pixel may hold saturated red: red stays under 0.65 of R + G + B in linear light.
float3 alchemyRedSafe(float3 c) {
    float3 l = c * c;
    float need = l.r * 0.5385;
    float gb = l.g + l.b;
    if (gb < need) {
        float add = (need - gb) * 0.5;
        l.g += add;
        l.b += add;
    }
    return sqrt(l);
}

// How much of a pixel [px] wide a line [lw] either side of x = 0 covers, box filtered.
float alchemyLine(float x, float lw, float px) {
    float lo = max(x - lw, -0.5 * px);
    float hi = min(x + lw, 0.5 * px);
    return clamp((hi - lo) / px, 0.0, 1.0);
}

half4 main(float2 position) {
    // No camera: the gold line is drawn on the host in screen units and must sit on the ink.
    float2 p = centred(position);
    float d = uTilt.z;
    float phase = uFlow.x;
    // One pixel, and the fold lines' half width: one pixel of a 234 high view, in units of D.
    float px = 2.0 / (uResolution.y * d);
    float lw = 0.5 / 234.0;

    // Elliptical coordinates round the opening: the angle, and the distance out from the lip in D.
    float2 rel = p - uEll.xy;
    float2 q = float2(rel.x * uTilt.x + rel.y * uTilt.y, -rel.x * uTilt.y + rel.y * uTilt.x);
    float2 u = q / uEll.zw;
    float rho = max(length(u), 0.0001);
    float2 g = u / (uEll.zw * rho);
    float gl = max(length(g), 0.0001);
    float ang = atan(u.y, u.x);
    float t = fract(ang / 6.2831853 + 1.0);
    half4 rimAt = uRim.eval(float2(t * 256.0 + 1.5, 0.5));
    float push = (float(rimAt.r) * 0.2 - 0.1) * d;
    // The bands round the rim, eased: a loud band thickens its side of the sheets.
    float bandsAt = float(rimAt.g);
    float beyond = (rho - 1.0) / gl;
    // The push moves only the lip itself. Sheets that followed it shook with every hit and read as flashes.
    float s = (beyond - push * exp(-max(beyond, 0.0) / (0.025 * d))) / d;
    float2 nq = g / gl;
    float2 n = float2(nq.x * uTilt.x - nq.y * uTilt.y, nq.x * uTilt.y + nq.y * uTilt.x);
    // Slow broad warp and a finer crumple, turning round the opening with the eddy.
    // The fold geometry takes a third of the turn: crisp edges that swept fast read as flashes.
    float spin = uSkirt.y;
    float2 spun = rotate(rel, spin * 0.35) + uEll.xy;
    float warp = fbm(spun * 1.2 + float2(3.1 + phase * 0.05, 7.7 - phase * 0.03)) - 0.5;
    float crumple = fbm(spun * 4.5 + float2(11.0 - phase * 0.04, 2.0 + phase * 0.02)) - 0.5;
    float far = smoothstep(0.05, 0.9, s);

    // The sheets lie along the streamlines of a sweep from the upper left to the lower right that
    // parts round the opening, so they pass it on both sides and no fold closes round it.
    float2 sweep = normalize(float2(1.0, 0.55));
    float2 sweepQ = float2(sweep.x * uTilt.x + sweep.y * uTilt.y, -sweep.x * uTilt.y + sweep.y * uTilt.x);
    float2 sweepU = normalize(sweepQ / uEll.zw);
    float r2 = max(dot(u, u), 1.0);
    float along = dot(u, sweepU) * (1.0 + 1.0 / r2);
    float acrossU = (u.y * sweepU.x - u.x * sweepU.y) * (1.0 - 1.0 / r2);
    float across = acrossU * uEll.w / d;
    // The lip's push, eased, moves the sheets nearest the lip with it, so the waveform and a hit
    // reshape them without shaking their crisp edges every frame.
    float pushHeard = (float(rimAt.b) * 0.2 - 0.1) * d;
    float pushed = -pushHeard * exp(-max(beyond, 0.0) / (0.06 * d)) / d;
    float sw = sqrt(across * across + 0.1 * s * s) + pushed + (0.2 + 0.1 * far) * warp + 0.05 * crumple
        + 0.03 * uFlow.z * sin(along * 2.0 + phase * 0.4 + 1.3);

    // The body texture and the sheets' extent drift with a small share of the turn.
    float drift = spin * 0.5;
    float2 streakAt = float2(along * 2.0 + across * 6.0 + drift * 4.0, 7.0);
    float streak = noise2(streakAt + float2(0.0, sw * 45.0)) * 0.8 + noise2(streakAt * 3.0 + float2(sw * 150.0, 3.0)) * 0.2;
    float2 turned = rotate(q / d, 0.25 * phase);
    float grain = noise2(turned * 30.0 + float2(sw * 40.0, 0.0));
    // The treble roughens the sheets' body, not their edges.
    float body = streak + uFlow.y * (grain - 0.45) * 1.2;

    // A tall view keeps one dark channel running down out of the core.
    float channel = 1.0;
    if (uTilt.w > 0.5) {
        float2 down = normalize(float2(0.3, 1.0));
        float alongDown = dot(rel, down);
        float off = dot(rel, float2(-down.y, down.x));
        float width = 0.05 + 0.05 * max(alongDown, 0.0);
        channel = 1.0 - 0.8 * step(0.0, alongDown) * exp(-off * off / (width * width));
    }

    float3 ground = uGround.rgb;
    float3 deep = palette(0.0);
    float3 jade = palette(0.5);
    float3 mint = palette(1.0);
    float3 pale = mix(mint, float3(1.0), 0.5);
    // The sheets below and right of the opening catch the most light.
    float facing = dot(rel / max(length(rel), 0.0001), float2(0.75, 0.66));
    float litSide = 0.35 + 0.65 * clamp(facing * 0.5 + 0.5, 0.0, 1.0);
    // Light comes up out of the throat, so the folds nearest the opening glow most.
    float throat = 0.9 + 0.5 * exp(-max(s, 0.0) / 0.2);
    float thin = 1.0 / uFlow.w;
    float3 colour = ground + deep * 0.12;
    float cover = 0.0;

    // The history: every crest the lip wrote, carried out and round, read through the same folds.
    float2 bend = float2(warp, crumple * 0.6) * 0.16 * far;
    float2 at = position + bend * uResolution.y * 0.5;
    float2 ink = fieldAt(at);
    float hv = clamp(ink.x, 0.0, 1.0);
    // A new crest fades in over a third of a second, so a hit thickens the ink rather than flashing.
    float settled = smoothstep(0.0, 0.35, ink.y);
    float histA = clamp(hv * 0.7 * thin, 0.0, 0.5) * (0.4 + 0.6 * settled) * (0.7 + 0.5 * body) * channel;
    colour = mix(colour, mix(deep, jade, 0.2 + 0.3 * litSide) * throat, histA);
    cover = histA;
    if (uLight.z > 0.5) {
        // The history's edges are strokes along the sweep, never whole rings.
        float2 slope = fieldSlope(at);
        float hw = lw / px;
        float stroke = smoothstep(0.55, 0.75, noise2(float2(along * 0.9 + 2.0, 9.0 + across * 3.0)));
        float lines = max(isoLine(hv, 0.3, hw, slope), 0.6 * isoLine(hv, 0.6, hw, slope));
        colour = mix(colour, pale, lines * settled * stroke * (0.25 + 0.4 * litSide) * channel);
    }

    // The skirt: translucent sheets along the sweep, drawn from the outermost in, so each inner
    // sheet lies over the ones beyond it. uSkirt.x counts sheets travelled and wraps at 16.
    float lane = floor(uSkirt.x);
    float slide = uSkirt.x - lane;
    for (int i = 0; i < 9; i++) {
        float fi = 8.0 - float(i);
        float k = fi + slide;
        float id = mod(fi - lane, 16.0);
        float o = 0.02 + k * (0.045 + 0.008 * k) + 0.03 * uFlow.z * sin(along * 1.3 + id * 1.9 + phase * 0.17);
        float x = sw - o;
        float born = smoothstep(0.0, 0.8, k) * (1.0 - smoothstep(7.6, 8.9, k));
        // Each sheet comes and goes along the sweep. Its edge is a shorter stroke inside its fill.
        float reach = noise2(float2(along * 0.55 + phase * 0.03 + drift * 0.4, id * 3.1 + 0.5 + across * 2.5));
        float shape = smoothstep(0.22, 0.48, reach) * born * channel;
        float edgeOn = smoothstep(0.45, 0.68, reach) * born * channel;
        // The fold line wavers finely, like crushed silk.
        float xe = x + 0.012 * (noise2(spun * 9.0 + float2(id * 3.7, 1.0)) - 0.5);
        float inside = smoothstep(-px, px, xe);
        // A dark crease under the fold, on the side toward the opening.
        colour *= 1.0 - 0.45 * edgeOn * exp(xe / 0.012) * (1.0 - inside);
        // Each sheet is palest just behind its fold and fades through jade into dark.
        float xi = max(xe, 0.0);
        float tone = exp(-xi / 0.085);
        float glow = clamp(tone * (0.3 + 0.9 * litSide), 0.0, 1.0);
        float3 fillC = glow > 0.5 ? mix(jade, pale, (glow - 0.5) * 2.0) : mix(deep, jade, glow * 2.0);
        // A low hit lifts the fills near the throat a little, well under a flash.
        fillC *= throat * (0.75 + 0.5 * body) * (1.0 + 0.08 * uLight.w * exp(-max(s, 0.0) / 0.25));
        // Loud bands thicken the fill, never the edge.
        float fillA = inside * shape * clamp((0.04 + 0.8 * tone) * (0.85 + 0.3 * bandsAt) * (0.8 + 0.4 * body) * thin, 0.0, 0.92);
        colour = mix(colour, fillC, fillA);
        cover = cover + fillA * (1.0 - cover);
        // The fold itself: a thin crisp pale line, the same on a loud beat as a quiet one.
        colour = mix(colour, pale, alchemyLine(xe, lw, px) * edgeOn * (0.35 + 0.5 * litSide));
    }

    // Fine veins inside the sheets. The low quality path leaves them out.
    if (uLight.z > 0.5) {
        // Long faint threads that run with the sweep.
        float vn = noise2(float2(along * 2.5 + warp * 3.0 + drift, sw * 70.0 + 3.0));
        float vn2 = noise2(float2(along * 4.0 + 4.0 - drift, sw * 45.0 + crumple * 6.0));
        float vein = max(1.0 - smoothstep(0.0, 0.03, abs(vn - 0.5)), 0.7 * (1.0 - smoothstep(0.0, 0.025, abs(vn2 - 0.5))));
        colour += mix(jade, mint, 0.6) * vein * 0.16 * cover;
    }

    colour = mix(ground + deep * 0.05, colour, channel);

    // The lip: ragged and nearly still, most broken below and right where the sheets fold over it,
    // with a dark crease under them.
    float lipNoise = fbm(rel * 5.0 + float2(phase * 0.04, 1.7)) - 0.5;
    float sl = s + (0.07 + 0.07 * clamp(facing, 0.0, 1.0)) * lipNoise + 0.015 * crumple;
    colour *= 1.0 - 0.5 * exp(-max(sl, 0.0) / 0.012);
    float open = 1.0 - smoothstep(-px, px, sl);
    colour = mix(colour, ground * 0.5, open);

    // Ambient times the light scale, plus the lit part times the lift.
    // A steep lift, so a calm pad reads clearly dimmer than a drum loop.
    colour *= 1.4 * (0.04 + 0.96 * pow(uLight.x, 1.25)) * uLight.y;
    return half4(alchemyRedSafe(clamp(colour, 0.0, 1.0)), 1.0);
}
"""
}
