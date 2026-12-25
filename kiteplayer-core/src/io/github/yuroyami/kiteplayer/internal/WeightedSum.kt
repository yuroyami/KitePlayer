package io.github.yuroyami.kiteplayer.internal

/**
 * The sum of [count] samples, each times its weight: `weights[weightsAt + k] * samples[at + k * stride]`.
 * The stride is the channel count of interleaved sound, so [at] picks the channel.
 *
 * The inner loop of every filter that makes one output frame from many input frames: the rate
 * conversion and the fold of the tempo stage. Four sums that never touch memory, because a single
 * one makes each addition wait for the one before it, and a sum kept in an array waits for its own
 * store as well (#1510).
 */
internal fun weightedSum(
    weights: FloatArray,
    weightsAt: Int,
    samples: FloatArray,
    at: Int,
    stride: Int,
    count: Int,
): Float {
    var sum0 = 0f
    var sum1 = 0f
    var sum2 = 0f
    var sum3 = 0f
    var k = 0
    var from = at
    val unrolled = count - 3
    while (k < unrolled) {
        sum0 += weights[weightsAt + k] * samples[from]
        sum1 += weights[weightsAt + k + 1] * samples[from + stride]
        sum2 += weights[weightsAt + k + 2] * samples[from + 2 * stride]
        sum3 += weights[weightsAt + k + 3] * samples[from + 3 * stride]
        k += 4
        from += 4 * stride
    }
    while (k < count) {
        sum0 += weights[weightsAt + k] * samples[from]
        k++
        from += stride
    }
    return (sum0 + sum1) + (sum2 + sum3)
}
