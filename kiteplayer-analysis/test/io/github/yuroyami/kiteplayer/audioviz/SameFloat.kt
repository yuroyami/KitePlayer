package io.github.yuroyami.kiteplayer.audioviz

import kotlin.test.assertEquals

/**
 * Asserts that two floats are the same 32 bits. In JavaScript a Float is a 64-bit number, so one that
 * was stored in 32 bits differs from the one that was not, and a plain comparison fails there (#1325).
 */
internal fun assertSameFloat(expected: Float, actual: Float) =
    assertEquals(expected.toRawBits(), actual.toRawBits(), "expected $expected, got $actual")
