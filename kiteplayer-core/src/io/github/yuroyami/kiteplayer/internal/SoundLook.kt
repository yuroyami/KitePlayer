package io.github.yuroyami.kiteplayer.internal

import io.github.yuroyami.kiteplayer.spi.PlayerPacket

/**
 * Finds the sound of the place that a seek went to, in a film of slides that holds minutes of sound before
 * the slide shown with it (#1921). A seek goes by the picture, so the reads land behind that sound. They
 * then go back to it, and the pictures read by then, which the decoder may have, are dropped the second time.
 * The index of a container often lists the pictures alone, and there a seek for a sound reads all the file up
 * to it. So the reads first go to the picture that lies beside that sound, as far as the lead over the first
 * picture tells it, and look for the sound itself only when that was wrong. Demux lane only.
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

    /** Whether the reads went back by the picture and no sound was read since. */
    private var checksPlace = false
    private var fromUs = 0L

    /** How far the sound runs ahead of the picture beside it, once a look found that it does. */
    var leadUs: Long = 0L
        private set

    /**
     * The newest sound packet from before the place, for each stream, because a film with two languages reads
     * both and the one that is heard may pause first. When the sound pauses there, the next one is far ahead,
     * and the start would wait for it with nothing to say that the sound is silent and not missing.
     */
    private val early = HashMap<Int, PlayerPacket>()

    fun keepEarly(packet: PlayerPacket) {
        early.put(packet.streamIndex, packet)?.close()
    }

    /** The packet of [keepEarly] of [stream], when its sound goes on only at [nextUs], long after the place. */
    fun takeEarly(stream: Int, nextUs: Long): PlayerPacket? {
        val kept = early.remove(stream) ?: return null
        if (nextUs - fromUs > LATE_US) return kept
        kept.close()
        return null
    }

    /** The packets of [keepEarly] whose sound never went on, at the end of the file. */
    fun takeAllEarly(): List<PlayerPacket> = early.values.toList().also { early.clear() }

    fun close() = takeAllEarly().forEach { it.close() }

    /** The reads moved for a seek, so the first sound is looked at again. */
    fun restarted() {
        close()
        done = false
        goesBack = false
        checksPlace = false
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
            // So many pictures without a sound are no slides, and the set must not grow with the film.
            if (given.size > MOST_SLIDES) goOn()
        }
        return false
    }

    /** A sound packet of [soundUs] was read, for which the reads may have to go back. */
    fun soundRead(soundUs: Long): Answer {
        if (checksPlace) {
            checksPlace = false
            // The lead is not the same everywhere, so the picture did not lie beside the sound.
            if (soundUs - fromUs > LATE_US) return Answer.GoBack(fromUs, null)
        }
        if (goesBack) {
            if (soundUs < fromUs - EARLY_US) return Answer.Drop
            // The file holds the given pictures before this sound, so they have all gone by.
            if (soundUs >= lateSoundUs) goesBack = false
        }
        if (done) return Answer.Keep
        done = true
        val pictureUs = firstPictureUs
        val wanted = wantedUs
        // A film whose sound pauses has read its pictures up to the sound, and slides are few.
        if (pictureUs == null || wanted == null || soundUs - maxOf(wanted, pictureUs) <= LATE_US ||
            given.size >= (soundUs - maxOf(wanted, pictureUs)) / LATE_US
        ) {
            goOn()
            return Answer.Keep
        }
        // A landing on a keyframe plays from that picture on.
        fromUs = maxOf(wanted, pictureUs)
        lateSoundUs = soundUs
        leadUs = soundUs - pictureUs
        return Answer.GoBack(fromUs, (fromUs - leadUs - LATE_US).takeIf { it > 0 })
    }

    /** The reads stand where [answer] named. */
    fun wentBack(answer: Answer.GoBack) {
        goesBack = given.isNotEmpty()
        checksPlace = answer.pictureUs != null
    }

    private fun goOn() {
        done = true
        given.clear()
    }

    sealed interface Answer {
        data object Keep : Answer

        /** The packet lies before the place, where the reads went back to. */
        data object Drop : Answer

        /** The reads go back to the picture at [pictureUs], or with null to the sound at [soundUs]. */
        class GoBack(val soundUs: Long, val pictureUs: Long?) : Answer
    }

    private companion object {
        const val LATE_US = 2_000_000L
        const val EARLY_US = 100_000L
        const val MOST_SLIDES = 2_000
    }
}
