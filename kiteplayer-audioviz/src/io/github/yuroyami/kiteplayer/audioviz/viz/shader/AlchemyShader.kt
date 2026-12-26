package io.github.yuroyami.kiteplayer.audioviz.viz.shader

/**
 * Alchemy's picture: the memory field as banded, lit ink with iso-lines, the core, the kick push
 * ring from the impulse list, and the Gas form's filaments. No pixel holds saturated red, in any
 * palette. The field helpers come from
 * [io.github.yuroyami.kiteplayer.audioviz.viz.field.FieldShader], prepended by [ShaderPreset].
 */
internal object AlchemyShader {
    /** The most red a pixel of either Alchemy holds. Their inks were tuned under the shared limit, and keep their look. */
    const val RED_SHARE = 0.65f

    const val SOURCE: String = """
uniform float uInkSteps;
uniform float4 uGold;
uniform float uPush;
uniform float uGas;
uniform float uFold;

half4 main(float2 position) {
    float2 p = centred(camPoint(position));
    float radius = length(p);
    float hue = uWalk;
    float px = uResolution.y * 0.5;

    // A kick's ring is a ripple in the liquid: it bends what lies under it and carries a thin light.
    float2 bend = float2(0.0);
    float rings = 0.0;
    for (int i = 0; i < 4; i++) {
        if (float(i) >= uImpulseCount) break;
        float4 b = impulseB(i);
        if (abs(b.y * 3.0) > 0.5) continue;
        float ringAge = b.x * 8.0;
        if (ringAge > 0.8) continue;
        float front = radius - ringAge * 1.6;
        float left = impulseA(i).z * (1.0 - ringAge / 0.8);
        bend += p / max(radius, 0.05) * front * exp(-front * front * 260.0) * left;
        rings += exp(-front * front * 2600.0) * left;
    }
    // Fine wrinkles under the small grid, so an edge is liquid at the screen's own resolution.
    float2 w = p * 4.5 + float2(uMusicTime * 0.12, -uMusicTime * 0.09);
    float2 wrinkle = float2(noise2(w), noise2(w + 37.2)) - 0.5;
    wrinkle += (float2(noise2(w * 2.7 + 11.0), noise2(w * 2.7 + 71.0)) - 0.5) * 0.2;
    float2 at = position - bend * px * 1.4 + wrinkle * px * 0.05;

    float2 ink = fieldAt(at);
    float2 slope = fieldSlope(at);
    // The light follows the steady reading of the ink, which cannot flicker, and the lines the ink itself.
    float value = max(fieldExtra(at), 0.0);
    float held = smoothstep(0.02, 0.22, value - ink.x);
    float age = ink.y;
    float wet = smoothstep(0.05, 0.2, value);

    // The ink is a liquid: flat steps with a rounded shoulder, lit from the upper left.
    // On a wide flat layer the step is a slope, or all of the layer would cross it in the same frame.
    float plain = 1.0 - smoothstep(0.0, 0.4, length(slope) * uResolution.y);
    float stepped = mix(bands(value, uInkSteps), max(value - 0.5 / uInkSteps, 0.0), plain);
    float body = mix(stepped + 0.5 / uInkSteps, value, 0.45);
    float2 tilt = slope * uResolution.y * 0.06 * (1.0 - 0.8 * held);
    float3 normal = normalize(float3(-tilt.x, -tilt.y, 1.0));
    float light = clamp(dot(normal, normalize(float3(-0.55, -0.65, 0.55))), 0.0, 1.0);
    float gloss = pow(clamp(dot(normal, normalize(float3(-0.32, -0.4, 0.86))), 0.0, 1.0), 48.0);

    // New ink burns at the light end of the palette and cools through it as it ages.
    float young = exp(-age * 0.9);
    float walkAt = 0.12 + hue + (1.0 - young) * 1.1 + stepped * 0.2;
    // Thin ink shows the palette's cool depth, and only thick ink holds the full colour.
    float thick = smoothstep(0.12, 0.62, body);
    float3 band = mix(palette(0.06 + 0.2 * body) * 0.85, paletteCycled(walkAt), thick);
    float3 colour = band * (0.06 + 1.6 * body * sqrt(body)) * (0.85 + 0.33 * light) * (0.55 + 0.6 * young) * wet;
    colour += paletteCycled(walkAt + 0.35) * exp(-age * 3.0) * body * body * 0.32 * wet;
    colour += mix(band, float3(1.0), 0.55) * gloss * (0.05 + 0.25 * body) * wet * (1.0 - held) * (1.0 - smoothstep(0.0, 0.12, 0.12 - length(tilt)));

    // The light end of a palette is pale, so the ink gets its colour back.
    colour = max(mix(float3(dot(colour, float3(0.2126, 0.7152, 0.0722))), colour, 1.45), float3(0.0));

    // Iso-lines at every step: thin, bright, one pixel wide at 1080 lines.
    float halfWidth = max(0.5, uResolution.y / 2000.0);
    float lines = 0.0;
    for (int i = 1; i < 10; i++) {
        float level = float(i) / uInkSteps;
        if (level >= 1.0) break;
        lines = max(lines, isoLine(ink.x, level, halfWidth, slope) * (0.25 + 0.75 * level));
    }
    colour = mix(colour, paletteCycled(walkAt + 0.4), lines * (1.0 - plain) * (0.35 + 0.55 * young));

    // The Gas form: ridge filaments stretched along the flow, where the ink is.
    if (uGas > 0.01) {
        float2 f = float2(p.x * 2.5, p.y * 9.0);
        float n = fbm(f + float2(11.3, 5.7) + uMusicTime * 0.05);
        float v = (n - 0.5) * 3.2;
        float strand = pow(max(1.0 - abs(v), 0.0), 4.0);
        float wisp = pow(max(1.0 - abs(fract(n * 3.0 + 0.5) * 2.0 - 1.0), 0.0), 16.0);
        float3 gasColour = paletteCycled(0.8 + hue) * strand + paletteCycled(0.3 + hue) * wisp * 0.6;
        colour = mix(colour, colour + gasColour * (0.12 + 0.7 * value), uGas);
    }

    // The core: a small light in the ink's own colour that a kick widens.
    float pixels = radius * px;
    float coreSize = max(1.5, uResolution.y * 0.007) * (1.0 + 0.5 * uPush);
    float halo = exp(-pixels / (coreSize * 4.0)) * (0.35 + 0.65 * uPush);
    colour += mix(paletteCycled(0.55 + hue), float3(1.0), 0.4) * halo * (1.0 - 0.75 * wet);
    colour = mix(colour, float3(1.0), exp(-pixels * pixels / (coreSize * coreSize)));
    colour += paletteCycled(0.55 + hue) * rings * (0.12 + 0.5 * value);

    // The transmutation: gold inside the spreading front and inside the cooling one, lit as metal.
    // Thick ink turns first and cools last, so the front follows the ink and is not a circle.
    float reach = radius - 0.35 * (value - 0.3);
    float gold = (1.0 - smoothstep(uGold.x - 0.25, uGold.x, reach)) * (1.0 - smoothstep(uGold.y - 0.25, uGold.y, reach));
    gold *= smoothstep(0.1, 0.4, value);
    float3 goldInk = float3(1.0, 0.7, 0.13) * (0.05 + 1.5 * body * body) * (0.4 + 1.1 * light) + float3(1.0, 0.9, 0.62) * (lines * 0.7 + gloss * 0.8);
    colour = mix(colour, goldInk * wet, gold);

    // Stars far below the ink, so they show only where there is none.
    float star = pow(hash21(floor(position * 540.0 / uResolution.y) + uSeed), 260.0) * 0.5;
    colour += (float3(star) + paletteCycled(0.15 + hue) * 0.025) * (1.0 - wet);
    return half4(holdRed(clamp(toneMap(colour), 0.0, 1.0), $RED_SHARE, 0.5), 1.0);
}
"""
}
