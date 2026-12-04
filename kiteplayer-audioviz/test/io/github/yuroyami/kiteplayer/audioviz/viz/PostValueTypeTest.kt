package io.github.yuroyami.kiteplayer.audioviz.viz

import io.github.yuroyami.kiteplayer.audioviz.AudioVizAuthoringApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

// The finishing pass settings are plain classes with hand-written equals, hashCode, toString and copy (#676).
@OptIn(AudioVizAuthoringApi::class)
class PostValueTypeTest {
    @Test
    fun postSpecKeepsTheContractOfADataClass() {
        val base = PostSpec()
        check(
            base,
            base.copy(),
            listOf("bloom", "bloomRadius", "threshold", "vignette", "grain", "glitch", "aberration", "scanlines"),
            listOf(
                base.copy(bloom = 0.1f), base.copy(bloomRadius = 0.1f), base.copy(threshold = 0.1f),
                base.copy(vignette = 0.1f), base.copy(grain = 0.1f), base.copy(glitch = false),
                base.copy(aberration = 0.1f), base.copy(scanlines = 0.1f),
            ),
        )
    }

    @Test
    fun postSwitchesKeepTheContractOfADataClass() {
        val base = PostSwitches()
        check(
            base,
            base.copy(),
            listOf("bloom", "aberration", "vignette", "grain", "glitch", "scanlines"),
            listOf(
                base.copy(bloom = false), base.copy(aberration = false), base.copy(vignette = false),
                base.copy(grain = false), base.copy(glitch = false), base.copy(scanlines = false),
            ),
        )
    }

    // Each value of changed alters one property, in the order of names.
    private fun <T : Any> check(base: T, copied: T, names: List<String>, changed: List<T>) {
        assertNotSame(base, copied)
        assertEquals(base, copied)
        assertEquals(base.hashCode(), copied.hashCode())
        assertEquals(names.size, changed.size)
        val text = base.toString()
        assertTrue(text.startsWith("${base::class.simpleName}(") && text.endsWith(")"), text)
        var at = 0
        for (name in names) {
            val found = text.indexOf("$name=", at)
            assertTrue(found >= at, "no $name in order: $text")
            at = found
        }
        for ((index, value) in changed.withIndex()) {
            assertNotEquals(base, value, names[index])
            assertNotEquals(base.hashCode(), value.hashCode(), names[index])
            assertNotEquals(text, value.toString(), names[index])
        }
    }
}
