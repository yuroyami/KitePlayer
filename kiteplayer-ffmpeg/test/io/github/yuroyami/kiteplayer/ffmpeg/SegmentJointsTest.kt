package io.github.yuroyami.kiteplayer.ffmpeg

import kotlin.test.Test
import kotlin.test.assertEquals

/** Which marks of damage are a joint's, by where they stand after the start of a segment. */
class SegmentJointsTest {
    private var started: Int? = 1

    /** The marks of one stream, as `x` for a marked packet and `.` for a whole one, with the excused ones as `j`. */
    private fun SegmentJoints.read(marks: String, stream: Int = 0) =
        marks.map { mark -> if (excuses(stream, mark == 'x')) 'j' else mark }.joinToString("")

    @Test
    fun aRunOfMarksAtTheStartOfASegmentIsTheJoint() {
        val joints = SegmentJoints { started }
        assertEquals("......", joints.read("......"))
        started = 2
        assertEquals("jjjjj..x", joints.read("xxxxx..x"), "the run may be long, and the next one is damage")
        started = 3
        assertEquals("j", joints.read("x"))
        assertEquals("j", joints.read("x", stream = 1), "each stream has its own")
    }

    @Test
    fun aMarkInsideASegmentIsDamage() {
        val joints = SegmentJoints { started }
        joints.read("......")
        started = 2
        assertEquals(".....xx", joints.read(".....xx"))
    }

    @Test
    fun theJointsThatTheOpenReadPastAreExcusedOnceEach() {
        started = 3
        val joints = SegmentJoints { started }
        assertEquals(".....j...jj....x", joints.read(".....x...xx....x"))
    }

    @Test
    fun withNoCountOfSegmentsNoMarkIsTold() {
        started = null
        assertEquals(".j", SegmentJoints { started }.read(".x"))
    }

    /** A decoder that does not count the packet of a joint must not hide the damage after it. */
    @Test
    fun onlyWhatTheDecoderCountedAtAJointIsLeftOut() {
        val damage = DecoderDamage()
        damage.update(skipped = 1, atJoint = true)
        assertEquals(0, damage.count)
        damage.update(skipped = 1, atJoint = true)
        assertEquals(0, damage.count, "a joint that was not counted")
        damage.update(skipped = 2)
        assertEquals(1, damage.count, "the damage after it")
        damage.reset()
        damage.update(skipped = 1)
        assertEquals(1, damage.count, "after a seek")
    }
}
