package io.github.yuroyami.kiteplayer.audioviz.viz.presets

/**
 * The paper pass of [Contour]: the sheet map of [PaperRelief] read smoothly and drawn as stacked
 * paper at the screen's own resolution.
 *
 * The grid arrives as a small picture, one texel per vertex. Its height in sheets is split over the
 * red and green channels, so it keeps sixteen bits. Blue holds the bank and the light of the sound:
 * from the middle up for the upper bank, from the middle down for the lower. Four hardware-blended reads
 * give a cubic B-spline of the grid, smooth enough that a sheet edge can slide by a fraction of a
 * pixel. Eight more reads give that surface's slope, which turns the gap between a height and a
 * sheet edge into a distance in pixels, so every edge, lip and line keeps its width however steep
 * the ground is. The slope's direction against the light decides which edges cast a soft shadow
 * on the sheet below and which catch a band of light.
 *
 * Every colour arrives already lit, so the shader does no exposure of its own. The paper grain is
 * fixed to the view and never moves.
 */
internal object ContourShader {

    const val SOURCE: String = """
uniform shader uGrid;
// The grid's size in vertices, and how its 16 bits map onto heights in sheets: from + code * span.
uniform float2 uGridSize;
uniform float2 uCode;
// The sheet at which the bank ramps reach their highest colour.
uniform float uTopSheet;
uniform float3 uDeep;
uniform float3 uWater;
uniform float3 uUpLow;
uniform float3 uUpMid;
uniform float3 uUpHigh;
uniform float3 uLoLow;
uniform float3 uLoHigh;
uniform float3 uCream;
uniform float3 uRed;
// Half widths in pixels of the red shore, a plain lip and a cream lip, and the shadow's reach.
uniform float4 uInk;
// Unit step toward the light, in pixels.
uniform float2 uLightDir;
// Shadow darkness, how much a plain lip lightens, grain strength, and D in pixels.
uniform float4 uPaper;
// Every how many sheets a lip is cream, on the upper bank and on the lower bank.
uniform float2 uCreamEvery;
// The lit band along each sheet's own edge: its width in pixels and how much it lightens.
uniform float2 uRelief;
// The light of the sound: what a lip keeps without it, and how much it lightens a sheet.
uniform float2 uSound;
// Rings on the water that leave the shores after a kick: how deep each is, in sheets, and its light.
uniform float3 uRingAt;
uniform float3 uRingLight;

float heightOf(half4 texel) {
    return uCode.x + (float(texel.r) * 65280.0 + float(texel.g) * 255.0) / 65535.0 * uCode.y;
}

float heightAt(float2 point) {
    return heightOf(uGrid.eval(point));
}

// The colour of sheet n: two water sheets, then a ramp per bank, mixed by how far the pixel is on the upper bank.
float3 sheet(float n, float upper) {
    if (n < -1.5) return uDeep;
    if (n < -0.5) return uWater;
    float t = clamp(n / uTopSheet, 0.0, 1.0);
    float3 high = t < 0.5 ? mix(uUpLow, uUpMid, t * 2.0) : mix(uUpMid, uUpHigh, t * 2.0 - 1.0);
    float3 low = mix(uLoLow, uLoHigh, t);
    return mix(low, high, upper);
}

half4 main(float2 position) {
    // Into vertex units, where vertex i sits at i and its texel centre at i + 0.5.
    float2 toGrid = (uGridSize - 1.0) / uResolution;
    float2 c = position * toGrid;
    float2 i = floor(c);
    float2 f = c - i;
    float2 f2 = f * f;
    float2 f3 = f2 * f;
    float2 r = 1.0 - f;
    // Cubic B-spline weights for texels i - 1 to i + 2, paired so each pair is one blended read.
    float2 w0 = r * r * r / 6.0;
    float2 w1 = (3.0 * f3 - 6.0 * f2 + 4.0) / 6.0;
    float2 w3 = f3 / 6.0;
    float2 lowPair = w0 + w1;
    float2 highPair = 1.0 - lowPair;
    float2 lowAt = i - 0.5 + w1 / lowPair;
    float2 highAt = i + 1.5 + w3 / highPair;
    // The weights' slopes. Each pair keeps one sign, so the slope is two blended reads a row as well.
    float2 slopePair = 0.5 + f - f2;
    float2 slopeLowAt = i - 0.5 + (2.0 * f - 1.5 * f2) / slopePair;
    float2 slopeHighAt = i + 1.5 + 0.5 * f2 / slopePair;

    half4 t00 = uGrid.eval(float2(lowAt.x, lowAt.y));
    half4 t10 = uGrid.eval(float2(highAt.x, lowAt.y));
    half4 t01 = uGrid.eval(float2(lowAt.x, highAt.y));
    half4 t11 = uGrid.eval(float2(highAt.x, highAt.y));
    float height = lowPair.y * (lowPair.x * heightOf(t00) + highPair.x * heightOf(t10)) +
        highPair.y * (lowPair.x * heightOf(t01) + highPair.x * heightOf(t11));
    float upper = lowPair.y * (lowPair.x * float(t00.b) + highPair.x * float(t10.b)) +
        highPair.y * (lowPair.x * float(t01.b) + highPair.x * float(t11.b));
    float sound = clamp((abs(upper - 0.5) - 0.13) / 0.37, 0.0, 1.0);
    upper = smoothstep(0.42, 0.58, upper);
    float across = slopePair.x * (
        lowPair.y * (heightAt(float2(slopeHighAt.x, lowAt.y)) - heightAt(float2(slopeLowAt.x, lowAt.y))) +
        highPair.y * (heightAt(float2(slopeHighAt.x, highAt.y)) - heightAt(float2(slopeLowAt.x, highAt.y))));
    float down = slopePair.y * (
        lowPair.x * (heightAt(float2(lowAt.x, slopeHighAt.y)) - heightAt(float2(lowAt.x, slopeLowAt.y))) +
        highPair.x * (heightAt(float2(highAt.x, slopeHighAt.y)) - heightAt(float2(highAt.x, slopeLowAt.y))));
    // Sheets per pixel.
    float steep = max(length(float2(across * toGrid.x, down * toGrid.y)), 0.00001);

    // Almost flat ground has no edge to draw: a line there would be a blot.
    float drawn = smoothstep(1.3, 3.4, steep * uPaper.w);

    // The nearest sheet edge and how far this pixel is from it, positive on the higher sheet.
    float edge = floor(height + 0.5);
    float away = (height - edge) / steep;
    float3 colour = mix(sheet(edge - 1.0, upper), sheet(edge, upper), clamp(0.5 + away, 0.0, 1.0));
    colour *= 1.0 + uSound.y * sound * step(-0.5, floor(height));

    // A fine lip just inside the higher sheet of a land edge, cream every second or third sheet.
    if (edge > 0.5 || (edge > -0.5 && upper < 0.5)) {
        float every = mix(uCreamEvery.y, uCreamEvery.x, step(0.5, upper));
        float cream = step(0.5, edge) * step(mod(edge + 0.5, every), 1.0);
        float halfWidth = mix(uInk.y, uInk.z, cream) * (1.0 + 0.7 * sound);
        float lip = clamp(halfWidth + 0.5 - abs(away - halfWidth), 0.0, 1.0) * drawn;
        float3 lit = mix(sheet(edge, upper) * (1.0 + uPaper.y), uCream * mix(uSound.x, 1.0, sound), cream);
        colour = mix(colour, lit, lip);
    }

    // The relief of stacked paper. A higher sheet toward the light casts a soft shadow on the
    // sheet below, darkest at its foot, and each sheet's own edge catches a band of light. Steep
    // banks pack the bands close, so they read deepest there.
    float base = floor(height);
    float dUp = (base + 1.0 - height) / steep;
    float dLow = (height - base) / steep;
    float facing = dot(float2(across * toGrid.x, down * toGrid.y) / steep, uLightDir);
    float shade = uPaper.x * smoothstep(-0.35, 0.65, facing) * mix(0.4, 1.0, drawn);
    float catches = uRelief.y * smoothstep(-0.35, 0.65, -facing) * step(-0.5, base);
    float here = (1.0 - shade * exp(-dUp / uInk.w)) * (1.0 + catches * exp(-dLow / uRelief.x));
    // Within a pixel of an edge, blend with the value just across it.
    float factor = here;
    if (dLow < 0.5) factor = mix(1.0 - shade, here, dLow + 0.5);
    if (dUp < 0.5) factor = mix(1.0 + uRelief.y * smoothstep(-0.35, 0.65, -facing) * step(-1.5, base), here, dUp + 0.5);
    // The sound's own light reaches into the shade of the bank.
    factor = mix(factor, max(factor, 1.1), 0.85 * sound * step(0.0, height));
    colour *= factor;

    // The rings a kick sends out over the water, thin and even.
    if (height < 0.0) {
        float3 off = abs(float3(height) + uRingAt) / steep;
        float3 ring = clamp(uInk.y + 1.0 - off, 0.0, 1.0) * uRingLight * drawn;
        colour = mix(colour, uUpHigh, clamp(ring.x + ring.y + ring.z, 0.0, 1.0));
    }

    // The one red edge: the waterline of the upper bank.
    float red = clamp(uInk.x + 0.5 - abs(height / steep), 0.0, 1.0) * upper * step(abs(edge), 0.5);
    colour = mix(colour, uRed, red);

    // Matte fibrous grain, fixed to the view.
    float2 m = position / uPaper.w;
    float grain = 0.6 * noise2(m * 150.0) + 0.4 * noise2(float2(m.x * 45.0 + m.y * 20.0, m.y * 260.0 - m.x * 60.0));
    colour *= 1.0 + uPaper.z * (grain - 0.5);
    return half4(clamp(colour, 0.0, 1.0), 1.0);
}
"""
}
