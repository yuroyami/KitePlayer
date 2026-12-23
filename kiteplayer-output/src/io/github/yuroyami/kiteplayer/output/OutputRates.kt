package io.github.yuroyami.kiteplayer.output

/**
 * The sample rates to try for a source at [rate], best first (#1117).
 *
 * The rate itself, then half and a quarter of it while that is still a full music rate, because a
 * whole ratio is the cleanest conversion, and then 48 kHz, which every output takes. The first one
 * the device opens at is answered to the engine, which converts to it. Android refuses a rate above
 * 192 kHz up to version 15, so a DSD file, decoded at 352.8 kHz, opens at 176.4 kHz there.
 */
internal fun outputRatesFor(rate: Int): List<Int> =
    listOf(rate, rate / 2, rate / 4).filterIndexed { index, it -> index == 0 || it >= CD_RATE }
        .plus(FALLBACK_RATE).distinct()

private const val CD_RATE = 44_100
private const val FALLBACK_RATE = 48_000
