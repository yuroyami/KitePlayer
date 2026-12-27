package io.github.yuroyami.kiteplayer.internal

/**
 * Finds the sound of the place that a seek went to, in a film of slides that holds minutes of sound before
 * the slide shown with it (#1921). A seek goes by the picture, so the reads land behind that sound. They
 * then go back to it, and the pictures read by then, which the decoder may have, are dropped the second time.
 * Demux lane only.
 */
internal class SoundLook {
    private var done = false
    private var firstPictureUs: Long? = null

    /** From where the sound is heard. The landing forgets it once a picture is there, so the first packet notes it. */
    private var wantedUs: Long? = null
    private val given = HashSet<Long>()
    private var lateSoundUs = Long.MIN_VALUE

    /** Whether the reads went back and have not come to the pictures that were given yet. */
    private var goesBack = false

    /** The reads moved for a seek, so the first sound is looked at again. */
    fun restarted() {
        done = false
        goesBack = false
        firstPictureUs = null
        wantedUs = null
        given.clear()
    }

    /**
     * A picture packet that shows at [ptsUs] was read, and [discardUs] is the seek's target. Answers true when
     * the packet was given before and is to be dropped.
     */
    fun pictureRead(ptsUs: Long?, discardUs: Long): Boolean {
        if (wantedUs == null) wantedUs = discardUs
        if (goesBack) {
            if (ptsUs != null) given -= ptsUs
            goesBack = given.isNotEmpty()
            return true
        }
        if (!done && ptsUs != null) {
            if (firstPictureUs == null) firstPictureUs = ptsUs
            given += ptsUs
        }
        return false
    }

    /**
     * A sound packet of [soundUs] was read. Answers the time of the sound to go back to, or null when the
     * reads go on.
     */
    fun soundRead(soundUs: Long): Long? {
        // The file holds the given pictures before this sound, so they have all gone by.
        if (goesBack && soundUs >= lateSoundUs) goesBack = false
        if (done) return null
        done = true
        // A landing on a keyframe plays from that picture on.
        val fromUs = maxOf(wantedUs ?: return null, firstPictureUs ?: return null)
        // A film whose sound pauses has read its pictures up to the sound, and slides are few.
        if (soundUs - fromUs <= LATE_US || given.size >= (soundUs - fromUs) / LATE_US) return null
        lateSoundUs = soundUs
        return fromUs
    }

    /** The reads stand at the sound that [soundRead] named. */
    fun wentBack() {
        goesBack = given.isNotEmpty()
    }

    private companion object {
        const val LATE_US = 2_000_000L
    }
}
