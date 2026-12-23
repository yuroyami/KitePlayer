package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.PlaybackWarning
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The names in logs are the same in an Android release build, where nested names lose their nesting (#1127). */
class TypeNameTest {

    @Test
    fun aNestedNameGivesItsLastPart() {
        assertEquals("FrameDropping", nestedName("PlaybackWarning\$FrameDropping"))
        assertEquals("FrameDropping", nestedName("FrameDropping"))
        assertEquals("FrameDropping", typeName(PlaybackWarning.FrameDropping(3)))
    }

    @Test
    fun anAnonymousClassHasNoName() {
        assertNull(nestedName("MainActivity\$1"))
        assertNull(nestedName(null))
    }
}
