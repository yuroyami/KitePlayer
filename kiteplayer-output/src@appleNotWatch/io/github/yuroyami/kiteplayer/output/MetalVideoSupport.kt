@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.VideoScale
import io.github.yuroyami.kiteplayer.spi.ColorMatrix
import io.github.yuroyami.kiteplayer.spi.ColorSpaceInfo
import io.github.yuroyami.kiteplayer.spi.OverlayImage
import io.github.yuroyami.kiteplayer.spi.PlayerPixelFormat
import io.github.yuroyami.kiteplayer.spi.SubtitleOverlay
import io.github.yuroyami.kiteplayer.spi.VideoFrame
import io.github.yuroyami.kiteplayer.subtitle.RgbaBitmap
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreVideo.kCVPixelFormatType_32BGRA
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr10BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_422YpCbCr10BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_422YpCbCr10BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_422YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_422YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_444YpCbCr10BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_444YpCbCr10BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_444YpCbCr8BiPlanarFullRange
import platform.CoreVideo.kCVPixelFormatType_444YpCbCr8BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_422YpCbCr16BiPlanarVideoRange
import platform.CoreVideo.kCVPixelFormatType_444YpCbCr16BiPlanarVideoRange
import platform.Foundation.NSError
import platform.Metal.MTLBlendFactorOne
import platform.Metal.MTLBlendFactorOneMinusSourceAlpha
import platform.Metal.MTLDeviceProtocol
import platform.Metal.MTLLibraryProtocol
import platform.Metal.MTLPixelFormatBGRA8Unorm
import platform.Metal.MTLPixelFormatR16Unorm
import platform.Metal.MTLPixelFormatR8Unorm
import platform.Metal.MTLPixelFormatRG16Unorm
import platform.Metal.MTLPixelFormatRG8Unorm
import platform.Metal.MTLPixelFormatRGBA8Unorm
import platform.Metal.MTLPixelFormatRGBA16Float
import platform.Metal.MTLRenderPipelineDescriptor
import platform.Metal.MTLRenderPipelineStateProtocol
import platform.Metal.MTLTextureDescriptor
import platform.Metal.MTLTextureProtocol
import platform.Metal.MTLTextureUsageRenderTarget
import platform.Metal.MTLTextureUsageShaderRead

/**
 * How a Metal renderer reads a frame's pixels. The output module never depends on the
 * FFmpeg backend, so a consumer that owns both sides supplies this resolver, exactly the way the
 * CG renderers take their `convert` lambda. The two shapes are the two truths a frame can have:
 * a CVPixelBuffer straight from VideoToolbox (zero copies), or software planes read out of the
 * decoder's buffers (one memcpy per plane, no colour conversion on the CPU, which is law 2 of
 * YUV until the GPU).
 */
public fun interface MetalPictureResolver {
    /** Null refuses the frame; the renderer counts it failed rather than guessing. */
    public fun resolve(frame: VideoFrame): MetalPicture?
}

public sealed class MetalPicture {
    /** An IOSurface-backed CVPixelBuffer. The renderer wraps its planes with no copy. */
    public class CorePixelBuffer(public val buffer: COpaquePointer) : MetalPicture()

    /** Decoded planes copied out of the frame, still in their native pixel format. */
    public class SoftwarePlanes(
        public val width: Int,
        public val height: Int,
        public val format: PlayerPixelFormat,
        public val planes: List<Plane>,
    ) : MetalPicture() {
        private var onRelease: (() -> Unit)? = null
        private val released = kotlinx.atomicfu.atomic(false)

        /**
         * The same planes, and [onRelease] runs once when the renderer no longer reads their
         * arrays (#840). A resolver that takes the arrays from a pool gives them back there.
         */
        public constructor(
            width: Int,
            height: Int,
            format: PlayerPixelFormat,
            planes: List<Plane>,
            onRelease: () -> Unit,
        ) : this(width, height, format, planes) {
            this.onRelease = onRelease
        }

        init {
            require(width > 0 && height > 0) { "SoftwarePlanes needs positive dimensions, got ${width}x$height" }
            require(planes.isNotEmpty()) { "SoftwarePlanes needs at least one plane" }
        }

        /** Says that no renderer reads the arrays any more. Only the first call counts. */
        internal fun release() {
            if (released.compareAndSet(expect = false, update = true)) onRelease?.invoke()
        }

        public class Plane(
            public val bytes: ByteArray,
            public val bytesPerRow: Int,
            public val rows: Int,
        ) {
            init {
                // The upload path hands `bytes` to Metal pinned, so the declared geometry must
                // never describe more storage than the array actually holds: Metal would read
                // past the pin. Checked in Long because bytesPerRow * rows can overflow Int.
                require(bytesPerRow > 0) { "bytesPerRow must be positive, got $bytesPerRow" }
                require(rows > 0) { "rows must be positive, got $rows" }
                require(bytes.size.toLong() >= bytesPerRow.toLong() * rows.toLong()) {
                    "plane storage is ${bytes.size} bytes but bytesPerRow=$bytesPerRow x rows=$rows " +
                        "declares ${bytesPerRow.toLong() * rows.toLong()}"
                }
            }
        }
    }
}

/**
 * The Metal shading language source, compiled at runtime through the Metal API (a fixed
 * decision: no .metallib toolchain enters the build).
 *
 * The colour math is DELIBERATELY the same arithmetic as SoftwareConverter's Coefficients, in
 * the same 0..255 working space, so the GPU and CPU paths can be compared pixel for pixel by the
 * colour instrument. Mode selects the plane layout; the matrix and ranges arrive as uniforms.
 */
internal const val METAL_SHADER_SOURCE: String = """
#include <metal_stdlib>
using namespace metal;

struct VertexOut {
    float4 position [[position]];
    float2 texcoord;
};

struct QuadUniforms {
    float2 scale;      // NDC half-extent of the quad
    float2 texRotate0; // texcoord basis row 0 (rotation)
    float2 texRotate1; // texcoord basis row 1
    float2 offset;     // NDC centre of the quad
    float2 texShift;   // moves the read onto the part a crop leaves; zero for the whole texture
};

struct ColorUniforms {
    float lumaOffset;   // 0..255 space
    float lumaScale;
    float chromaScale;
    // All six chroma terms. Four sufficed while every matrix was a YCbCr one; YCgCo has red and
    // blue both reading both chroma channels, which four constants cannot express.
    float rCb;
    float rCr;
    float gCb;
    float gCr;
    float bCb;
    float bCr;
    // The luma column and the value that stands for zero on the second and third planes. Every
    // YCbCr matrix has 1, 1, 1 and 128 here. Identity, whose planes hold G, B and R, does not.
    float rY;
    float gY;
    float bY;
    float chromaZero;   // 0..255 space
    // Where the chroma sample sits relative to the luma one, in NORMALIZED texture coordinates,
    // worked out from the declared siting and the format's own subsampling. Zero on any axis that
    // is not subsampled, which is what makes 4:4:4 correct.
    float chromaOffsetX;
    float chromaOffsetY;
    float sampleScale;  // brings a 10-bit payload to the 8-bit scale once multiplied by 255
    int   mode;         // 0 = three planes, 1 = biplanar, 2 = packed rgba
};

struct AdjustUniforms {
    float m[9];         // row-major 3x3 over unit-domain RGB: the engine's one colour-matrix law
    float offset[3];    // unit-domain translation per channel
    int   enabled;      // 0 skips the multiply entirely, keeping identity bit-exact for the instrument
    float gammaExponent;// one over the gamma control, the power each channel is raised to
    int   gammaEnabled; // 0 skips the power curve entirely, for the same reason as enabled
};

struct QualityUniforms {
    int   flags;          // bit 0 dither, bit 1 deband, bit 2 bicubic, bit 3 linear light, bit 4 extended
                          // range: the target holds linear light, 1.0 at standard white. 0 is the plain write.
    float ditherScale;    // one output step, so the pattern is exactly +/- half a step
    float debandThreshold;// how flat a neighbourhood must be to count as a band, in 0..1
    float debandRange;    // ring radius at the first iteration, in source pixels
    float debandGrain;    // grain added back after smoothing, in 0..1
    float frameSeed;      // varies the ring per frame so the grain does not sit still
    float lumaTexelX;     // one luma texel, for the ring and for chroma siting
    float lumaTexelY;
};

/* The view into a 360 degree picture (#586): SphericalLens for each pixel of the target. A scale of
 * 0 draws the picture flat through the quad, as before. */
struct SphereUniforms {
    float4 lens;    // the view's centre x and y in target pixels, the lens scale, 1 when the picture wraps
    float4 turn0;   // the lens rotation, row by row
    float4 turn1;
    float4 turn2;
    float4 bounds;  // the picture's left, top, width and height as shares of the whole sphere
    float4 source;  // the part of the texture the picture is: left, top, width and height as shares
};

struct ToneUniforms {
    int   mode;         // 0 off (bit-exact SDR path), 1 PQ, 2 HLG, 3 standard range BT.2020 to BT.709,
                        // 4 keep the PQ signal, 5 keep the HLG signal (#733)
    float srcPeak;      // source peak in nits; the EETF's source anchor. Modes 4 and 5: the dim factor
    int   gamut2020;    // 1 converts BT.2020 primaries to BT.709 in linear light
    float dstPeak;      // the brightest the output shows, in nits: 203 for SDR, 203 times the headroom beyond
};

/* An 8x8 ordered Bayer matrix, the classic recursive construction, as values in 0..63.
 *
 * Ordered rather than blue noise because it needs no texture and no upload: this is the last
 * instruction before an 8-bit write, and the whole point is that it costs nothing. The pattern is
 * centred below (value + 0.5) / 64 - 0.5, so it adds and subtracts equally and cannot shift the
 * average brightness of a flat area, which a naive 0..1 pattern would. */
constant float KP_BAYER8[64] = {
     0.0, 32.0,  8.0, 40.0,  2.0, 34.0, 10.0, 42.0,
    48.0, 16.0, 56.0, 24.0, 50.0, 18.0, 58.0, 26.0,
    12.0, 44.0,  4.0, 36.0, 14.0, 46.0,  6.0, 38.0,
    60.0, 28.0, 52.0, 20.0, 62.0, 30.0, 54.0, 22.0,
     3.0, 35.0, 11.0, 43.0,  1.0, 33.0,  9.0, 41.0,
    51.0, 19.0, 59.0, 27.0, 49.0, 17.0, 57.0, 25.0,
    15.0, 47.0,  7.0, 39.0, 13.0, 45.0,  5.0, 37.0,
    63.0, 31.0, 55.0, 23.0, 61.0, 29.0, 53.0, 21.0
};

/* Half an output step of ordered noise, keyed on the pixel's own position on the target.
 *
 * Applied to every channel with the SAME offset on purpose: an independent offset per channel
 * dithers chroma as well as luma and shows up as coloured speckle on grey ramps, which is worse
 * than the banding it removes. */
static inline float3 kp_dither(float3 rgb, float2 position, float step) {
    uint x = uint(position.x) & 7u;
    uint y = uint(position.y) & 7u;
    float pattern = (KP_BAYER8[y * 8u + x] + 0.5) / 64.0 - 0.5;
    return rgb + pattern * step;
}

/* A cheap hash to a 0..1 value, from the fragment's own position and the frame seed.
 *
 * Deterministic per pixel per frame, which is what the ring and the grain both need: a static
 * pattern would show as a fixed texture on flat areas, and a truly random one would shimmer. */
static inline float kp_hash(float2 p, float seed) {
    float3 v = float3(p.x, p.y, seed);
    return fract(sin(dot(v, float3(12.9898, 78.233, 37.719))) * 43758.5453);
}

/* Where a plane may be read (#1440): the centres of the outermost texels that the picture's crop
 * leaves, as left, top, right and bottom shares. A read between the last shown row and the first
 * hidden one mixes both, which showed as a tinted line at the edge of an enlarged picture. visible is
 * the crop's own edges, or all zero with no crop, and then nothing is bounded. */
static inline float4 kp_inside(float4 visible, texture2d<float> plane) {
    if (visible.z <= visible.x || visible.w <= visible.y) return float4(-8.0, -8.0, 8.0, 8.0);
    float2 margin = 0.5 / float2(plane.get_width(), plane.get_height());
    float2 middle = (visible.xy + visible.zw) * 0.5;
    return float4(min(visible.xy + margin, middle), max(visible.zw - margin, middle));
}

static inline float2 kp_keep(float2 coord, float4 inside) {
    return clamp(coord, inside.xy, inside.zw);
}

/* One debanding iteration on a single plane, mpv's shape.
 *
 * Four taps on a ring around the texel. If all four agree with the centre to within the threshold,
 * the neighbourhood is FLAT, which for real content means a band rather than an edge, and the
 * average of the ring is a better estimate of the true value than the quantised centre. If any tap
 * disagrees, this is an edge and the centre is kept untouched, which is what stops debanding from
 * smearing detail.
 *
 * The ring is rotated by a per-pixel hash so the four taps do not all sample the same direction,
 * which would leave a directional artefact on gradients. */
static inline float kp_deband_plane(
    texture2d<float> plane,
    sampler s,
    float2 coord,
    float2 texel,
    float radius,
    float threshold,
    float2 position,
    float seed,
    float4 inside
) {
    float centre = plane.sample(s, kp_keep(coord, inside)).r;
    float angle = kp_hash(position, seed) * 6.2831853;
    float2 dir = float2(cos(angle), sin(angle)) * texel * radius;
    float2 perp = float2(-dir.y, dir.x);

    float a = plane.sample(s, kp_keep(coord + dir, inside)).r;
    float b = plane.sample(s, kp_keep(coord - dir, inside)).r;
    float c = plane.sample(s, kp_keep(coord + perp, inside)).r;
    float d = plane.sample(s, kp_keep(coord - perp, inside)).r;
    float avg = (a + b + c + d) * 0.25;

    /* The test is the centre against the ring's AVERAGE, not against the worst single tap.
     *
     * That is libplacebo's shape and it is not a detail: real banding in 8-bit content is a ONE
     * STEP difference, and a worst-tap test rejects exactly that, because one step is already
     * larger than any sane threshold. Averaging first halves the difference a band presents while
     * leaving an edge's difference enormous, which is what lets one threshold separate them. */
    if (abs(centre - avg) >= threshold) {
        return centre;
    }
    return avg;
}

/* Catmull-Rom bicubic, sixteen taps.
 *
 * The obvious optimisation does NOT apply here, and the reason is worth keeping because it fails
 * silently. The well known "bicubic in four bilinear fetches" folds each PAIR of texels into one
 * fetch by placing the sample so the hardware's own linear weight comes out as the ratio of the two
 * cubic weights. That requires the pair's weights to be non-negative: the ratio has to land inside
 * the pair. Catmull-Rom has NEGATIVE lobes, so at small offsets the ratio exceeds one, the fetch
 * lands on the next texel pair instead, and the result collapses to something indistinguishable
 * from plain bilinear. It compiles, it runs, it costs four taps and it sharpens nothing. The trick
 * belongs to B-spline, which is non-negative and blurs by design.
 *
 * So the weights are applied to sixteen taps taken AT texel centres, where a linear sampler returns
 * the texel exactly. That is the honest cost of an interpolating kernel, and it is why this rung is
 * opt-in and measured rather than defaulted on. A nine-tap formulation exists and is the obvious
 * follow-up; it is not written here because it would land untested on the same day as this. */
static inline float kp_cubic_weight(float x) {
    /* Catmull-Rom, the standard a = -0.5 form, as a function of distance. */
    float ax = abs(x);
    if (ax < 1.0) {
        return 1.0 + ax * ax * (1.5 * ax - 2.5);
    }
    if (ax < 2.0) {
        return 2.0 + ax * (-4.0 + ax * (2.5 - 0.5 * ax));
    }
    return 0.0;
}

static inline float4 kp_bicubic(texture2d<float> plane, sampler s, float2 coord, float2 size, float4 inside) {
    float2 texel = 1.0 / size;
    float2 position = coord * size - 0.5;
    float2 base = floor(position);
    float2 f = position - base;

    float wx[4];
    float wy[4];
    for (int i = 0; i < 4; ++i) {
        wx[i] = kp_cubic_weight(float(i - 1) - f.x);
        wy[i] = kp_cubic_weight(float(i - 1) - f.y);
    }

    float4 total = float4(0.0);
    float weightSum = 0.0;
    for (int j = 0; j < 4; ++j) {
        for (int i = 0; i < 4; ++i) {
            float w = wx[i] * wy[j];
            float2 at = (base + float2(float(i - 1), float(j - 1)) + 0.5) * texel;
            total += plane.sample(s, kp_keep(at, inside)) * w;
            weightSum += w;
        }
    }
    /* The weights sum to one analytically; dividing keeps the edges honest, where clamping repeats
     * a texel and the sum is still one but the samples are not what the kernel assumed. */
    return total / max(weightSum, 1e-5);
}

/* The sRGB curve, both ways. Linear-light scaling decodes the picture to light with it before the
 * kernel and encodes it again after, so a scale averages light rather than code values. The
 * round trip at the picture's own size moves no level by more than one step. */
static inline float3 kp_to_light(float3 v) {
    v = clamp(v, 0.0, 1.0);
    return select(pow((v + 0.055) / 1.055, float3(2.4)), v / 12.92, v <= float3(0.04045));
}

static inline float3 kp_from_light(float3 light) {
    light = max(light, 0.0);
    return select(1.055 * pow(light, float3(1.0 / 2.4)) - 0.055, light * 12.92, light <= float3(0.0031308));
}

// SMPTE ST 2084 (PQ) constants.
constant float KP_PQ_M1 = 0.1593017578125;
constant float KP_PQ_M2 = 78.84375;
constant float KP_PQ_C1 = 0.8359375;
constant float KP_PQ_C2 = 18.8515625;
constant float KP_PQ_C3 = 18.6875;

// PQ electrical 0..1 -> linear luminance as a fraction of 10000 nits.
static inline float3 kp_pq_decode(float3 e) {
    float3 p = pow(max(e, 0.0), float3(1.0 / KP_PQ_M2));
    return pow(max(p - KP_PQ_C1, 0.0) / (KP_PQ_C2 - KP_PQ_C3 * p), float3(1.0 / KP_PQ_M1));
}

static inline float kp_pq_encode1(float y) {
    float p = pow(max(y, 0.0), KP_PQ_M1);
    return pow((KP_PQ_C1 + KP_PQ_C2 * p) / (1.0 + KP_PQ_C3 * p), KP_PQ_M2);
}

static inline float kp_pq_decode1(float e) {
    float p = pow(max(e, 0.0), 1.0 / KP_PQ_M2);
    return pow(max(p - KP_PQ_C1, 0.0) / (KP_PQ_C2 - KP_PQ_C3 * p), 1.0 / KP_PQ_M1);
}

/* Dolby Vision profile 5 composition (#459), the same steps as DolbyVisionReshaping.compose and
 * KiteFFmpeg's CPU composer. dv is DolbyVisionReshaping.packed; dv[0].w brings a sample to the
 * base layer's 0..1, and a pivot count of 0 means the picture is not Dolby Vision. */
static float kp_dv_reshape(constant float4 *dv, int comp, float3 s) {
    int count = int(dv[0][comp]);
    int base = 8 + comp * 67;
    float x = s[comp];
    int i = 0;
    for (int k = 1; k < count - 1; k++) {
        if (x >= dv[base + k / 4][k % 4]) i = k;
    }
    int at = base + 3 + i * 8;
    float4 head = dv[at];
    float r;
    if (head.x < 0.5) {
        float4 c = dv[at + 1];
        r = (c.z * x + c.y) * x + c.x;
    } else {
        float t[7] = { s.x, s.y, s.z, s.x * s.y, s.x * s.z, s.y * s.z, s.x * s.y * s.z };
        float p[7] = { t[0], t[1], t[2], t[3], t[4], t[5], t[6] };
        r = head.z;
        int order = int(head.y);
        for (int o = 0; o < order; o++) {
            for (int k = 0; k < 7; k++) {
                int n = o * 7 + k;
                r += dv[at + 2 + n / 4][n % 4] * p[k];
            }
            for (int k = 0; k < 7; k++) p[k] *= t[k];
        }
    }
    int last = count - 1;
    return clamp(r, dv[base].x, dv[base + last / 4][last % 4]);
}

static float3 kp_dv_compose(constant float4 *dv, float3 s) {
    s = clamp(s, 0.0, 1.0);
    float3 ipt = float3(kp_dv_reshape(dv, 0, s), kp_dv_reshape(dv, 1, s), kp_dv_reshape(dv, 2, s)) - dv[1].xyz;
    float3 lms = float3(dot(dv[2].xyz, ipt), dot(dv[3].xyz, ipt), dot(dv[4].xyz, ipt));
    lms = kp_pq_decode(clamp(lms, 0.0, 1.0));
    float3 rgb = float3(dot(dv[5].xyz, lms), dot(dv[6].xyz, lms), dot(dv[7].xyz, lms));
    rgb = clamp(rgb, 0.0, 1.0);
    return float3(kp_pq_encode1(rgb.x), kp_pq_encode1(rgb.y), kp_pq_encode1(rgb.z));
}

// BT.2390 EETF: maps one luminance in nits from [0, srcPeak] into [0, dstPeak], working in
// normalized PQ space. dstPeak is 203 nits (SDR reference white per BT.2408) for SDR output and
// the display's headroom times that for extended range. This is the same operator mpv defaults to;
// below the knee luminance passes through unchanged, above it a Hermite spline rolls off, and a
// source no brighter than the destination passes through whole.
static float kp_eetf_nits(float nits, float srcPeak, float dstPeak) {
    float srcPq = kp_pq_encode1(srcPeak / 10000.0);
    float dstPq = kp_pq_encode1(dstPeak / 10000.0);
    float e1 = clamp(kp_pq_encode1(nits / 10000.0) / srcPq, 0.0, 1.0);
    float maxLum = dstPq / srcPq;
    float ks = 1.5 * maxLum - 0.5;
    float e2 = e1;
    if (e1 > ks) {
        float t = (e1 - ks) / (1.0 - ks);
        float t2 = t * t;
        float t3 = t2 * t;
        e2 = (2.0 * t3 - 3.0 * t2 + 1.0) * ks
           + (t3 - 2.0 * t2 + t) * (1.0 - ks)
           + (-2.0 * t3 + 3.0 * t2) * maxLum;
    }
    return kp_pq_decode1(e2 * srcPq) * 10000.0;
}

// HLG, both ways, per channel: signal to scene light in 0..1 and back.
static inline float3 kp_hlg_to_scene(float3 e) {
    e = max(e, 0.0);
    float3 lo = e * e * (1.0 / 3.0);
    float3 hi = (exp((e - 0.55991073) / 0.17883277) + 0.28466892) * (1.0 / 12.0);
    return select(hi, lo, e <= float3(0.5));
}

static inline float3 kp_hlg_from_scene(float3 scene) {
    scene = max(scene, 0.0);
    float3 lo = sqrt(3.0 * scene);
    float3 hi = 0.17883277 * log(max(12.0 * scene - 0.28466892, 1e-6)) + 0.55991073;
    return select(hi, lo, scene <= float3(1.0 / 12.0));
}

static inline float3 kp_pq_encode(float3 y) {
    return float3(kp_pq_encode1(y.x), kp_pq_encode1(y.y), kp_pq_encode1(y.z));
}

// BT.709 -> BT.2020 primaries in linear light.
static inline float3 kp_bt709_to_2020(float3 light) {
    const float3x3 to2020 = float3x3(
        float3(0.6274, 0.0691, 0.0164),
        float3(0.3293, 0.9195, 0.0880),
        float3(0.0433, 0.0114, 0.8956));
    return to2020 * light;
}

// The HDR signal kept as it is, dimmed in light by factor (#733): PQ scales display light, and HLG
// scales scene light by the factor's 1/1.2 power, so its display light, under the 1.2 system gamma
// of a 1000 nit display, scales by the factor.
static inline float3 kp_dim_signal(float3 rgb, int mode, float factor) {
    if (factor >= 1.0) return rgb;
    if (mode == 4) return kp_pq_encode(kp_pq_decode(rgb) * factor);
    return kp_hlg_from_scene(kp_hlg_to_scene(rgb) * pow(factor, 1.0 / 1.2));
}

// BT.2020 -> BT.709 primaries in linear light (columns of the standard matrix).
static inline float3 kp_bt2020_to_709(float3 light) {
    const float3x3 to709 = float3x3(
        float3(1.6605, -0.1246, -0.0182),
        float3(-0.5876, 1.1329, -0.1006),
        float3(-0.0728, -0.0083, 1.1187));
    return to709 * light;
}

// Applies the HDR law to one gamma-domain RGB sample. Returns SDR gamma 2.2 RGB, or with linearOut
// linear light in BT.709 primaries with 1.0 at reference white, where a colour outside BT.709 stays
// as a negative component and a highlight goes above 1.0 up to the destination peak.
static float3 kp_tone_map(float3 rgb, constant ToneUniforms &tone, bool linearOut) {
    float3 nits;
    if (tone.mode == 1) {
        nits = kp_pq_decode(rgb) * 10000.0;
    } else {
        // HLG inverse OETF to scene light, then the BT.2100 OOTF at Lw = 1000 nits.
        float3 e = max(rgb, 0.0);
        float3 lo = e * e * (1.0 / 3.0);
        float3 hi = (exp((e - 0.55991073) / 0.17883277) + 0.28466892) * (1.0 / 12.0);
        float3 scene = select(hi, lo, e <= float3(0.5));
        float ys = dot(scene, float3(0.2627, 0.6780, 0.0593));
        nits = scene * pow(max(ys, 1e-6), 0.2) * 1000.0;
    }
    if (tone.gamut2020 != 0) {
        nits = kp_bt2020_to_709(nits);
        if (!linearOut) nits = max(nits, 0.0);
    }
    float luma = dot(max(nits, 0.0), float3(0.2126, 0.7152, 0.0722));
    float mapped = kp_eetf_nits(luma, tone.srcPeak, tone.dstPeak);
    float ratio = luma > 1e-4 ? mapped / luma : 1.0;
    float3 light = nits * ratio * (1.0 / 203.0);
    if (linearOut) return light;
    float3 sdr = clamp(light, 0.0, 1.0);
    return pow(sdr, float3(1.0 / 2.2));
}

/* Light on an extended-range target as a gamma 2.2 signal, with values above 1.0 and below 0.0 kept. */
static float3 kp_encode_wide(float3 light) {
    return sign(light) * pow(abs(light), float3(1.0 / 2.2));
}

vertex VertexOut kp_vertex(uint id [[vertex_id]], constant QuadUniforms &quad [[buffer(0)]]) {
    // One triangle strip: (-1,-1) (1,-1) (-1,1) (1,1), texcoords with y down.
    float2 corners[4] = { float2(-1.0, -1.0), float2(1.0, -1.0), float2(-1.0, 1.0), float2(1.0, 1.0) };
    float2 texbase[4] = { float2(0.0, 1.0), float2(1.0, 1.0), float2(0.0, 0.0), float2(1.0, 0.0) };
    VertexOut out;
    out.position = float4(corners[id] * quad.scale + quad.offset, 0.0, 1.0);
    float2 centered = texbase[id] - float2(0.5, 0.5);
    out.texcoord = float2(
        dot(centered, quad.texRotate0),
        dot(centered, quad.texRotate1)
    ) + float2(0.5, 0.5) + quad.texShift;
    return out;
}

fragment float4 kp_picture(
    VertexOut in [[stage_in]],
    texture2d<float> planeA [[texture(0)]],
    texture2d<float> planeB [[texture(1)]],
    texture2d<float> planeC [[texture(2)]],
    constant ColorUniforms &c [[buffer(0)]],
    constant AdjustUniforms &adj [[buffer(1)]],
    constant ToneUniforms &tone [[buffer(2)]],
    constant QualityUniforms &q [[buffer(3)]],
    constant SphereUniforms &sphere [[buffer(4)]],
    constant float4 *dv [[buffer(5)]],
    constant float4 &visible [[buffer(6)]]
) {
    constexpr sampler s(mag_filter::linear, min_filter::linear, address::clamp_to_edge);
    float2 texcoord = in.texcoord;
    if (sphere.lens.z > 0.0) {
        /* The fragment's position is its pixel's centre, counted down from the top of the target,
         * which is where SphericalLens reads x + 0.5. */
        float2 coord = in.position.xy;
        float3 ray = float3(sphere.lens.z * (coord.x - sphere.lens.x), sphere.lens.z * (sphere.lens.y - coord.y), -1.0);
        float3 d = float3(dot(sphere.turn0.xyz, ray), dot(sphere.turn1.xyz, ray), dot(sphere.turn2.xyz, ray));
        float across = 0.5 + atan2(d.x, -d.z) * 0.15915494309;
        float down = 0.5 - atan2(d.y, length(d.xz)) * 0.31830988618;
        if (sphere.lens.w > 0.5) across = fract(across);
        float u = (across - sphere.bounds.x) / sphere.bounds.z;
        float v = (down - sphere.bounds.y) / sphere.bounds.w;
        if (u < 0.0 || u > 1.0 || v < 0.0 || v > 1.0) return float4(0.0, 0.0, 0.0, 1.0);
        texcoord = sphere.source.xy + float2(u, v) * sphere.source.zw;
    }
    float4 insideA = kp_inside(visible, planeA);
    float3 rgb;
    if (c.mode == 2) {
        rgb = ((q.flags & 4) != 0 && q.lumaTexelX > 0.0)
            ? kp_bicubic(planeA, s, texcoord, float2(1.0 / q.lumaTexelX, 1.0 / q.lumaTexelY), insideA).rgb
            : planeA.sample(s, kp_keep(texcoord, insideA)).rgb;
    } else {
        float rawY;
        float rawCb;
        float rawCr;
        /* The chroma texture is half size, so its texel centres sit between luma columns. Where
         * the chroma sample actually belongs is the container's business, and it says so: this
         * offset comes from the declared siting and the format's own subsampling, so 4:4:4 moves
         * nothing and centre-sited content moves nothing horizontally. It is geometry, not an
         * image effect, so it is applied on every frame rather than riding the debanding flag. */
        float2 chromaCoord = kp_keep(texcoord + float2(c.chromaOffsetX, c.chromaOffsetY), kp_inside(visible, planeB));
        bool deband = (q.flags & 2) != 0;
        bool bicubic = (q.flags & 4) != 0 && q.lumaTexelX > 0.0;
        /* The luma sample, by whichever rule is in force. Debanding and the kernel both asked for
         * take the two linear-light passes, so here they meet only in the 360 degree view, which
         * has no picture-sized pass, and debanding wins there. Chroma keeps the sampler's bilinear
         * either way, as mpv does: chroma is half resolution and a kernel on it buys little. */
        if (deband) {
            rawY = kp_deband_plane(planeA, s, texcoord, float2(q.lumaTexelX, q.lumaTexelY),
                                   q.debandRange, q.debandThreshold, in.position.xy, q.frameSeed, insideA);
        } else if (bicubic) {
            rawY = kp_bicubic(planeA, s, texcoord, float2(1.0 / q.lumaTexelX, 1.0 / q.lumaTexelY), insideA).r;
        } else {
            rawY = planeA.sample(s, kp_keep(texcoord, insideA)).r;
        }
        if (c.mode == 1) {
            float2 uv = planeB.sample(s, chromaCoord).rg;
            rawCb = uv.x;
            rawCr = uv.y;
        } else {
            rawCb = planeB.sample(s, chromaCoord).r;
            rawCr = planeC.sample(s, chromaCoord).r;
        }
        /* Grain goes back on the LUMA only, after smoothing. Chroma is left alone on purpose:
         * grain in chroma reads as coloured noise, and the banding a viewer sees is a luma
         * phenomenon almost every time. */
        if (deband && q.debandGrain > 0.0) {
            rawY += (kp_hash(in.position.xy + 17.0, q.frameSeed) - 0.5) * q.debandGrain;
        }
        if (dv[0].x > 0.5) {
            // The planes hold I, P and T: composed here into the HDR10 signal the tone map reads.
            rgb = kp_dv_compose(dv, float3(rawY, rawCb, rawCr) * dv[0].w);
        } else {
            float y = (rawY * c.sampleScale * 255.0 - c.lumaOffset) * c.lumaScale;
            float cb = (rawCb * c.sampleScale * 255.0 - c.chromaZero) * c.chromaScale;
            float cr = (rawCr * c.sampleScale * 255.0 - c.chromaZero) * c.chromaScale;
            float r = c.rY * y + c.rCb * cb + c.rCr * cr;
            float g = c.gY * y + c.gCb * cb + c.gCr * cr;
            float b = c.bY * y + c.bCb * cb + c.bCr * cr;
            rgb = clamp(float3(r, g, b) / 255.0, 0.0, 1.0);
        }
    }
    /* Extended range: the target holds linear light, so the tone map stops at light and an SDR
     * picture is decoded to it. Highlights above 1.0 and colours outside BT.709 survive every step
     * below, and only black is a floor. */
    bool extended = (q.flags & 16) != 0;
    if (tone.mode == 4 || tone.mode == 5) {
        rgb = kp_dim_signal(rgb, tone.mode, tone.srcPeak);
    } else if (tone.mode == 3) {
        /* Standard range BT.2020 on a layer the system does not colour match (#732): only the
         * primaries change. The same curve decodes and encodes, so a grey keeps its value. */
        float3 light = kp_bt2020_to_709(kp_to_light(rgb));
        rgb = extended ? max(light, 0.0) : kp_from_light(clamp(light, 0.0, 1.0));
    } else if (tone.mode != 0) {
        rgb = kp_tone_map(rgb, tone, extended);
    } else if (extended) {
        rgb = kp_to_light(rgb);
    }
    if (adj.enabled != 0) {
        /* The controls and the flash guard work on encoded values. In light, a contrast about 0.5
         * turned about 73 percent of the signal, and a third of the picture went black (#1504). The
         * power takes values above 1.0 as they are, and keeps the sign of colours outside BT.709. */
        float3 p = extended ? kp_encode_wide(rgb) : rgb;
        float3 adjusted = float3(
            adj.m[0] * p.x + adj.m[1] * p.y + adj.m[2] * p.z + adj.offset[0],
            adj.m[3] * p.x + adj.m[4] * p.y + adj.m[5] * p.z + adj.offset[1],
            adj.m[6] * p.x + adj.m[7] * p.y + adj.m[8] * p.z + adj.offset[2]
        );
        rgb = extended ? max(adjusted, 0.0) : clamp(adjusted, 0.0, 1.0);
        if (extended && adj.gammaEnabled == 0) rgb = pow(rgb, float3(2.2));
    } else if (extended && adj.gammaEnabled != 0) {
        rgb = max(kp_encode_wide(rgb), 0.0);
    }
    /* The gamma curve, on the matrix's output and only when asked, so a gamma of 1 writes the
     * same bits as before. The floor at zero is for the kernel, whose ringing can dip below
     * black, where the power is undefined. */
    if (adj.gammaEnabled != 0) {
        rgb = pow(max(rgb, 0.0), float3(extended ? adj.gammaExponent * 2.2 : adj.gammaExponent));
    }
    /* Linear light: this is the first of two passes. The picture goes into a half-float texture
     * at its own size, as light, and kp_light_scale scales it and dithers it. The composer clears
     * the dither and kernel bits for this pass, so neither runs twice. */
    if ((q.flags & 8) != 0) {
        return float4(extended ? rgb : kp_to_light(rgb), 1.0);
    }
    /* A half-float target has no eight bit steps to spread a value across. */
    if (extended) {
        return float4(rgb, 1.0);
    }
    /* Last, after every stage that could have produced an off-grid value: tone mapping, the eq
     * matrix and the YUV conversion all land between output steps, and this is the only place that
     * knows what a step is worth. Clamped again because the pattern can push a 0.0 or a 1.0 out of
     * range by half a step. */
    if ((q.flags & 1) != 0) {
        rgb = clamp(kp_dither(rgb, in.position.xy, q.ditherScale), 0.0, 1.0);
    }
    return float4(rgb, 1.0);
}

/* The second pass of linear-light scaling: the picture as light, at its own size, scaled onto the
 * target by the sampler's bilinear or by the Catmull-Rom kernel, then encoded and dithered. The
 * kernel's ringing can dip below black, which the encode floors at zero. A picture drawn under half
 * its size comes here at half of it with smaller levels, which the sampler reads instead (#1441). Debanding ran in the
 * first pass, so the kernel runs here whatever the deband bit, as the Android blit does (#845). */
fragment float4 kp_light_scale(
    VertexOut in [[stage_in]],
    texture2d<float> light [[texture(0)]],
    constant QualityUniforms &q [[buffer(3)]],
    constant float4 &visible [[buffer(6)]]
) {
    constexpr sampler s(mag_filter::linear, min_filter::linear, address::clamp_to_edge);
    constexpr sampler levels(mag_filter::linear, min_filter::linear, mip_filter::linear, address::clamp_to_edge);
    float4 inside = kp_inside(visible, light);
    float3 scaled = (q.flags & 4) != 0
        ? kp_bicubic(light, s, in.texcoord, float2(light.get_width(), light.get_height()), inside).rgb
        : light.sample(levels, kp_keep(in.texcoord, inside)).rgb;
    /* An extended-range target takes the light itself. */
    if ((q.flags & 16) != 0) {
        return float4(max(scaled, 0.0), 1.0);
    }
    float3 rgb = clamp(kp_from_light(scaled), 0.0, 1.0);
    if ((q.flags & 1) != 0) {
        rgb = clamp(kp_dither(rgb, in.position.xy, q.ditherScale), 0.0, 1.0);
    }
    return float4(rgb, 1.0);
}

/* An overlay image's premultiplied colour. A typeset image is one byte of coverage for each pixel in
 * one colour (#1378): its texture has only a red channel, and tint is that colour, premultiplied. For
 * an image with colours of its own, tinted is 0. */
struct OverlayTint {
    float4 tint;
    float4 tinted;
};

static float4 kp_overlay_color(texture2d<float> image, float2 at, constant OverlayTint &paint) {
    constexpr sampler s(mag_filter::linear, min_filter::linear, address::clamp_to_edge);
    float4 c = image.sample(s, at);
    return paint.tinted.x > 0.5 ? paint.tint * c.r : c;
}

fragment float4 kp_overlay(
    VertexOut in [[stage_in]],
    texture2d<float> image [[texture(0)]],
    constant OverlayTint &paint [[buffer(1)]]
) {
    return kp_overlay_color(image, in.texcoord, paint);
}

/* The overlay on an extended-range target. Its bitmaps hold premultiplied sRGB and the target holds
 * linear light with 1.0 at reference white, so the colour is decoded before the blend, and subtitle
 * white lands on the video's reference white. */
fragment float4 kp_overlay_linear(
    VertexOut in [[stage_in]],
    texture2d<float> image [[texture(0)]],
    constant OverlayTint &paint [[buffer(1)]]
) {
    float4 c = kp_overlay_color(image, in.texcoord, paint);
    if (c.a <= 0.0) {
        return float4(0.0);
    }
    return float4(kp_to_light(c.rgb / c.a) * c.a, c.a);
}

/* The overlay on a picture that keeps its HDR signal (#733). The bitmap's premultiplied sRGB goes
 * to light, to BT.2020 primaries and to BT.2408's reference white: 203 nits for PQ (mode 4), the
 * 75 % signal for HLG (mode 5), where 203 nits on a 1000 nit display is scene light 0.203 to the
 * 1/1.2 power. The blend then runs on the signal, so only the text's edge pixels differ from a
 * blend in light. */
fragment float4 kp_overlay_hdr(
    VertexOut in [[stage_in]],
    texture2d<float> image [[texture(0)]],
    constant int &mode [[buffer(0)]],
    constant OverlayTint &paint [[buffer(1)]]
) {
    float4 c = kp_overlay_color(image, in.texcoord, paint);
    if (c.a <= 0.0) {
        return float4(0.0);
    }
    float3 light = max(kp_bt709_to_2020(kp_to_light(c.rgb / c.a)), 0.0);
    float3 signal = mode == 4
        ? kp_pq_encode(light * (203.0 / 10000.0))
        : kp_hlg_from_scene(pow(light * 0.203, float3(1.0 / 1.2)));
    return float4(signal * c.a, c.a);
}

/* Smooth motion (#696): two finished pictures of the target's size, the shown one and the next,
 * mixed in linear light by the next one's weight in blend.x. The picture textures hold the target's
 * encoding, so a standard range pair is decoded with the sRGB curve, as linear-light scaling does,
 * and encoded again after the mix. blend.y is 1 for an extended-range target, whose texels are
 * light already. */
fragment float4 kp_mix(
    VertexOut in [[stage_in]],
    texture2d<float> shown [[texture(0)]],
    texture2d<float> next [[texture(1)]],
    constant float4 &blend [[buffer(4)]]
) {
    uint2 at = uint2(in.position.xy);
    float3 a = shown.read(at).rgb;
    float3 b = next.read(at).rgb;
    if (blend.y > 0.5) {
        return float4(max(mix(a, b, blend.x), 0.0), 1.0);
    }
    float3 light = mix(kp_to_light(a), kp_to_light(b), blend.x);
    return float4(clamp(kp_from_light(light), 0.0, 1.0), 1.0);
}
"""

/**
 * AdjustUniforms with both flags 0: the shader skips the multiply and the gamma curve, keeping
 * the unadjusted path bit-exact for the colour instrument. One shared array, because it never
 * changes.
 */
internal val DISABLED_ADJUST_UNIFORMS: FloatArray = FloatArray(15)

/** ToneUniforms with mode=0: the SDR path skips tone mapping entirely, bit-exact. */
internal val DISABLED_TONE_UNIFORMS: FloatArray = FloatArray(4)

/** ToneUniforms with mode=3: standard range BT.2020 primaries converted to BT.709, no tone map. */
internal val STANDARD_GAMUT_TONE_UNIFORMS: FloatArray = floatArrayOf(
    Float.fromBits(3), 0f, Float.fromBits(1), SDR_WHITE_NITS,
)

/**
 * QualityUniforms for [quality], targeting a write of [targetBits] bits per channel.
 *
 * The dither step is one output step, `1 / (2^bits - 1)`, because the pattern's job is to spread a
 * value across the two grid points it falls between. Reading it from the target rather than
 * assuming 8 keeps a future 10-bit surface honest for free.
 */
internal fun packQualityUniforms(
    quality: io.github.yuroyami.kiteplayer.RenderQuality,
    targetBits: Int = 8,
    sourceWidth: Int = 0,
    sourceHeight: Int = 0,
    frameSeed: Float = 0f,
): FloatArray {
    var flags = 0
    // Bit 4, extended range, belongs to the target rather than to the quality setting; the composer
    // sets it for a half-float extended-range target.
    if (quality.dither) flags = flags or 1
    // Debanding needs the source's texel size to walk a ring in it. Without a size there is no
    // ring, so the pass turns itself off rather than sampling a wrong neighbourhood.
    val sized = sourceWidth > 0 && sourceHeight > 0
    if (quality.deband && sized) flags = flags or 2
    if (quality.scaler == io.github.yuroyami.kiteplayer.VideoScaler.CatmullRom && sized) {
        flags = flags or 4
    }
    // Linear light takes its intermediate's size from the picture's own textures, so it needs no
    // source size here. Debanding with the kernel takes the same two passes: the first debands at
    // the source size, the second runs the kernel (#845).
    if (quality.linearLight || (flags and 6) == 6) flags = flags or 8
    val levels = (1 shl targetBits) - 1
    // The thresholds are mpv's units, 1/16384 of full scale, converted here rather than in the
    // shader so the constant is not written twice in two languages.
    //
    // The scale is what makes the pass work at all, and it is worth the sentence: banding in 8-bit
    // content is a ONE STEP difference, 1/255, which a ring average halves to about 1/510, or
    // 0.00196. A real edge presents tenths. So a usable threshold sits between those, and mpv's
    // default of 48 lands at 0.0029 on this scale, just above a half step. Divided by 65536
    // instead it lands at 0.00073, BELOW a half step, and every band is then classified as an edge
    // and left alone: the pass compiles, runs, costs its taps and does nothing at all.
    return floatArrayOf(
        Float.fromBits(flags),
        1f / levels,
        quality.debandThreshold / 16384f,
        quality.debandRange,
        quality.debandGrain / 16384f,
        frameSeed,
        if (sized) 1f / sourceWidth else 0f,
        if (sized) 1f / sourceHeight else 0f,
    )
}

/** QualityUniforms with every flag clear: the plain write, bit for bit. */
internal val DISABLED_QUALITY_UNIFORMS: FloatArray = packQualityUniforms(
    io.github.yuroyami.kiteplayer.RenderQuality.Off,
)

/**
 * Whether the shader will actually roll this colour off, as opposed to leaving it alone.
 *
 * The SAME question [packToneUniforms] answers by returning DISABLED, asked separately so the
 * renderer can publish `RendererEvent.ToneMapEngaged` for a frame it really did tone map and stay
 * quiet for an SDR one. Reading the uniforms back would work too and would be a decoding of bit
 * patterns; this is the rule itself.
 */
internal fun ColorSpaceInfo.willToneMap(): Boolean =
    transfer == io.github.yuroyami.kiteplayer.spi.ColorTransfer.Pq ||
        transfer == io.github.yuroyami.kiteplayer.spi.ColorTransfer.Hlg

/**
 * Packs the HDR-to-SDR law's uniforms from the frame's declared colour. SDR transfers return
 * the disabled block, which is what keeps every existing SDR pixel bit-exact.
 *
 * A PQ frame rolls off from [srcPeakNits], which the composer takes from
 * [io.github.yuroyami.kiteplayer.spi.toneMapPeakNits]: the scene's peak, held at the title's,
 * then the title's peak, then 1000 nits, the commonest PQ mastering level. HLG keeps its
 * nominal 1000 nits, because its system gamma decides its light.
 */
internal fun packToneUniforms(
    colorSpace: ColorSpaceInfo,
    dstPeakNits: Float = SDR_WHITE_NITS,
    /** The content's peak from its HDR metadata; null assumes the 1000 nits of a common PQ master. */
    srcPeakNits: Float? = null,
    /**
     * True converts standard range BT.2020 primaries to BT.709 in the shader (#732), for a layer
     * that the system shows as sRGB with no colour matching: iOS, where [tagsStandardRangeLayer]
     * is false. A tagged layer or pixel buffer leaves the conversion to the system.
     */
    convertsStandardGamut: Boolean = false,
): FloatArray {
    val bt2020 = colorSpace.primaries == io.github.yuroyami.kiteplayer.spi.ColorPrimaries.Bt2020
    val mode = when (colorSpace.transfer) {
        io.github.yuroyami.kiteplayer.spi.ColorTransfer.Pq -> 1
        io.github.yuroyami.kiteplayer.spi.ColorTransfer.Hlg -> 2
        else -> return if (convertsStandardGamut && bt2020) STANDARD_GAMUT_TONE_UNIFORMS else DISABLED_TONE_UNIFORMS
    }
    val gamut = if (bt2020) 1 else 0
    return floatArrayOf(
        Float.fromBits(mode),
        // HLG keeps its nominal 1000 nits: its system gamma, not a grade, decides its light.
        if (mode == 1) srcPeakNits ?: 1000f else 1000f,
        Float.fromBits(gamut),
        dstPeakNits,
    )
}

/**
 * ToneUniforms that keep a PQ or HLG picture's signal as it is, dimmed in light by [dim] (#733).
 * Null for a picture with no HDR transfer.
 */
internal fun packHdrSignalUniforms(colorSpace: ColorSpaceInfo, dim: Float = 1f): FloatArray? {
    val mode = when (colorSpace.transfer) {
        io.github.yuroyami.kiteplayer.spi.ColorTransfer.Pq -> 4
        io.github.yuroyami.kiteplayer.spi.ColorTransfer.Hlg -> 5
        else -> return null
    }
    return floatArrayOf(Float.fromBits(mode), dim.coerceIn(0f, 1f), 0f, SDR_WHITE_NITS)
}

/** Reference white in nits, BT.2408's graphics white: 1.0 on an extended-range target. */
internal const val SDR_WHITE_NITS: Float = 203f

/** The quality flag for an extended-range target, whose texels hold linear light. */
internal const val EXTENDED_RANGE_FLAG: Int = 16

/**
 * Packs the engine's one colour-matrix law and its gamma curve into the shader's AdjustUniforms
 * layout: nine row-major 3x3 coefficients, three unit-domain offsets, the matrix flag as int bits,
 * then the curve's exponent (one over gamma) and its own flag. The 4x5 matrix's alpha row and
 * column are dropped because the shader owns alpha as constant 1. Each step has its own flag, so
 * a neutral step is skipped even when the other one runs.
 */
internal fun packAdjustUniforms(adjustments: io.github.yuroyami.kiteplayer.VideoAdjustments): FloatArray {
    if (adjustments.isIdentity) return DISABLED_ADJUST_UNIFORMS
    val m = adjustments.toColorMatrix()
    val matrixNeutral = adjustments.copy(gamma = 1f).isIdentity
    return floatArrayOf(
        m[0], m[1], m[2], m[5], m[6], m[7], m[10], m[11], m[12],
        m[4], m[9], m[14],
        Float.fromBits(if (matrixNeutral) 0 else 1),
        1f / adjustments.gamma,
        Float.fromBits(if (adjustments.gamma != 1f) 1 else 0),
    )
}

/**
 * [uniforms] with the flash guard's [factor] folded in (#500): the colour matrix and its offsets
 * times the factor, or the factor alone when the picture controls are neutral. A factor of 1 gives
 * [uniforms] back, so a picture outside a flashing run is drawn exactly as before.
 *
 * The factor scales encoded values, and the shader applies the matrix to encoded values on every
 * target.
 */
internal fun dimAdjustUniforms(uniforms: FloatArray, factor: Float): FloatArray {
    if (factor >= 1f) return uniforms
    val k = factor
    val dimmed = uniforms.copyOf()
    if (uniforms[12].toRawBits() == 0) {
        for (i in 0 until 12) dimmed[i] = 0f
        dimmed[0] = k
        dimmed[4] = k
        dimmed[8] = k
        dimmed[12] = Float.fromBits(1)
    } else {
        for (i in 0 until 12) dimmed[i] *= k
    }
    return dimmed
}

/** The colour uniforms, mirrored from SoftwareConverter so both paths agree numerically. */
internal class MetalColorUniforms private constructor(
    val lumaOffset: Float,
    val lumaScale: Float,
    val chromaScale: Float,
    val rCb: Float,
    val rCr: Float,
    val gCb: Float,
    val gCr: Float,
    val bCb: Float,
    val bCr: Float,
    // Every YCbCr matrix adds all of luma to each colour and centres chroma on 128. Identity does
    // neither: its planes hold G, B and R, each one a colour with its own black level.
    val rY: Float = 1f,
    val gY: Float = 1f,
    val bY: Float = 1f,
    val chromaZero: Float = 128f,
) {
    // The order here IS the shader's struct layout. Adding a field in the wrong place reads a
    // neighbouring one and answers something plausible.
    fun packWith(
        sampleScale: Float,
        mode: Int,
        chromaOffsetX: Float = 0f,
        chromaOffsetY: Float = 0f,
    ): FloatArray = floatArrayOf(
        lumaOffset, lumaScale, chromaScale, rCb, rCr, gCb, gCr, bCb, bCr,
        rY, gY, bY, chromaZero,
        chromaOffsetX, chromaOffsetY, sampleScale,
        Float.fromBits(mode), // reinterpreted as int in the shader's layout
    )

    companion object {
        fun of(colorSpace: ColorSpaceInfo): MetalColorUniforms {
            val offset = if (colorSpace.fullRange) 0f else 16f
            val lumaScale = if (colorSpace.fullRange) 1f else 255f / 219f
            val chromaScale = if (colorSpace.fullRange) 1f else 255f / 224f
            return when (colorSpace.matrix) {
                ColorMatrix.Bt601, ColorMatrix.Bt470bg, ColorMatrix.Smpte170m -> MetalColorUniforms(
                    offset, lumaScale, chromaScale,
                    rCb = 0f, rCr = 1.402f, gCb = -0.344136f, gCr = -0.714136f, bCb = 1.772f, bCr = 0f,
                )
                ColorMatrix.Smpte240m -> MetalColorUniforms(
                    offset, lumaScale, chromaScale,
                    rCb = 0f, rCr = 1.576f, gCb = -0.2266f, gCr = -0.4769f, bCb = 1.826f, bCr = 0f,
                )
                ColorMatrix.Bt2020Ncl, ColorMatrix.Bt2020Cl -> MetalColorUniforms(
                    offset, lumaScale, chromaScale,
                    rCb = 0f, rCr = 1.4746f, gCb = -0.164553f, gCr = -0.571353f, bCb = 1.8814f, bCr = 0f,
                )
                // R = Y - Cg + Co, G = Y + Cg, B = Y - Cg - Co, with Cg in the Cb slot and Co in
                // the Cr slot. Only expressible now that red and blue may read both.
                ColorMatrix.YCgCo -> MetalColorUniforms(
                    offset, lumaScale, chromaScale,
                    rCb = -1f, rCr = 1f, gCb = 1f, gCr = 0f, bCb = -1f, bCr = -1f,
                )
                // The planes are G, B and R, in the slots Y, Cb and Cr use. No matrix, only a plane
                // reorder, and studio range scales all three the way it scales luma.
                ColorMatrix.Identity -> MetalColorUniforms(
                    offset, lumaScale, chromaScale = lumaScale,
                    rCb = 0f, rCr = 1f, gCb = 0f, gCr = 0f, bCb = 1f, bCr = 0f,
                    rY = 0f, gY = 1f, bY = 0f, chromaZero = offset,
                )
                // ITU-T H.273, MatrixCoefficients 4: KR 0.30 and KB 0.11, close to BT.601.
                ColorMatrix.Fcc -> MetalColorUniforms(
                    offset, lumaScale, chromaScale,
                    rCb = 0f, rCr = 1.4f, gCb = -0.331864f, gCr = -0.711864f, bCb = 1.78f, bCr = 0f,
                )
                // Listed rather than caught by an else, so a new entry in the enum is a compile
                // error here instead of silently becoming BT.709. ICtCp is NOT this transform: its
                // inverse needs the PQ curve between two matrices, so it is approximated here and the
                // source warns once.
                ColorMatrix.Bt709, ColorMatrix.Unspecified, ColorMatrix.ICtCp,
                -> MetalColorUniforms(
                    offset, lumaScale, chromaScale,
                    rCb = 0f, rCr = 1.5748f, gCb = -0.187324f, gCr = -0.468124f, bCb = 1.8556f, bCr = 0f,
                )
            }
        }
    }
}

/**
 * The compiled shader library and both pipeline states, shared per device and target format.
 *
 * These are immutable and owned by the Metal device, so one set serves every composer on it. They
 * are never released: a device outlives every renderer built on it, and the old per-composer
 * compile is what this replaces.
 */
internal class MetalPipelines private constructor(
    val picture: MTLRenderPipelineStateProtocol,
    val overlay: MTLRenderPipelineStateProtocol,
    /** The picture into a half-float texture of light, the first pass of linear-light scaling. */
    val lightPicture: MTLRenderPipelineStateProtocol,
    /** The second pass: that texture scaled onto the target. */
    val lightScale: MTLRenderPipelineStateProtocol,
    /** The overlay for an extended-range target, which decodes the bitmap's sRGB to light. */
    val overlayLinear: MTLRenderPipelineStateProtocol,
    /** The picture into the flash guard's small eight bit copy, whatever the target's format. */
    val measure: MTLRenderPipelineStateProtocol,
    private val device: MTLDeviceProtocol,
    private val library: MTLLibraryProtocol,
    private val targetFormat: ULong,
) {
    private val upscales = mutableMapOf<Anime4kNetwork, MetalUpscalePipelines>()

    /** The overlay on a picture that keeps its HDR signal (#733). Made at its first use. */
    val overlayHdr: MTLRenderPipelineStateProtocol by lazy {
        device.makePipeline(library, "kp_overlay_hdr", targetFormat, blended = true)
    }

    /** Two finished pictures mixed in linear light, for smooth motion (#696). Made at its first use. */
    val mix: MTLRenderPipelineStateProtocol by lazy { device.makePipeline(library, "kp_mix", targetFormat, blended = false) }

    /**
     * The animation upscaler's passes for [network], compiled the first time a picture needs them.
     * They are a library of their own beside the renderer's, because compiling both networks with
     * it doubled the time every renderer waits for its library, from 170 to 350 ms on an Apple M2.
     * Throws when Metal refuses one.
     */
    fun upscale(network: Anime4kNetwork): MetalUpscalePipelines =
        kotlinx.atomicfu.locks.synchronized(lock) {
            upscales.getOrPut(network) {
                val passes = device.compileKitePlayerLibrary(Anime4kMsl.source(network))
                fun pass(name: String) = device.makePipeline(
                    library, name, MTLPixelFormatRGBA16Float, blended = false, fragmentLibrary = passes,
                )
                MetalUpscalePipelines(
                    network,
                    convolutions = network.layers.indices.map { pass(Anime4kMsl.convolutionName(network, it)) },
                    doubling = pass(Anime4kMsl.DEPTH_TO_SPACE_NAME),
                )
            }
        }

    companion object {
        private val lock = kotlinx.atomicfu.locks.SynchronizedObject()
        private val cache = mutableMapOf<Pair<ULong, ULong>, MetalPipelines>()

        fun of(device: MTLDeviceProtocol, targetFormat: ULong): MetalPipelines =
            kotlinx.atomicfu.locks.synchronized(lock) {
                cache.getOrPut(device.registryID to targetFormat) {
                    val library = device.compileKitePlayerLibrary()
                    val picture = device.makePicturePipeline(library, targetFormat)
                    MetalPipelines(
                        picture = picture,
                        overlay = device.makeOverlayPipeline(library, targetFormat),
                        lightPicture = device.makePicturePipeline(library, MTLPixelFormatRGBA16Float),
                        lightScale = device.makeLightScalePipeline(library, targetFormat),
                        overlayLinear = device.makePipeline(library, "kp_overlay_linear", targetFormat, blended = true),
                        measure = if (targetFormat == MTLPixelFormatBGRA8Unorm) picture
                            else device.makePicturePipeline(library, MTLPixelFormatBGRA8Unorm),
                        targetFormat = targetFormat,
                        device = device,
                        library = library,
                    )
                }
            }
    }
}

/** Compiles [source] and reports the compiler's own words when it refuses. */
internal fun MTLDeviceProtocol.compileKitePlayerLibrary(
    source: String = METAL_SHADER_SOURCE,
): MTLLibraryProtocol = memScoped {
    val error = alloc<ObjCObjectVar<NSError?>>()
    val library = newLibraryWithSource(source, options = null, error = error.ptr)
    checkNotNull(library) {
        "Metal shader compilation failed: ${error.value?.localizedDescription ?: "no diagnostic"}"
    }
}

internal fun MTLDeviceProtocol.makePicturePipeline(
    library: MTLLibraryProtocol,
    targetFormat: ULong,
): MTLRenderPipelineStateProtocol = makePipeline(library, "kp_picture", targetFormat, blended = false)

internal fun MTLDeviceProtocol.makeLightScalePipeline(
    library: MTLLibraryProtocol,
    targetFormat: ULong,
): MTLRenderPipelineStateProtocol = makePipeline(library, "kp_light_scale", targetFormat, blended = false)

internal fun MTLDeviceProtocol.makeOverlayPipeline(
    library: MTLLibraryProtocol,
    targetFormat: ULong,
): MTLRenderPipelineStateProtocol = makePipeline(library, "kp_overlay", targetFormat, blended = true)

internal fun MTLDeviceProtocol.makePipeline(
    library: MTLLibraryProtocol,
    fragment: String,
    targetFormat: ULong,
    blended: Boolean,
    /** Where [fragment] lives, when that is not the library `kp_vertex` comes from. */
    fragmentLibrary: MTLLibraryProtocol = library,
): MTLRenderPipelineStateProtocol = memScoped {
    val descriptor = MTLRenderPipelineDescriptor()
    descriptor.vertexFunction = library.newFunctionWithName("kp_vertex")
    descriptor.fragmentFunction = fragmentLibrary.newFunctionWithName(fragment)
    val attachment = descriptor.colorAttachments.objectAtIndexedSubscript(0u)
    attachment.pixelFormat = targetFormat
    if (blended) {
        attachment.blendingEnabled = true
        // Overlay pixels arrive PREMULTIPLIED (the RgbaBitmap contract, unified 2026-08-17),
        // so the source RGB factor is One: multiplying by source alpha again darkened every
        // antialiased edge and translucent cue, which is the Metal half of the alpha contract.
        attachment.sourceRGBBlendFactor = MTLBlendFactorOne
        attachment.destinationRGBBlendFactor = MTLBlendFactorOneMinusSourceAlpha
        attachment.sourceAlphaBlendFactor = MTLBlendFactorOne
        attachment.destinationAlphaBlendFactor = MTLBlendFactorOneMinusSourceAlpha
    }
    val error = alloc<ObjCObjectVar<NSError?>>()
    val state = newRenderPipelineStateWithDescriptor(descriptor, error = error.ptr)
    checkNotNull(state) {
        "Metal pipeline '$fragment' failed: ${error.value?.localizedDescription ?: "no diagnostic"}"
    }
}

/** A plain shader-readable texture holding one uploaded plane. */
internal fun MTLDeviceProtocol.makePlaneTexture(
    format: ULong,
    width: Int,
    height: Int,
): MTLTextureProtocol {
    val descriptor = MTLTextureDescriptor.texture2DDescriptorWithPixelFormat(
        pixelFormat = format,
        width = width.toULong(),
        height = height.toULong(),
        mipmapped = false,
    )
    descriptor.usage = MTLTextureUsageShaderRead
    return checkNotNull(newTextureWithDescriptor(descriptor)) { "Metal refused a ${width}x$height plane texture" }
}

/** The half-float texture that holds the picture as light between the two linear-light passes. */
internal fun MTLDeviceProtocol.makeLightTexture(width: Int, height: Int, levels: Boolean = false): MTLTextureProtocol {
    val descriptor = MTLTextureDescriptor.texture2DDescriptorWithPixelFormat(
        pixelFormat = MTLPixelFormatRGBA16Float,
        width = width.toULong(),
        height = height.toULong(),
        mipmapped = levels,
    )
    descriptor.usage = MTLTextureUsageRenderTarget or MTLTextureUsageShaderRead
    // Only the GPU reads and writes it.
    descriptor.storageMode = platform.Metal.MTLStorageModePrivate
    return checkNotNull(newTextureWithDescriptor(descriptor)) { "Metal refused a ${width}x$height light texture" }
}

/** A picture that smooth motion mixes with another, in the drawable's size and [format] (#696). */
internal fun MTLDeviceProtocol.makeMixTexture(width: Int, height: Int, format: ULong): MTLTextureProtocol {
    val descriptor = MTLTextureDescriptor.texture2DDescriptorWithPixelFormat(
        pixelFormat = format,
        width = width.toULong(),
        height = height.toULong(),
        mipmapped = false,
    )
    descriptor.usage = MTLTextureUsageRenderTarget or MTLTextureUsageShaderRead
    // Only the GPU reads and writes it.
    descriptor.storageMode = platform.Metal.MTLStorageModePrivate
    return checkNotNull(newTextureWithDescriptor(descriptor)) { "Metal refused a ${width}x$height mix texture" }
}

/** An offscreen render target, which is also what the colour instrument reads back. */
internal fun MTLDeviceProtocol.makeTargetTexture(
    width: Int,
    height: Int,
    format: ULong = MTLPixelFormatBGRA8Unorm,
): MTLTextureProtocol {
    val descriptor = MTLTextureDescriptor.texture2DDescriptorWithPixelFormat(
        pixelFormat = format,
        width = width.toULong(),
        height = height.toULong(),
        mipmapped = false,
    )
    descriptor.usage = MTLTextureUsageRenderTarget or MTLTextureUsageShaderRead
    // Shared storage so tests and screenshots read the pixels straight back on Apple silicon.
    descriptor.storageMode = platform.Metal.MTLStorageModeShared
    return checkNotNull(newTextureWithDescriptor(descriptor)) { "Metal refused a ${width}x$height render target" }
}

/**
 * What a ten-bit sample, read from a sixteen-bit texture as 0 to 1, is multiplied by before the
 * shader multiplies by 255, for a sample in the low ten bits. Studio levels scale by exactly four
 * between eight and ten bits (64, 940 and 512 against 16, 235 and 128), as BT.709 and BT.2100 define
 * the digital codes, and as the software converters do with a two-bit shift.
 */
internal const val TEN_BIT_LOW_SCALE: Float = 65535f / 1020f

/** The same for a sample in the high ten bits, P010 and VideoToolbox's ten-bit buffers: a shift of eight. */
internal const val TEN_BIT_HIGH_SCALE: Float = 65535f / 65280f

/**
 * The per-format plane recipe: which Metal formats hold each plane, how chroma dimensions derive
 * from the picture's, the 10-bit normalization, and the shader mode.
 */
internal data class PlaneRecipe(
    val formats: List<ULong>,
    val chromaShiftX: Int,
    val chromaShiftY: Int,
    val sampleScale: Float,
    val mode: Int,
)

internal fun planeRecipeFor(format: PlayerPixelFormat): PlaneRecipe? = when (format) {
    PlayerPixelFormat.Yuv420p -> PlaneRecipe(
        listOf(MTLPixelFormatR8Unorm, MTLPixelFormatR8Unorm, MTLPixelFormatR8Unorm), 1, 1, 1f, 0,
    )
    PlayerPixelFormat.Yuv422p -> PlaneRecipe(
        listOf(MTLPixelFormatR8Unorm, MTLPixelFormatR8Unorm, MTLPixelFormatR8Unorm), 1, 0, 1f, 0,
    )
    PlayerPixelFormat.Yuv444p -> PlaneRecipe(
        listOf(MTLPixelFormatR8Unorm, MTLPixelFormatR8Unorm, MTLPixelFormatR8Unorm), 0, 0, 1f, 0,
    )
    // Low-aligned ten bit: the value sits in the low bits of sixteen, so a normalized sample is
    // value/65535, and the scale brings it to value/4 on the eight-bit scale.
    PlayerPixelFormat.Yuv420p10le -> PlaneRecipe(
        listOf(MTLPixelFormatR16Unorm, MTLPixelFormatR16Unorm, MTLPixelFormatR16Unorm), 1, 1, TEN_BIT_LOW_SCALE, 0,
    )
    PlayerPixelFormat.Yuv422p10le -> PlaneRecipe(
        listOf(MTLPixelFormatR16Unorm, MTLPixelFormatR16Unorm, MTLPixelFormatR16Unorm), 1, 0, TEN_BIT_LOW_SCALE, 0,
    )
    PlayerPixelFormat.Nv12 -> PlaneRecipe(
        listOf(MTLPixelFormatR8Unorm, MTLPixelFormatRG8Unorm), 1, 1, 1f, 1,
    )
    // High-aligned ten bit (P010): the value sits in the high bits of sixteen.
    PlayerPixelFormat.P010le -> PlaneRecipe(
        listOf(MTLPixelFormatR16Unorm, MTLPixelFormatRG16Unorm), 1, 1, TEN_BIT_HIGH_SCALE, 1,
    )
    // Rgb24 gets its fourth byte on the way into the texture (#1392).
    PlayerPixelFormat.Rgba, PlayerPixelFormat.Rgb24 -> PlaneRecipe(listOf(MTLPixelFormatRGBA8Unorm), 0, 0, 1f, 2)
    PlayerPixelFormat.Bgra -> PlaneRecipe(listOf(MTLPixelFormatBGRA8Unorm), 0, 0, 1f, 2)
    else -> null
}

/**
 * The recipe for a picture in a graphics chip's own buffer of the Core Video format [type], or null
 * for one that is not drawn. A camera's 4:2:2 and 4:4:4 come from VideoToolbox with their chroma whole
 * (#1395), so the format says how large the chroma plane is.
 */
internal fun pixelBufferRecipeFor(type: UInt): PlaneRecipe? {
    fun pairs(deep: Boolean, chromaShiftX: Int, chromaShiftY: Int) =
        if (deep) PlaneRecipe(listOf(MTLPixelFormatR16Unorm, MTLPixelFormatRG16Unorm), chromaShiftX, chromaShiftY, TEN_BIT_HIGH_SCALE, 1)
        else PlaneRecipe(listOf(MTLPixelFormatR8Unorm, MTLPixelFormatRG8Unorm), chromaShiftX, chromaShiftY, 1f, 1)
    return when (type) {
        kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange -> pairs(false, 1, 1)
        kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange, kCVPixelFormatType_420YpCbCr10BiPlanarFullRange -> pairs(true, 1, 1)
        kCVPixelFormatType_422YpCbCr8BiPlanarVideoRange, kCVPixelFormatType_422YpCbCr8BiPlanarFullRange -> pairs(false, 1, 0)
        kCVPixelFormatType_422YpCbCr10BiPlanarVideoRange, kCVPixelFormatType_422YpCbCr10BiPlanarFullRange,
        kCVPixelFormatType_422YpCbCr16BiPlanarVideoRange,
        -> pairs(true, 1, 0)
        kCVPixelFormatType_444YpCbCr8BiPlanarVideoRange, kCVPixelFormatType_444YpCbCr8BiPlanarFullRange -> pairs(false, 0, 0)
        kCVPixelFormatType_444YpCbCr10BiPlanarVideoRange, kCVPixelFormatType_444YpCbCr10BiPlanarFullRange,
        kCVPixelFormatType_444YpCbCr16BiPlanarVideoRange,
        -> pairs(true, 0, 0)
        kCVPixelFormatType_32BGRA -> PlaneRecipe(listOf(MTLPixelFormatBGRA8Unorm), 0, 0, 1f, 2)
        else -> null
    }
}

/**
 * [plane], whose pixels are red, green and blue in [step] bytes, as four opaque bytes a pixel: blue
 * first when [bgra], red first otherwise.
 */
internal fun fourBytesOf(plane: MetalPicture.SoftwarePlanes.Plane, width: Int, step: Int, bgra: Boolean): MetalPicture.SoftwarePlanes.Plane {
    val pixels = minOf(width, plane.bytesPerRow / step)
    val out = ByteArray(width * 4 * plane.rows)
    val red = if (bgra) 2 else 0
    for (row in 0 until plane.rows) {
        var from = row * plane.bytesPerRow
        var to = row * width * 4
        repeat(pixels) {
            out[to + red] = plane.bytes[from]
            out[to + 1] = plane.bytes[from + 1]
            out[to + 2 - red] = plane.bytes[from + 2]
            out[to + 3] = -1
            from += step
            to += 4
        }
    }
    return MetalPicture.SoftwarePlanes.Plane(out, width * 4, plane.rows)
}

/** Uploads one tightly strided plane. replaceRegion honours bytesPerRow, so no row loop exists. */
internal fun MTLTextureProtocol.uploadPlane(plane: MetalPicture.SoftwarePlanes.Plane) {
    // The region covers the whole texture, so the plane must actually carry that many rows and
    // each row must span the texture's width at this format's element size. Without these checks
    // Metal reads bytesPerRow * height bytes from the pinned array regardless of its length.
    val elementBytes = when (pixelFormat) {
        MTLPixelFormatR8Unorm -> 1L
        MTLPixelFormatRG8Unorm, MTLPixelFormatR16Unorm -> 2L
        MTLPixelFormatRG16Unorm, MTLPixelFormatRGBA8Unorm, MTLPixelFormatBGRA8Unorm -> 4L
        else -> error("uploadPlane does not know the element size of Metal pixel format $pixelFormat")
    }
    require(plane.rows.toULong() >= height) {
        "plane has ${plane.rows} rows but the texture needs $height"
    }
    require(plane.bytesPerRow.toLong() >= width.toLong() * elementBytes) {
        "plane stride ${plane.bytesPerRow} is narrower than $width texels x $elementBytes bytes"
    }
    require(plane.bytes.size.toLong() >= plane.bytesPerRow.toLong() * height.toLong()) {
        "plane storage ${plane.bytes.size} cannot cover stride ${plane.bytesPerRow} x $height rows"
    }
    plane.bytes.usePinned { pinned ->
        replaceRegion(
            region = platform.Metal.MTLRegionMake2D(0u, 0u, width, height),
            mipmapLevel = 0u,
            withBytes = pinned.addressOf(0),
            bytesPerRow = plane.bytesPerRow.toULong(),
        )
    }
}

/**
 * The letterbox and rotation arithmetic, one place, pure. The quad scale is the picture's NDC
 * half-extent inside the viewport; the texcoord basis turns the sampling by the frame's own
 * clockwise rotation, so the stored picture is read turned rather than the geometry rebuilt.
 *
 * [mode] decides only what happens between the display shape and the viewport shape: Fit takes
 * the smaller axis ratio and letterboxes, Fill takes the larger and lets the viewport's own
 * scissor crop the overhang, Stretch takes both axes whole. Pixel aspect and rotation are
 * applied before any of them, so no mode can draw the pixels the wrong shape by accident.
 */
internal fun quadUniformsFor(
    frame: VideoFrame,
    viewportWidth: Int,
    viewportHeight: Int,
    mode: VideoScale = VideoScale.Fit,
    transform: io.github.yuroyami.kiteplayer.VideoTransform = io.github.yuroyami.kiteplayer.VideoTransform.Identity,
): FloatArray {
    val stored = frame.size
    // The crop comes off first: the picture is shaped by what it leaves, and the read is narrowed
    // onto that part of the texture (#497).
    val crop = frame.crop?.takeIf { !it.isEmpty && it.fits(stored.width, stored.height) }
    val size = stored.cropped(crop)
    val sarNum = size.pixelAspectNumerator.takeIf { it > 0 } ?: 1
    val sarDen = size.pixelAspectDenominator.takeIf { it > 0 } ?: 1
    val storedWidth = size.width.toFloat() * sarNum / sarDen
    val storedHeight = size.height.toFloat()
    // The viewer's turn and mirrors fold into the frame's own (#428), so the quad shows the picture
    // as the viewer turned it and the fit is of that shape.
    val shown = transform.orient(frame.rotationDegrees, frame.mirrored)
    val turn = normalizedQuarterTurn(shown.rotationDegrees)
    val quarterTurn = turn == 90 || turn == 270
    // The forced aspect describes the picture AS PRESENTED, after the turn, and only its ratio
    // matters to the fit: the same words as the other two geometries, so no drift.
    val aspect = transform.aspectOverride?.takeIf { it > 0f && it.isFinite() }
    val displayWidth = aspect ?: if (quarterTurn) storedHeight else storedWidth
    val displayHeight = if (aspect != null) 1f else if (quarterTurn) storedWidth else storedHeight
    var ndcX: Float
    var ndcY: Float
    when (mode) {
        VideoScale.Stretch -> {
            ndcX = 1f
            ndcY = 1f
        }
        else -> {
            val fitScale = minOf(viewportWidth / displayWidth, viewportHeight / displayHeight)
            val fillScale = maxOf(viewportWidth / displayWidth, viewportHeight / displayHeight)
            val scale = if (mode == VideoScale.Fill) fillScale else fitScale
            ndcX = displayWidth * scale / viewportWidth
            ndcY = displayHeight * scale / viewportHeight
        }
    }
    // Zoom about the centre, then pan by a fraction of the drawn size (2*ndc is the quad's own
    // NDC extent). NDC y points up while the engine's pan convention is positive-down, hence
    // the sign. The viewport clips the overhang, as it already does for Fill.
    ndcX *= transform.zoom
    ndcY *= transform.zoom
    val offsetX = transform.panX * 2f * ndcX
    val offsetY = -transform.panY * 2f * ndcY
    // Each screen point, from the centre with y down, reads the stored picture at basis times
    // itself. A clockwise quarter turn reads (y, -x), so the screen's top left shows the stored
    // bottom left (#379).
    val basis = when (turn) {
        90 -> floatArrayOf(0f, 1f, -1f, 0f)
        180 -> floatArrayOf(-1f, 0f, 0f, -1f)
        270 -> floatArrayOf(0f, -1f, 1f, 0f)
        else -> floatArrayOf(1f, 0f, 0f, 1f)
    }
    // A mirror comes before the turn, so it negates the stored x the turned point reads (#233).
    val mirror = if (shown.mirrored) -1f else 1f
    // The crop scales each texture axis down to the share it leaves and shifts the read onto it:
    // a texture coordinate t becomes origin + extent * t, which folds into the basis rows and a
    // shift of origin + extent / 2 - 1 / 2. Texture y runs down from the top, as the crop counts.
    val extentX = size.width.toFloat() / stored.width
    val extentY = size.height.toFloat() / stored.height
    val shiftX = if (crop == null) 0f else crop.left.toFloat() / stored.width + extentX / 2f - 0.5f
    val shiftY = if (crop == null) 0f else crop.top.toFloat() / stored.height + extentY / 2f - 0.5f
    return floatArrayOf(
        ndcX, ndcY,
        extentX * mirror * basis[0], extentX * mirror * basis[1],
        extentY * basis[2], extentY * basis[3],
        offsetX, offsetY,
        shiftX, shiftY,
    )
}

/** The shader's `visible` with no crop: every texel may be read. */
internal val WHOLE_PICTURE_VISIBLE: FloatArray = FloatArray(4)

/** The edges of what [frame]'s crop leaves, as left, top, right and bottom shares of the stored picture (#1440). */
internal fun packVisible(frame: VideoFrame): FloatArray {
    val width = frame.size.width
    val height = frame.size.height
    val crop = frame.crop?.takeIf { !it.isEmpty && it.fits(width, height) } ?: return WHOLE_PICTURE_VISIBLE
    return floatArrayOf(
        crop.left.toFloat() / width,
        crop.top.toFloat() / height,
        (width - crop.right).toFloat() / width,
        (height - crop.bottom).toFloat() / height,
    )
}

/**
 * How many texels of a [width] by [height] picture the [quad] lays along one pixel of a
 * [targetWidth] by [targetHeight] target, on the axis with the most. Above 2 the sampler's four
 * texels leave some of the picture unread (#1441).
 */
internal fun texelsPerPixel(quad: FloatArray, width: Int, height: Int, targetWidth: Int, targetHeight: Int): Float {
    val across = kotlin.math.abs(quad[2]) * width + kotlin.math.abs(quad[4]) * height
    val down = kotlin.math.abs(quad[3]) * width + kotlin.math.abs(quad[5]) * height
    val drawnAcross = kotlin.math.abs(quad[0]) * targetWidth
    val drawnDown = kotlin.math.abs(quad[1]) * targetHeight
    if (drawnAcross <= 0f || drawnDown <= 0f) return 1f
    return maxOf(across / drawnAcross, down / drawnDown)
}

/**
 * Container rotation reduced to one of 0, 90, 180, 270. The same law KiteVideo's geometry
 * applies: normalize modulo 360 first (so -90 means 270 and 450 means 90), and read anything
 * that is not a quarter turn as unrotated.
 */
internal fun normalizedQuarterTurn(rotationDegrees: Int): Int {
    val normalised = ((rotationDegrees % 360) + 360) % 360
    return if (normalised == 90 || normalised == 180 || normalised == 270) normalised else 0
}

/** Overlay quad placement in viewport pixels, converted to the same NDC space. */
internal fun overlayQuadUniforms(
    image: OverlayImage,
    overlay: SubtitleOverlay,
    viewportWidth: Int,
    viewportHeight: Int,
): FloatArray {
    // Overlay coordinates are authored against the overlay's own viewport; scale to the real one.
    val sx = viewportWidth.toFloat() / overlay.viewportWidth.coerceAtLeast(1)
    val sy = viewportHeight.toFloat() / overlay.viewportHeight.coerceAtLeast(1)
    val left = image.x * sx
    val top = image.y * sy
    val width = image.bitmap.width * sx
    val height = image.bitmap.height * sy
    val ndcHalfW = width / viewportWidth
    val ndcHalfH = height / viewportHeight
    val centerX = (left + width / 2f) / viewportWidth * 2f - 1f
    val centerY = 1f - (top + height / 2f) / viewportHeight * 2f
    return floatArrayOf(ndcHalfW, ndcHalfH, 1f, 0f, 0f, 1f, centerX, centerY, 0f, 0f)
}

/**
 * The shader's `OverlayTint` for [bitmap]: its one colour, premultiplied, and 1 for a bitmap of
 * coverage, or zeros for one that has colours of its own (#1378).
 */
internal fun overlayTintUniforms(bitmap: RgbaBitmap): FloatArray {
    val color = bitmap.coverage?.color ?: return FloatArray(8)
    val alpha = (color ushr 24) / 255f
    return floatArrayOf(
        (color ushr 16 and 0xFF) / 255f * alpha,
        (color ushr 8 and 0xFF) / 255f * alpha,
        (color and 0xFF) / 255f * alpha,
        alpha,
        1f, 0f, 0f, 0f,
    )
}

/** Bound at buffer 5 for a picture that is not an uncomposed Dolby Vision frame. */
internal val DISABLED_DOLBY_VISION: FloatArray = FloatArray(4)

/**
 * [reshaping] packed for the shader's buffer 5 (#459), with the factor that brings a sample of
 * [format] to the base layer's 0..1 in the first group's last slot.
 */
internal fun packDolbyVision(
    reshaping: io.github.yuroyami.kiteplayer.spi.DolbyVisionReshaping,
    format: PlayerPixelFormat,
): FloatArray? {
    val recipe = planeRecipeFor(format) ?: return null
    if (recipe.mode == 2) return null
    val bits = format.bitsPerComponent
    // A sample times sampleScale times 255 is the code over 2^(bits-8); this gives the code over 2^bits - 1.
    val levels = ((1 shl bits) - 1).toFloat() / (1 shl (bits - 8)).toFloat()
    return reshaping.packed().also { it[3] = recipe.sampleScale * 255f / levels }
}
