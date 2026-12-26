package io.github.yuroyami.kiteplayer.audioviz.viz.presets

/** The program of [Honeycomb]. Positions are centred units until [HoneycombShader.SOURCE]'s `hive`, which answers in tiles. */
internal object HoneycombShader {
    const val SOURCE = """
// 13 by 13 tiles by their axial place: the level in red, the white edge in green, a fixed random in blue.
uniform shader uTiles;
// 64 colours from a quiet tile to a loud one.
uniform shader uRamp;
// The shares of the flat hive, the dome, the tunnel and the spiral. They add up to one.
uniform float4 uForm;
// The radius of a tile, the turn of the hive, how far a drop has thrown the tiles, the light.
uniform float4 uHive;
// The front of a low hit: its radius, its push, and the middle of the hive.
uniform float4 uWave;
// How far the stars have flown, how long they are, the phase of the sheen, the level.
uniform float4 uSky;
uniform float3 uGround;

const float ROOT3 = 1.7320508;

// A place on the screen as a place on the flat hive, in tile radii.
float2 hive(float2 p) {
    p -= uWave.zw;
    // The dome leans away at its top.
    p /= 1.0 + 0.2 * uForm.y * p.y;
    float r = max(length(p), 1e-4);
    float2 way = p / r;
    float front = (r - uWave.x) / 0.26;
    float from = r - uWave.y * exp(-front * front);
    float dome = from * (0.62 + 0.36 * from * from);
    float tunnel = from * 2.05 / (0.66 + 0.86 * from);
    float span = from * (uForm.x + uForm.w) + dome * uForm.y + tunnel * uForm.z;
    span /= 1.0 + 0.9 * uHive.z;
    return rotate(way * span, uHive.y + uForm.w * 0.85 * (span - 0.5)) / uHive.x;
}

// The axial place of the tile that holds a point.
float2 tileOf(float2 u) {
    float q = ROOT3 / 3.0 * u.x - u.y / 3.0;
    float r = 2.0 / 3.0 * u.y;
    float s = -q - r;
    float3 near = floor(float3(q, r, s) + 0.5);
    float3 away = abs(near - float3(q, r, s));
    if (away.x > away.y && away.x > away.z) near.x = -near.y - near.z;
    else if (away.y > away.z) near.y = -near.x - near.z;
    return near.xy;
}

float ringOf(float2 tile) {
    return max(max(abs(tile.x), abs(tile.y)), abs(tile.x + tile.y));
}

float4 tileAt(float2 tile) {
    return float4(uTiles.eval(tile + 6.5));
}

// The signed distance to a pointed hexagon whose side is half a unit away at [apothem], with soft corners.
float hexagon(float2 p, float apothem) {
    const float SOFT = 0.07;
    p = abs(p.yx);
    float a = apothem - SOFT;
    p -= 2.0 * min(dot(float2(-0.8660254, 0.5), p), 0.0) * float2(-0.8660254, 0.5);
    p -= float2(clamp(p.x, -0.57735027 * a, 0.57735027 * a), a);
    return length(p) * sign(p.y) - SOFT;
}

float3 rampAt(float where) {
    return float3(uRamp.eval(float2(0.5 + clamp(where, 0.0, 1.0) * 63.0, 0.5)).rgb);
}

// Streaks that rush out from the middle, longer and brighter as they near the edge.
float stars(float2 p, float lanes, float shift) {
    float r = length(p);
    float turn = atan(p.y, p.x) / 6.2831853 + 0.5;
    float lane = floor(turn * lanes);
    float dice = hash21(float2(lane, shift));
    float other = hash21(float2(lane + 31.0, shift));
    float gone = fract(dice + uSky.x * (0.5 + 0.8 * other));
    float head = 0.12 + 2.3 * gone * gone;
    float tail = head * (0.04 + uSky.y * (0.25 + 0.5 * other));
    float across = abs(fract(turn * lanes) - 0.5) / lanes * 6.2831853 * r;
    float thin = (0.7 + 0.9 * gone) * 1.2 / uResolution.y;
    float line = 1.0 - smoothstep(thin, thin + 2.0 / uResolution.y, across);
    float along = smoothstep(head - tail, head, r) * (1.0 - smoothstep(head, head + 0.012, r));
    return line * along * smoothstep(0.0, 0.25, gone) * step(0.35, other);
}

half4 main(float2 position) {
    float2 p = centred(position);
    float light = uHive.w;
    float r = length(p - uWave.zw);

    // The ground is dark in the middle and glows to the edges. The hive throws a soft shadow on it.
    float3 colour = uGround * (0.1 + 0.9 * smoothstep(0.0, 1.9, r));
    float sky = stars(p - uWave.zw, 84.0, 1.0) + 0.7 * stars(p - uWave.zw, 131.0, 2.0);
    colour += float3(0.86, 0.84, 0.95) * sky * (0.25 + 0.55 * uSky.w);

    float2 u = hive(p);
    float2 tile = tileOf(u);
    float ring = ringOf(tile);
    if (ring < 6.5) {
        // One pixel in tile radii, measured across the bend of the hive.
        float step1 = 2.0 / uResolution.y;
        float pixel = max(length(hive(p + float2(step1, 0.0)) - u), length(hive(p + float2(0.0, step1)) - u));
        float4 told = tileAt(tile);
        float level = told.r;
        float2 middle = float2(ROOT3 * (tile.x + tile.y * 0.5), 1.5 * tile.y);
        float2 here = u - middle;
        // A drop turns each tile its own way, and a tile thrown out is smaller than the place it left.
        here = rotate(here, uHive.z * (told.b - 0.5) * 5.0);
        float loud = smoothstep(0.02, 0.5, level);
        float most = 0.8660254 * (0.8 + 0.15 * loud) * (1.0 - 0.3 * uHive.z);
        float away = hexagon(here, most);
        float cover = 1.0 - smoothstep(-pixel, pixel, away);
        float3 ink = rampAt(level);

        // Shade by the shape the hive is bent into.
        float depth = 1.0 - uForm.z * 0.5 * exp(-r * 2.6);
        depth *= 1.0 - uForm.y * 0.45 * smoothstep(0.6, 1.4, r + 0.35 * p.y);

        // A glass face: lit from the upper left, with a bright bevel there and a dark one across from it.
        float2 lamp = float2(-0.55, -0.83);
        float slope = dot(here, lamp);
        float bevel = smoothstep(-0.17, -0.03, away);
        float2 side = normalize(here + 1e-4);
        float facing = dot(side, lamp);
        float3 face = ink * (0.95 + 0.16 * slope);
        face += (ink * 0.45 + 0.1) * bevel * max(facing, 0.0) * loud;
        face *= 1.0 - 0.42 * bevel * max(-facing, 0.0);
        // A slow sheen crosses the whole hive.
        float band1 = fract((p.x * 0.8 + p.y * 0.45) * 0.32 - uSky.z) - 0.5;
        face += (0.1 + 0.25 * ink) * exp(-band1 * band1 * 260.0) * loud;

        // The light of a tile fills the joint round it.
        float leak = exp(-max(away, 0.0) * 11.0) * loud;
        colour *= 1.0 - 0.6 * exp(-max(away, 0.0) * 8.0);
        colour += ink * leak * 0.42 * (1.0 - cover) * depth;
        float body = cover * (0.45 + 0.55 * smoothstep(0.03, 0.3, level));
        colour = mix(colour, face * depth, body);
        // A tile that was loud keeps a white edge for a while.
        float rim = 1.0 - smoothstep(0.6 * pixel, 1.7 * pixel, abs(away + 0.6 * pixel));
        colour = mix(colour, mix(ink, float3(1.0), 0.75), rim * told.g * 0.9 * depth);
    }
    colour = clamp(colour, 0.0, 1.0) * light;
    return half4(holdRed(colour, 0.7, 0.2), 1.0);
}
"""
}
