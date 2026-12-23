/* The boost: a gain above unity, from the volume.
 *
 * A boost is a plain multiply, and the peak limiter turns down only what passes full scale (#1112).
 * The first version folded each sample through a curve instead, and that curve also bent a boosted
 * sample that still fitted. The properties:
 *
 *  - At or below unity nothing but the multiply is in the path, bit for bit.
 *  - Above unity a product that stays within full scale is exact.
 *  - Nothing leaves above full scale, however hard it is driven, and a sample and its negative come
 *    out as each other's negative, so a boost adds no DC offset.
 *  - A full-scale peak plays at full scale at every gain, so no peak gets quieter as the volume
 *    rises (#822).
 *  - A walk from a boost to below unity never leaves full scale and arrives at the plain product.
 */

#include "harness.h"
#include "kite_rt.h"
#include "ring_support.h"

#include <stddef.h>
#include <stdint.h>

#define CHANNELS 2
#define RATE 48000
#define CAPACITY 4096
#define REQUEST 1024

static float buffer[REQUEST * CHANNELS];

/* Writes `frames` frames whose every sample is `value`, and commits them. The ramp helper in
 * ring_support.h dates each frame by its own index, which is right for spotting a wrap mistake and
 * useless here: this suite needs to know the exact sample value going in so it can predict the one
 * coming out. */
static int32_t feed_constant(kprt_ring *ring, int32_t frames, float value)
{
    kprt_ring_write_window window;
    int32_t granted;
    int32_t channels = kprt_ring_channels(ring);
    int32_t i;
    int32_t c;

    granted = kprt_ring_begin_write(ring, frames, &window);
    if (granted <= 0)
        return 0;
    for (i = 0; i < window.first_frames; i++)
        for (c = 0; c < channels; c++)
            window.first[(size_t)i * (size_t)channels + (size_t)c] = value;
    for (i = 0; i < window.second_frames; i++)
        for (c = 0; c < channels; c++)
            window.second[(size_t)i * (size_t)channels + (size_t)c] = value;
    KT_EQ_INT(kprt_ring_commit_write(ring, granted, 1, 0), KPRT_COMMIT_PUBLISHED);
    return granted;
}

/* A ring whose gain is set BEFORE its first render, which snaps rather than walking, so the very
 * first buffer is already at the steady state the case is about. */
static kprt_ring *ring_at_gain(float gain)
{
    kprt_ring *ring = kprt_ring_create(RATE, CHANNELS, CAPACITY);
    KT_NOT_NULL(ring);
    kprt_ring_set_gain(ring, gain);
    return ring;
}

int main(void)
{
    kt_suite_begin("ring_gain_boost");

    kt_case("at unity the buffer is untouched, bit for bit");
    {
        kprt_ring *ring = ring_at_gain(1.0f);
        int32_t i;
        KT_EQ_INT(feed_constant(ring, 256, 0.9f), 256);
        KT_EQ_INT(kprt_ring_render(ring, buffer, 256, 0), 256);
        for (i = 0; i < 256 * CHANNELS; i++)
            KT_EQ_F32(buffer[i], 0.9f);
        kprt_ring_destroy(ring);
    }

    kt_case("below unity is the plain multiply it always was");
    {
        kprt_ring *ring = ring_at_gain(0.9f);
        int32_t i;
        KT_EQ_INT(feed_constant(ring, 256, 0.95f), 256);
        KT_EQ_INT(kprt_ring_render(ring, buffer, 256, 0), 256);
        for (i = 0; i < 256 * CHANNELS; i++)
            KT_EQ_F32(buffer[i], 0.95f * 0.9f);
        kt_detail("0.95 at gain 0.9 = %.9g", (double)buffer[0]);
        kprt_ring_destroy(ring);
    }

    kt_case("a gain above unity is accepted rather than clamped");
    {
        /* The old setter clamped to 1.0f, so this case is the one that fails first on a tree
         * without the boost: the samples come back at their unity value. */
        kprt_ring *ring = ring_at_gain(2.0f);
        int32_t i;
        float expected;
        KT_EQ_INT(feed_constant(ring, 256, 0.25f), 256);
        KT_EQ_INT(kprt_ring_render(ring, buffer, 256, 0), 256);
        expected = 0.5f;
        for (i = 0; i < 256 * CHANNELS; i++)
            KT_EQ_F32(buffer[i], expected);
        kt_detail("0.25 at gain 2.0 = %.9g", (double)buffer[0]);
        kprt_ring_destroy(ring);
    }

    kt_case("a loud product that still fits full scale is exact too (#1112)");
    {
        kprt_ring *ring = ring_at_gain(2.0f);
        int32_t i;
        KT_EQ_INT(feed_constant(ring, 256, 0.45f), 256);
        KT_EQ_INT(kprt_ring_render(ring, buffer, 256, 0), 256);
        for (i = 0; i < 256 * CHANNELS; i++)
            KT_EQ_F32(buffer[i], 0.45f * 2.0f);
        KT_EQ_I64(kprt_ring_limited_frames(ring), 0);
        kprt_ring_destroy(ring);
    }

    kt_case("nothing passes full scale however hard it is driven");
    {
        static const float inputs[] = { 0.8f, 1.0f, 4.0f, 100.0f, 100000.0f };
        size_t k;
        for (k = 0; k < sizeof(inputs) / sizeof(inputs[0]); k++) {
            kprt_ring *ring = ring_at_gain(2.0f);
            int32_t i;
            KT_EQ_INT(feed_constant(ring, 128, inputs[k]), 128);
            KT_EQ_INT(kprt_ring_render(ring, buffer, 128, 0), 128);
            for (i = 0; i < 128 * CHANNELS; i++) {
                float actual = buffer[i];
                KT_CHECKF(actual <= 1.0f && actual >= -1.0f,
                          "input %.9g at gain 2.0 rendered %.9g, which is past full scale",
                          (double)inputs[k], (double)actual);
                KT_CHECKF(actual > 0.99f, "input %.9g at gain 2.0 rendered only %.9g",
                          (double)inputs[k], (double)actual);
            }
            kprt_ring_destroy(ring);
        }
    }

    kt_case("a full-scale peak never gets quieter as the volume rises (#822)");
    {
        static const float gains[] = { 1.0001f, 1.01f, 1.1f, 1.5f, 2.0f };
        size_t k;
        for (k = 0; k < sizeof(gains) / sizeof(gains[0]); k++) {
            kprt_ring *ring = ring_at_gain(gains[k]);
            KT_EQ_INT(feed_constant(ring, 64, 1.0f), 64);
            KT_EQ_INT(kprt_ring_render(ring, buffer, 64, 0), 64);
            KT_CHECKF(buffer[0] > 0.999999f && buffer[0] <= 1.0f, "full scale rendered %.9g", (double)buffer[0]);
            kprt_ring_destroy(ring);
        }
        /* -1 dBFS at a volume of 1.0001 stays below full scale, so it is the plain multiply. */
        {
            kprt_ring *ring = ring_at_gain(1.0001f);
            KT_EQ_INT(feed_constant(ring, 64, 0.891f), 64);
            KT_EQ_INT(kprt_ring_render(ring, buffer, 64, 0), 64);
            KT_EQ_F32(buffer[0], 0.891f * 1.0001f);
            kprt_ring_destroy(ring);
        }
    }

    kt_case("a boost treats both signs alike, so it adds no DC");
    {
        kprt_ring *positive = ring_at_gain(2.0f);
        kprt_ring *negative = ring_at_gain(2.0f);
        float got_positive;
        float got_negative;
        KT_EQ_INT(feed_constant(positive, 64, 0.8f), 64);
        KT_EQ_INT(kprt_ring_render(positive, buffer, 64, 0), 64);
        got_positive = buffer[0];
        KT_EQ_INT(feed_constant(negative, 64, -0.8f), 64);
        KT_EQ_INT(kprt_ring_render(negative, buffer, 64, 0), 64);
        got_negative = buffer[0];
        KT_EQ_F32(got_positive, -got_negative);
        kprt_ring_destroy(positive);
        kprt_ring_destroy(negative);
    }

    kt_case("a walk down through unity stays within full scale and arrives at the plain product");
    {
        kprt_ring *ring = ring_at_gain(2.0f);
        int32_t ramp_frames = kprt_gain_ramp_frames(RATE);
        int32_t real;
        int32_t i;
        KT_EQ_INT(feed_constant(ring, 1024, 0.45f), 1024);
        KT_EQ_INT(kprt_ring_render(ring, buffer, 8, 0), 8);
        KT_EQ_F32(buffer[0], 0.45f * 2.0f);
        kprt_ring_set_gain(ring, 0.9f);
        real = kprt_ring_render(ring, buffer, REQUEST - 8, 0);
        KT_CHECKF(real > ramp_frames,
                  "the render must span the whole %d frame ramp to see both halves, got %d",
                  ramp_frames, real);
        KT_CHECKF(buffer[0] > 0.89f, "the first frame of the walk was %.9g", (double)buffer[0]);
        for (i = 1; i < real; i++)
            KT_CHECKF(buffer[(size_t)i * CHANNELS] <= buffer[(size_t)(i - 1) * CHANNELS],
                      "walk frame %d rose to %.9g", i, (double)buffer[(size_t)i * CHANNELS]);
        /* The slope is unity in one ramp, so a walk of 1.1 takes a little more than one. */
        for (i = 2 * ramp_frames; i < real; i++)
            KT_EQ_F32(buffer[(size_t)i * CHANNELS], 0.45f * 0.9f);
        KT_EQ_I64(kprt_ring_limited_frames(ring), 0);
        kprt_ring_destroy(ring);
    }

    return kt_suite_end();
}
