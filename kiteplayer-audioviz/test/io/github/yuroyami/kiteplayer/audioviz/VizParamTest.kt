package io.github.yuroyami.kiteplayer.audioviz

import io.github.yuroyami.kiteplayer.audioviz.viz.VizCatalog
import io.github.yuroyami.kiteplayer.audioviz.viz.VizParam
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The settings a drawing exposes. */
class VizParamTest {
    init { useSkiaGraphics() }

    @Test
    fun aSettingStaysInsideItsRange() {
        val param = VizParam("Speed", 0.5f, 2f, 1f)
        param.value = 10f
        assertEquals(2f, param.value)
        param.value = -3f
        assertEquals(0.5f, param.value)
        param.reset()
        assertEquals(1f, param.value)
    }

    @Test
    fun someDrawingsCanBeTuned() {
        val tunable = VizCatalog.create().filter { it.params.isNotEmpty() }
        println("drawings with settings: ${tunable.joinToString { "${it.name} (${it.params.joinToString { p -> p.name }})" }}")
        assertTrue(tunable.size >= 4, "at least a handful of drawings should expose settings, found ${tunable.size}")
        for (drawing in tunable) {
            val names = drawing.params.map { it.name }
            assertEquals(names.size, names.toSet().size, "${drawing.name} has two settings of one name: $names")
        }
    }
}
