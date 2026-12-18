package io.github.yuroyami.kiteplayer.swift

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class KiteSwiftTest {

    @Test
    fun secondsCrossBothWaysWithoutLoss() {
        assertEquals(1.5, KiteSwift.seconds(1_500.milliseconds))
        assertEquals(1_500.milliseconds, KiteSwift.duration(1.5))
        assertEquals(0.0, KiteSwift.seconds(KiteSwift.duration(0.0)))
    }
}
